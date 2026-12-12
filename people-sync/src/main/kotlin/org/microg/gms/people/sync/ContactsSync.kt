/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.people.sync

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID

typealias Fields = Map<String, String>
data class LocalContact(val id: Long, val version: Long, val resource: String?, val etag: String?,
    val fields: Fields, val baseline: Fields, val dirty: Boolean, val deleted: Boolean,
    val pending: JSONObject? = null, val unsupported: Boolean = false, val hasPhoto: Boolean = false, val photoRevision: String? = null)

interface ContactStore {
    fun checkpoint(): String?
    fun checkpoint(token: String)
    fun contacts(): List<LocalContact>
    /** Owned contacts linked to any of [resources]; an incremental pull reads only these instead of every row. */
    fun contacts(resources: Set<String>): List<LocalContact> = contacts().filter { it.resource in resources }
    /** Owned contacts with a local edit or an open journal: the only rows an upload pass visits. */
    fun dirtyOrPendingContacts(): List<LocalContact> = contacts().filter { it.dirty || it.pending != null }
    /**
     * True when [apply] of [remote] over the clean [existing] row would write back exactly what is stored (baseline,
     * photo state and flags). The caller has already matched the etag and the projected fields.
     */
    fun isUpToDate(existing: LocalContact, remote: Person): Boolean = false
    // Imported rows have no trustworthy baseline. Reconcile against a complete,
    // account-scoped snapshot before a pull can insert a second raw contact.
    fun hasImportCandidates(): Boolean = false
    fun reconcileImports(people: List<Person>, full: Boolean, fetch: ((String) -> Person?)? = null): Int = 0
    fun project(person: Person): Fields
    fun apply(person: Person, existing: LocalContact?, readOnly: Boolean)
    fun remove(existing: LocalContact)
    // Persist before any outbound request. Returns the provider version after
    // recording the journal, without changing the contact's dirty/deleted state.
    fun begin(existing: LocalContact, pending: JSONObject): LocalContact
    fun holdConflict(existing: LocalContact) {
        begin(existing, JSONObject(existing.pending!!.toString()).put("kind", "conflict"))
    }
    fun rejected(existing: LocalContact)
    // Retain concurrent local edits and their dirty flag when acknowledging.
    fun acknowledge(existing: LocalContact, remote: Person?)
}

data class SyncReport(val downloaded: Int, val uploaded: Int, val conflicts: Int, val uncertain: Int, val skipped: Int = 0,
    val unverifiedImports: Int = 0, val partialFailure: Boolean = false)

class ContactsSync(private val api: ContactsApi, private val store: ContactStore,
    private val diagnostics: SyncDiagnostics?, private val mode: () -> SyncMode) {
    constructor(api: ContactsApi, store: ContactStore, mode: () -> SyncMode) : this(api, store, null, mode)
    private data class Snapshot(val people: List<Person>, val token: String, val full: Boolean, val skipped: Int,
        val unreadable: Set<String>, val partialFailure: Boolean = false)
    private fun acknowledgeReadback(existing: LocalContact, person: Person?) {
        val pending = existing.pending!!
        val sent = jsonFields(pending.getJSONObject("local"))
        val unchanged = existing.fields == sent && existing.deleted == (pending.getString("kind") == "delete")
        // Recovery reads the current provider version, which may include edits
        // made after dispatch. Do not mistake that version for the sent one.
        store.acknowledge(if (unchanged) existing else existing.copy(version = Long.MIN_VALUE), person)
    }

    /**
     * A pull that matches the stored copy exactly is skipped: rewriting it would bump the row version (breaking
     * compare-and-set and undo for other writers), drop IS_SUPER_PRIMARY defaults and replace every data row ID.
     */
    private fun unchanged(existing: LocalContact?, remote: Person): Boolean {
        if (existing == null || existing.dirty || existing.pending != null || existing.deleted || existing.unsupported ||
            existing.etag != remote.etag) return false
        val projected = store.project(remote)
        val incomplete = remote.incompleteFields()
        val fieldsMatch = if (incomplete.isEmpty()) existing.fields == projected else {
            (existing.fields.keys + projected.keys).all { key ->
                key in incomplete || existing.fields[key] == projected[key]
            }
        }
        return fieldsMatch && store.isUpToDate(existing, remote)
    }

    private fun download(token: String?): Snapshot {
        val people = linkedMapOf<String, Person>()
        val pages = mutableSetOf<String>()
        var pageToken: String? = null
        var skipped = 0
        var partialFailure = false
        val unreadable = mutableSetOf<String>()
        do {
            check(mode() != SyncMode.OFF) { "Contacts sync disabled" }
            val page = api.list(token, pageToken)
            skipped += page.skipped
            partialFailure = partialFailure || page.partialFailure
            unreadable.addAll(page.unreadableResources)
            for (person in page.people) {
                if (person.resource in unreadable) continue
                val existing = people[person.resource]
                if (existing != null) {
                    if (canonical(existing.json) == canonical(person.json)) continue
                    // Conflicting versions of the same contact across pages: quarantine only this contact.
                    people.remove(person.resource)
                    unreadable.add(person.resource)
                    skipped++
                    diagnostics?.recordSkip("duplicate_conflict")
                    continue
                }
                people[person.resource] = person
                check(people.size <= 100_000) { "Contact snapshot too large" }
            }
            pageToken = page.nextPage
            if (pageToken == null) return Snapshot(people.values.toList(),
                page.nextSync ?: throw IOException("Missing contacts checkpoint"), token == null, skipped, unreadable, partialFailure)
            check(pages.add(pageToken) && pages.size <= 1_000) { "Invalid contact pagination" }
        } while (true)
    }

    fun sync(): SyncReport {
        if (mode() == SyncMode.OFF) return SyncReport(0, 0, 0, 0)
        val importing = store.hasImportCandidates()
        val saved = if (importing) null else store.checkpoint()
        val snapshot = try { download(saved) } catch (e: ApiException) {
            if (saved != null && e.expired) download(null) else throw e
        }
        check(mode() != SyncMode.OFF) { "Contacts sync disabled" }
        val incomplete = snapshot.skipped > 0 || snapshot.partialFailure
        val unverifiedImports = if (!incomplete) store.reconcileImports(snapshot.people, snapshot.full, api::get) else 0
        var skipped = snapshot.skipped
        var partialFailure = snapshot.partialFailure
        var downloaded = 0
        var uploaded = 0
        var conflicts = 0
        var uncertain = 0
        val seen = snapshot.people.map { it.resource }.toSet()
        // Only a full snapshot can prove a row absent, so only it needs every owned row; an incremental pull
        // (usually empty when idle) reads just the rows it names.
        val local = if (snapshot.full) store.contacts() else store.contacts(seen)
        val byResource = local.filter { it.resource != null }.associateBy { it.resource!! }
        check(byResource.size == local.count { it.resource != null }) { "Duplicate local remote identifier" }
        val removals = mutableListOf<LocalContact>()
        val pendingCreates = store.dirtyOrPendingContacts().filter { it.pending?.optString("kind") == "create" }

        for (remote in snapshot.people) try {
            if (remote.resource in snapshot.unreadable || remote.deleted && (skipped > 0 || partialFailure)) continue
            val createOwner = pendingCreates.singleOrNull { it.pending!!.optString("creationId") == remote.creationId() }
            if (createOwner != null) {
                if (!remote.deleted && !incomplete && remote.incompleteFields().isEmpty() && snapshot.people.count { it.creationId() == remote.creationId() } == 1) {
                    acknowledgeReadback(createOwner, remote)
                    uploaded++
                }
                continue
            }
            val existing = byResource[remote.resource]
            // A partial import snapshot cannot prove that a new remote person
            // has no unowned copy. Existing owned contacts can still progress.
            if (existing == null && importing && incomplete) continue
            // Never overwrite pending requests or local edits with a pull.
            if (existing?.pending != null || existing?.dirty == true) continue
            if (remote.deleted) {
                if (existing != null) removals.add(existing)
            } else {
                if (unchanged(existing, remote)) continue
                val current = if (existing != null && existing.etag != remote.etag) api.get(remote.resource) else remote
                if (current == null || current.deleted) {
                    if (existing != null) removals.add(existing)
                } else store.apply(current, existing, mode() != SyncMode.TWO_WAY)
                downloaded++
            }
        } catch (e: UnreadableContact) { skipped++; diagnostics?.recordSkip(e.reason ?: "contact_pull_unreadable") }
        if (snapshot.full && skipped == 0 && !partialFailure) for (existing in local) try {
            if (existing.resource == null || existing.resource in seen || existing.dirty || existing.pending != null) continue
            // List reads lag behind writes. Verify absence using a direct read
            // before removing a row after a full snapshot or token reset.
            val current = api.get(existing.resource)
            if (current == null || current.deleted) removals.add(existing)
            else if (!unchanged(existing, current)) store.apply(current, existing, mode() != SyncMode.TWO_WAY)
        } catch (e: UnreadableContact) { skipped++; diagnostics?.recordSkip(e.reason ?: "contact_absence_unreadable") }

        // Validate all pull reads before deleting anything. A late unreadable
        // direct read must also preserve earlier deletion candidates.
        if (skipped == 0 && !partialFailure) for (existing in removals) store.remove(existing)

        for (existing in store.dirtyOrPendingContacts()) try {
            if (existing.resource in snapshot.unreadable || existing.deleted && (skipped > 0 || partialFailure)) continue
            if (existing.pending?.optString("kind") == "photo") {
                // Photo recovery does not apply metadata skipped above. Hold the
                // checkpoint so a later pass revisits it after the journal clears.
                uncertain++; continue
            }
            if (existing.pending != null) {
                val pending = existing.pending
                if (pending.optString("kind") == "conflict") { conflicts++; continue }
                val resolved = when (pending.getString("kind")) {
                    "create" -> {
                        // A lost create reply must never trigger a second POST.
                        // The unique clientData marker allows eventual readback.
                        val recovery = if (snapshot.full) snapshot else download(null)
                        if (!snapshot.full) {
                            skipped += recovery.skipped
                            partialFailure = partialFailure || recovery.partialFailure
                        }
                        val all = if (recovery.skipped == 0 && !recovery.partialFailure) recovery.people else emptyList()
                        val matches = all.filter { !it.deleted && it.incompleteFields().isEmpty() && it.creationId() == pending.getString("creationId") }
                        if (matches.size == 1) { acknowledgeReadback(existing, matches.single()); true } else false
                    }
                    "update" -> {
                        val current = api.get(pending.getString("resource"))
                        val expected = jsonFields(pending.getJSONObject("expected"))
                        val incompleteRemote = current?.incompleteFields() ?: emptySet()
                        if (current != null && expected.keys.none { it in incompleteRemote } &&
                            expected.all { (key, value) -> (store.project(current)[key] ?: "[]") == value }) {
                            acknowledgeReadback(existing, current); true
                        } else false
                    }
                    "delete" -> {
                        if (api.get(pending.getString("resource")) == null) {
                            acknowledgeReadback(existing, null); true
                        } else false
                    }
                    else -> false
                }
                if (resolved) uploaded++ else uncertain++
                continue
            }
            if (mode() != SyncMode.TWO_WAY) { conflicts++; continue }
            if (existing.unsupported && !existing.deleted) { conflicts++; continue }
            if (!existing.deleted && existing.fields.filterKeys { it != "memberships" }.values.all { it == "[]" } && !existing.hasPhoto &&
                (existing.resource == null || existing.baseline.filterKeys { it != "memberships" }.values.any { it != "[]" })) { conflicts++; continue }
            if (existing.resource == null && existing.deleted) {
                store.remove(existing) // A never-uploaded local tombstone.
                continue
            }
            val latest = existing.resource?.let { api.get(it) }
            if (existing.resource != null && latest == null) {
                if (existing.deleted) store.remove(existing) else conflicts++
                continue
            }
            val changed = PeopleApi.EDITABLE_FIELDS.filter {
                (existing.fields[it] ?: "[]") != (existing.baseline[it] ?: "[]")
            }.toSet()
            if (latest != null) {
                val remoteFields = store.project(latest)
                if (existing.deleted && (latest.etag != existing.etag || existing.photoRevision != null &&
                    ContactPhotos.revision(latest) != existing.photoRevision) || changed.any {
                    it != "memberships" && (remoteFields[it] ?: "[]") != (existing.baseline[it] ?: "[]") &&
                        (remoteFields[it] ?: "[]") != (existing.fields[it] ?: "[]")
                }) { conflicts++; continue }
                if (!existing.deleted && changed.isEmpty()) {
                    store.acknowledge(existing, latest)
                    continue
                }
            }
            val kind = if (existing.deleted) "delete" else if (latest == null) "create" else "update"
            var payload = fieldsJson(existing.fields, if (kind == "create") existing.fields.keys else changed)
            if (kind == "update") {
                try {
                    if ("memberships" in changed) payload.put("memberships", JSONArray(Memberships.merge(
                        existing.baseline["memberships"], existing.fields["memberships"], store.project(latest!!)["memberships"])))
                    payload = api.prepareUpdate(latest!!, changed, payload)
                } catch (e: UnsupportedContactEdit) { conflicts++; continue }
            }
            val creationId = api.newCreationId()
            if (kind == "create") payload.put("clientData", JSONArray().put(JSONObject()
                .put("key", Person.CREATE_KEY).put("value", creationId)))
            val expected = existing.fields.toMutableMap()
            if ("memberships" in changed && payload.has("memberships")) expected["memberships"] = Memberships.field(Memberships.resources(Person("", payload)))
            val pending = JSONObject().put("kind", kind).put("creationId", creationId)
                .put("resource", existing.resource).put("expected", fieldsJson(expected, changed))
                .put("local", fieldsJson(existing.fields, existing.fields.keys))
            val journaled = store.begin(existing, pending)
            try {
                // Recheck the current opt-in immediately before cloud effects.
                if (mode() != SyncMode.TWO_WAY) throw UploadDisabled()
                val response = when (kind) {
                    "create" -> api.create(payload)
                    "update" -> api.update(latest!!, changed, payload)
                    else -> { api.delete(existing.resource!!); null }
                }
                store.acknowledge(journaled, response)
                uploaded++
            } catch (e: UploadDisabled) {
                // The guard rejected dispatch; no remote effect is ambiguous.
                store.rejected(journaled)
                conflicts++
                break
            } catch (e: ApiException) {
                if (e.status in setOf(409, 412)) store.holdConflict(journaled)
                else if (e.definitelyRejected) store.rejected(journaled)
                if (e.status in listOf(400, 409, 412)) { conflicts++; continue }
                throw e
            }
        } catch (e: UnreadableContact) { skipped++; diagnostics?.recordSkip(e.reason ?: "contact_upload_unreadable") }
        // Retrying the old checkpoint revisits any pull skipped for dirty rows.
        if (conflicts == 0 && uncertain == 0 && skipped == 0 && !partialFailure && mode() != SyncMode.OFF) store.checkpoint(snapshot.token)
        return SyncReport(downloaded, uploaded, conflicts, uncertain, skipped, unverifiedImports, partialFailure)
    }

    companion object {
        fun jsonFields(json: JSONObject): Fields = json.keys().asSequence().associateWith { canonical(json.get(it)) }
        fun fieldsJson(fields: Fields, keys: Set<String>): JSONObject = JSONObject().apply {
            for (key in keys) {
                require(key in PeopleApi.EDITABLE_FIELDS) { "Unsupported contact field" }
                put(key, JSONArray(fields[key] ?: "[]"))
            }
        }
    }
}
