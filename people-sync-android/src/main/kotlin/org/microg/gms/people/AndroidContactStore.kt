/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.people

import android.accounts.Account
import android.content.ContentProviderClient
import android.content.ContentProviderOperation
import android.content.ContentValues
import android.content.ContentUris
import android.provider.ContactsContract.CommonDataKinds.Event
import android.provider.ContactsContract.CommonDataKinds.Photo
import android.provider.ContactsContract.CommonDataKinds.GroupMembership
import java.io.ByteArrayOutputStream
import java.util.UUID
import android.net.Uri
import android.provider.ContactsContract
import android.provider.ContactsContract.Data
import android.provider.ContactsContract.RawContacts
import org.json.JSONObject
import org.microg.gms.people.sync.*

class AndroidContactStore(private val provider: ContentProviderClient, private val account: Account,
    private val prefs: ContactSyncPreferences, private val groupStore: AndroidGroupStore? = null,
    private val groupApi: GroupsApi? = null, private val backendOwner: String = OWNER,
    private val checkpointBinding: String = PeopleApi.READ_FIELDS, private val deferCheckpoint: Boolean = false) : ContactStore, PhotoStore {
    companion object {
        const val OWNER = "microg-people-v1"
        // Photos installed before CYC-965 were inserted with IS_PRIMARY=1. AOSP's DataRowHandler.insert then runs
        // setIsPrimary, an UPDATE whose data_updated trigger leaves the new row at DATA_VERSION=1 before anyone edits it.
        internal const val LEGACY_PHOTO_MARKER = "microg-photo:"
        // Installed without IS_PRIMARY, so the row keeps DATA_VERSION=0 until it is edited. The aggregator picks a
        // contact's photo by IS_SUPER_PRIMARY and account priority, never by IS_PRIMARY, so nothing else changes.
        internal const val PHOTO_MARKER = "microg-photo2:"
    }
    private val scope = "${RawContacts.ACCOUNT_NAME}=? AND ${RawContacts.ACCOUNT_TYPE}=? AND ${RawContacts.DATA_SET} IS NULL"
    private val args get() = arrayOf(account.name, account.type)
    private fun syncUri(uri: Uri) = uri.buildUpon().appendQueryParameter(ContactsContract.CALLER_IS_SYNCADAPTER, "true").build()
    private fun rawScope(id: Long) = "$scope AND ${RawContacts._ID}=$id"
    private val privateBackend get() = backendOwner == PrivatePeopleApi.OWNER
    private val normalization = ContactProviderNormalization(provider)
    private var stagedCheckpoint: String? = null
    fun commitCheckpoint() { stagedCheckpoint?.let { saveCheckpoint(it) }; stagedCheckpoint = null }
    /** One-time replacement of hypothetical public-v1 imports, never native edits. */
    fun preparePrivateSync(): Boolean {
        check(privateBackend && prefs.mode != SyncMode.OFF)
        if (prefs.privateLegacyCleanupComplete) return true
        val tables = listOf(RawContacts.CONTENT_URI, ContactsContract.Groups.CONTENT_URI)
        val legacy = "$scope AND ${RawContacts.SYNC4}=?"
        val legacyArgs = args + OWNER
        val ids = tables.map { uri ->
            provider.query(uri, arrayOf("_id", "dirty", "sync3"), legacy, legacyArgs, null)!!.use { cursor ->
                val rows = mutableListOf<Long>()
                while (cursor.moveToNext()) {
                    if (cursor.getLong(1) != 0L || !cursor.isNull(2)) return false
                    rows.add(cursor.getLong(0))
                }
                rows
            }
        }
        val operations = arrayListOf<ContentProviderOperation>()
        // Recheck all legacy rows inside the same transaction as deletion. A
        // concurrent edit/journal or changed row count rolls the entire cleanup back.
        for (uri in tables) operations.add(ContentProviderOperation.newAssertQuery(syncUri(uri))
            .withSelection("$legacy AND (dirty!=0 OR sync3 IS NOT NULL)", legacyArgs).withExpectedCount(0).build())
        operations.add(ContentProviderOperation.newDelete(syncUri(tables[0]))
            .withSelection(legacy, legacyArgs).withExpectedCount(ids[0].size).build())
        if (ids[1].isNotEmpty()) operations.add(ContentProviderOperation.newAssertQuery(Data.CONTENT_URI)
            .withSelection("${Data.MIMETYPE}=? AND ${GroupMembership.GROUP_ROW_ID} IN (${ids[1].joinToString(",")})",
                arrayOf(GroupMembership.CONTENT_ITEM_TYPE)).withExpectedCount(0).build())
        operations.add(ContentProviderOperation.newDelete(syncUri(tables[1]))
            .withSelection(legacy, legacyArgs).withExpectedCount(ids[1].size).build())
        // Reset even an existing private cursor: replacement must begin with a
        // full snapshot. The reset and row removal must survive a crash together.
        operations.add(ContactsContract.SyncState.newSetOperation(account, "{}".toByteArray(Charsets.UTF_8)))
        try { provider.applyBatch(operations) }
        catch (error: android.content.OperationApplicationException) { return false }
        prefs.completePrivateLegacyCleanup()
        return true
    }
    fun configureMode() {
        check(prefs.mode != SyncMode.OFF)
        val readOnly = if (prefs.mode == SyncMode.TWO_WAY) 0 else 1
        provider.update(syncUri(RawContacts.CONTENT_URI), ContentValues().apply {
            put(RawContacts.RAW_CONTACT_IS_READ_ONLY, readOnly)
        }, "$scope AND ${RawContacts.SYNC4}=? AND ${RawContacts.RAW_CONTACT_IS_READ_ONLY}!=?", args + arrayOf(backendOwner, readOnly.toString()))
        // Written only when a value differs, and as the sync adapter (CYC-2304): ContactsProvider2 queues an upload sync
        // after every Settings write without CALLER_IS_SYNCADAPTER, even one that changes nothing, and that sync ran this
        // again. A no-op UNGROUPED_VISIBLE write also recomputes every contact's visibility and notifies all observers.
        val settingsScope = "${ContactsContract.Settings.ACCOUNT_NAME}=? AND ${ContactsContract.Settings.ACCOUNT_TYPE}=? AND " +
            "${ContactsContract.Settings.DATA_SET} IS NULL"
        val configured = provider.query(ContactsContract.Settings.CONTENT_URI, arrayOf(ContactsContract.Settings.SHOULD_SYNC,
            ContactsContract.Settings.UNGROUPED_VISIBLE), settingsScope, args, null)?.use {
            if (!it.moveToFirst()) null else (0..1).all { column -> !it.isNull(column) && it.getInt(column) == 1 }
        }
        if (configured == true) return
        val settings = ContentValues().apply {
            put(ContactsContract.Settings.ACCOUNT_NAME, account.name)
            put(ContactsContract.Settings.ACCOUNT_TYPE, account.type)
            put(ContactsContract.Settings.SHOULD_SYNC, 1)
            put(ContactsContract.Settings.UNGROUPED_VISIBLE, 1)
        }
        if (provider.update(syncUri(ContactsContract.Settings.CONTENT_URI), settings, settingsScope, args) == 0) {
            provider.insert(syncUri(ContactsContract.Settings.CONTENT_URI), settings)
        }
    }
    override fun checkpoint(): String? = ContactsContract.SyncState.get(provider, account)?.let { bytes ->
        val state = JSONObject(String(bytes, Charsets.UTF_8))
        if (state.optString("backend", OWNER) == backendOwner && state.optString("fields") == checkpointBinding && state.optInt("version") == 1) state.optString("token").takeIf { it.isNotBlank() } else null
    }
    override fun checkpoint(token: String) {
        check(prefs.mode != SyncMode.OFF)
        if (deferCheckpoint) stagedCheckpoint = token else saveCheckpoint(token)
    }
    private fun saveCheckpoint(token: String) {
        check(prefs.mode != SyncMode.OFF)
        ContactsContract.SyncState.set(provider, account, JSONObject().put("version", 1)
            .put("backend", backendOwner).put("fields", checkpointBinding).put("token", token).toString().toByteArray(Charsets.UTF_8))
    }
    override fun project(person: Person) = ContactFieldMapper.fields(ContactFieldMapper.rows(person)).toMutableMap().apply {
        if (groupStore != null) {
            val visible = Memberships.resources(person).filterNot { groupApi?.isIgnoredGroup(it) == true }.toSet()
            put("memberships", Memberships.field(visible))
        }
    }
    private fun state(id: Long): JSONObject = provider.query(RawContacts.CONTENT_URI, arrayOf(RawContacts.SYNC2), rawScope(id), args, null)!!.use {
        check(it.moveToFirst()); it.getString(0)?.let(::JSONObject) ?: JSONObject()
    }
    private fun baselineFields(json: JSONObject): Fields =
        ContactFieldMapper.stripEmptyItems(ContactsSync.jsonFields(json).filterKeys { it in PeopleApi.EDITABLE_FIELDS })
    /** Normalizes pre-upgrade SYNC3 journal field snapshots ("local"/"expected") so content-empty items never trigger false mismatches. */
    private fun pendingJournal(raw: String): JSONObject = JSONObject(raw).apply {
        for (key in listOf("local", "expected")) optJSONObject(key)?.let { fields ->
            val normalized = JSONObject()
            for ((field, value) in ContactFieldMapper.stripEmptyItems(ContactsSync.jsonFields(fields))) {
                normalized.put(field, org.json.JSONArray(value))
            }
            put(key, normalized)
        }
    }
    private fun photoBaseline(json: JSONObject): PhotoBaseline? = json.optJSONObject("_photo")?.let {
        PhotoBaseline(it.getString("token"), if (it.isNull("remote")) null else it.getString("remote"),
            if (it.isNull("revision")) null else it.getString("revision"), if (it.isNull("hash")) null else it.getString("hash"))
    }
    private fun localMemberships(rows: List<ContentValues>, starred: Boolean): Set<String> = buildSet {
        for (row in rows.filter { it.getAsString(Data.MIMETYPE) == GroupMembership.CONTENT_ITEM_TYPE }) {
            val id = row.getAsLong(GroupMembership.GROUP_ROW_ID) ?: throw UnreadableContact()
            if (groupStore?.isDeleted(id) == true) continue
            add(groupStore?.resource(id) ?: "localGroup:$id")
        }
        remove(groupStore?.starredResource ?: STARRED)
        if (starred) add(groupStore?.starredResource ?: STARRED)
        if (isEmpty() && backendOwner == OWNER) add(groupStore?.myContactsResource ?: MY_CONTACTS) // The public API requires at least one contact-group membership.
    }

    private val importFloor get() = if (privateBackend) prefs.privateAdoptionFloor else prefs.adoptionFloor
    private val importScope get() = "$scope AND ${RawContacts.SYNC4} IS NULL AND ${RawContacts.SYNC2} IS NULL AND ${RawContacts.SYNC3} IS NULL AND ${RawContacts._ID}>?"
    private val importArgs get() = args + importFloor.toString()
    override fun contacts(): List<LocalContact> = readContacts("$scope AND ${RawContacts.SYNC4}=?", args + backendOwner)
    override fun contacts(resources: Set<String>): List<LocalContact> = when {
        resources.isEmpty() -> emptyList()
        // SQLite caps bound arguments (999 before 3.32); a page that large reads the account once instead.
        resources.size > 500 -> contacts().filter { it.resource in resources }
        else -> readContacts("$scope AND ${RawContacts.SYNC4}=? AND ${RawContacts.SOURCE_ID} IN (${resources.joinToString(",") { "?" }})",
            args + backendOwner + resources)
    }
    override fun dirtyOrPendingContacts(): List<LocalContact> = readContacts(
        "$scope AND ${RawContacts.SYNC4}=? AND (${RawContacts.DIRTY}!=0 OR ${RawContacts.SYNC3} IS NOT NULL)", args + backendOwner)
    /** One owned row, read on its own: the upload, acknowledge and photo paths touch a single contact. */
    private fun contact(id: Long): LocalContact = readContacts("${rawScope(id)} AND ${RawContacts.SYNC4}=?", args + backendOwner).single()
    private fun imports(): List<LocalContact> = if (prefs.mode == SyncMode.OFF || !prefs.uploadNewContacts) emptyList() else
        readContacts("$importScope AND (${RawContacts.SOURCE_ID} IS NOT NULL OR ${RawContacts.DIRTY}=1)", importArgs, imported = true)
    private fun readContacts(selection: String, selectionArgs: Array<String>, imported: Boolean = false): List<LocalContact> =
        provider.query(RawContacts.CONTENT_URI, null, selection, selectionArgs, "${RawContacts._ID} ASC")!!.use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                fun text(column: String) = cursor.getString(cursor.getColumnIndexOrThrow(column))
                fun number(column: String) = cursor.getLong(cursor.getColumnIndexOrThrow(column))
                val id = number(RawContacts._ID)
                val rows = provider.query(Data.CONTENT_URI, null, "${Data.RAW_CONTACT_ID}=?", arrayOf(id.toString()), "${Data._ID} ASC")!!
                    .use { ContactFieldMapper.readRows(it) }
                val membership = if (groupStore != null) localMemberships(rows, number(RawContacts.STARRED) != 0L) else emptySet()
                val oldBaseline = text(RawContacts.SYNC2)?.let(::JSONObject) ?: JSONObject()
                val legacyMemberships = !imported && groupStore != null && text(RawContacts.SOURCE_ID) != null && !oldBaseline.has("memberships")
                val legacyNeedsReview = legacyMemberships && (number(RawContacts.DIRTY) != 0L || number(RawContacts.STARRED) != 0L ||
                    rows.any { it.getAsString(Data.MIMETYPE) == GroupMembership.CONTENT_ITEM_TYPE })
                var unreadablePhoto = false
                val hasPhoto = try { photoToken(rows.filter { it.getAsString(Data.MIMETYPE) == Photo.CONTENT_ITEM_TYPE }.map(::photoRow)) != ContactPhotos.NONE }
                    catch (error: UnreadableContact) { unreadablePhoto = true; true }
                val mimeCounts = if (imported) rows.groupingBy { it.getAsString(Data.MIMETYPE) }.eachCount() else emptyMap()
                val unsupported = legacyNeedsReview || unreadablePhoto || rows.any { !ContactFieldMapper.supported(it) && it.getAsString(Data.MIMETYPE) != Photo.CONTENT_ITEM_TYPE &&
                    !(groupStore != null && it.getAsString(Data.MIMETYPE) == GroupMembership.CONTENT_ITEM_TYPE) } || membership.any { it.startsWith("localGroup:") } ||
                    imported && rows.any { !ContactFieldMapper.losslessImport(it, normalization::reconstruct, (mimeCounts[it.getAsString(Data.MIMETYPE)] ?: 0) <= 1) }
                val fields = ContactFieldMapper.fields(rows).toMutableMap().apply { if (groupStore != null) put("memberships", Memberships.field(membership)) }
                add(LocalContact(id, number(RawContacts.VERSION), text(RawContacts.SOURCE_ID), text(RawContacts.SYNC1),
                    fields, text(RawContacts.SYNC2)?.let { baselineFields(JSONObject(it)) }.orEmpty(),
                    number(RawContacts.DIRTY) != 0L, number(RawContacts.DELETED) != 0L,
                    text(RawContacts.SYNC3)?.let(::pendingJournal), unsupported, hasPhoto, photoBaseline(oldBaseline)?.revision))
            }
        }
    }
    private fun assertVersion(existing: LocalContact) = ContentProviderOperation.newAssertQuery(syncUri(RawContacts.CONTENT_URI))
        .withSelection(rawScope(existing.id) + " AND ${RawContacts.VERSION}=?" +
            " AND ${RawContacts.SYNC4}=?", args + arrayOf(existing.version.toString(), backendOwner))
        .withExpectedCount(1).build()
    private fun assertImport(existing: LocalContact) = ContentProviderOperation.newAssertQuery(syncUri(RawContacts.CONTENT_URI))
        .withSelection("$importScope AND ${RawContacts._ID}=? AND ${RawContacts.VERSION}=? AND " +
            if (existing.resource == null) "${RawContacts.SOURCE_ID} IS NULL" else "${RawContacts.SOURCE_ID}=?",
            importArgs + arrayOf(existing.id.toString(), existing.version.toString()) + listOfNotNull(existing.resource))
        .withExpectedCount(1).build()
    private fun importFields(fields: Fields) = ContactPhotos.hash(canonical(ContactsSync.fieldsJson(fields, PeopleApi.EDITABLE_FIELDS - "memberships")).toByteArray(Charsets.UTF_8))
    private fun starred(id: Long) = provider.query(RawContacts.CONTENT_URI, arrayOf(RawContacts.STARRED), rawScope(id), args, null)!!.use {
        check(it.moveToFirst()); it.getLong(0) != 0L
    }
    private fun importSignature(row: LocalContact): String {
        val photo = if (!row.hasPhoto) ContactPhotos.NONE else ContactPhotos.hash(photoBytes(PhotoContact(row, photoToken(row.id), null, null)) ?: throw UnreadableContact())
        return importFields(row.fields) + ":" + photo + ":" + starred(row.id) + ":" +
            ContactPhotos.hash((row.fields["memberships"] ?: "[]").toByteArray(Charsets.UTF_8))
    }
    private fun importSignatures(json: JSONObject): Set<String> = json.optJSONArray("_imports")?.let { values ->
        (0 until values.length()).map { values.getString(it) }.toSet()
    }.orEmpty()
    /** A copied contact the last pass could not link to Google ("import_review"); it stays on this phone, unowned. */
    data class UnlinkedImport(val id: Long, val contactId: Long?, val name: String?,
        /** Has details sync can't store, as opposed to no single matching Google contact. */
        val unsupported: Boolean)
    /** The copies held for review by the last pass, for the settings screen: display names only, no other contact data. */
    fun unlinkedImports(): List<UnlinkedImport> {
        if (prefs.mode == SyncMode.OFF || !prefs.uploadNewContacts) return emptyList()
        val held = prefs.importChecks(backendOwner)
        if (held.isEmpty()) return emptyList()
        return provider.query(RawContacts.CONTENT_URI, arrayOf(RawContacts._ID, RawContacts.CONTACT_ID, RawContacts.DISPLAY_NAME_PRIMARY),
            "$importScope AND ${RawContacts.DELETED}=0", importArgs, "${RawContacts.DISPLAY_NAME_PRIMARY} COLLATE LOCALIZED")!!.use { cursor ->
            buildList {
                while (cursor.moveToNext()) held[cursor.getLong(0)]?.let { check ->
                    add(UnlinkedImport(cursor.getLong(0), if (cursor.isNull(1)) null else cursor.getLong(1), cursor.getString(2), check < 0))
                }
            }
        }
    }
    override fun hasImportCandidates(): Boolean {
        val checked = prefs.importChecks(backendOwner)
        return imports().any { checked[it.id] != if (it.unsupported) -it.version - 1 else it.version }
    }
    override fun reconcileImports(people: List<Person>, full: Boolean, fetch: ((String) -> Person?)?): Int {
        check(prefs.mode != SyncMode.OFF)
        val candidates = imports()
        if (candidates.isEmpty()) return 0
        val candidateIds = candidates.map { it.id }.toSet()
        val checked = prefs.importChecks(backendOwner).filterKeys { it in candidateIds }.toMutableMap()
        val owned = mutableMapOf<Long, LocalContact>()
        val resources = mutableMapOf<String, MutableSet<Long>>()
        val byFields = mutableMapOf<String, MutableSet<Long>>()
        fun index(row: LocalContact) {
            row.resource?.let { resources.getOrPut(it) { mutableSetOf() }.add(row.id) }
            val fields = setOf(importFields(row.fields)) + importSignatures(state(row.id)).map { it.substringBefore(':') }
            for (key in fields) byFields.getOrPut(key) { mutableSetOf() }.add(row.id)
        }
        // Read and indexed on first need: on an incremental pass a candidate is matched only through a remote person in
        // that pass, so the usual idle pass (no remote changes) never reads the account's owned rows.
        var indexed = false
        fun indexOwned() {
            if (indexed) return
            indexed = true
            for (row in contacts()) { owned[row.id] = row; index(row) }
        }
        val remoteBySource = people.filter { !it.deleted }.flatMap { person ->
            // Switch copies sourceid verbatim and transfers no etag/baseline
            // (hmg.java:1059-1069, eif.java:14). Never guess decimal/hex aliases.
            (setOf(person.resource) + listOfNotNull(person.source?.optString("id")?.takeIf { it.isNotEmpty() }))
                .map { it to person }
        }.groupBy({ it.first }, { it.second })
        val remoteByResource = people.associateBy { it.resource }
        val remoteByFields = people.filter { !it.deleted }.groupBy { importFields(project(it)) }
        var unverified = 0
        for (candidate in candidates) try {
            // A mapped-field signature cannot account for native data it omits
            // (e.g. Switch hmg.java:722 organization office location/data9).
            // A provider/country becoming available can change reconstruction
            // proof without a native edit. Distinguish that hold from identity review.
            if (candidate.unsupported) { checked[candidate.id] = -candidate.version - 1; unverified++; continue }
            if (!full && candidate.resource.isNullOrEmpty()) { unverified++; continue }
            val key = importFields(candidate.fields)
            val emptyText = candidate.fields.filterKeys { it != "memberships" }.values.all { it == "[]" }
            val remoteMatches = if (!candidate.resource.isNullOrEmpty()) remoteBySource[candidate.resource].orEmpty().distinctBy { it.resource }
                else if (emptyText) emptyList() else remoteByFields[key].orEmpty()
            if (remoteMatches.size > 1 || !candidate.resource.isNullOrEmpty() && remoteMatches.isEmpty()) {
                if (full) checked[candidate.id] = candidate.version
                unverified++; continue
            }
            val remote = remoteMatches.singleOrNull()
            indexOwned()
            val matches = if (remote != null) resources[remote.resource].orEmpty().toList()
                else if (emptyText) {
                    val signature = importSignature(candidate)
                    byFields[key].orEmpty().filter { id -> signature in importSignatures(state(id)) || signature == importSignature(owned.getValue(id)) }
                } else byFields[key].orEmpty().toList()
            if (matches.size > 1) { checked[candidate.id] = candidate.version; unverified++; continue }
            val keeper = matches.singleOrNull()?.let(owned::get)
            if (keeper != null) {
                val keeperRemote = remote ?: keeper.resource?.let(remoteByResource::get)
                if (!collapseImport(candidate, keeper, keeperRemote, fetch)) { checked[candidate.id] = candidate.version; unverified++; continue }
                checked.remove(candidate.id)
                val current = contact(keeper.id)
                owned[current.id] = current; index(current)
            } else {
                // A source-less row is new only after ruling out a unique full
                // field match in this account. Never use content to relink an unknown source ID.
                if (candidate.resource.isNullOrEmpty() && emptyText && !candidate.hasPhoto) { checked[candidate.id] = candidate.version; unverified++; continue }
                val json = remote?.let { JSONObject(baseline(it, null)) } ?: JSONObject()
                val remoteFields = remote?.let(::project)
                val divergent = remoteFields != null && candidate.dirty && (candidate.deleted || PeopleApi.EDITABLE_FIELDS.any {
                    it != "memberships" && (candidate.fields[it] ?: "[]") != "[]" && (candidate.fields[it] ?: "[]") != (remoteFields[it] ?: "[]")
                })
                if (remote != null && candidate.dirty && !candidate.deleted) {
                    // Transfers have no original baseline. Omitted cloud fields
                    // are not evidence of a local deletion; leave them out of the update mask.
                    for (field in PeopleApi.EDITABLE_FIELDS) if ((candidate.fields[field] ?: "[]") == "[]") json.put(field, org.json.JSONArray())
                }
                json.put("_imports", org.json.JSONArray().put(importSignature(candidate)))
                val values = ContentValues().apply {
                    put(RawContacts.SOURCE_ID, remote?.resource); put(RawContacts.SYNC1, remote?.etag)
                    put(RawContacts.SYNC2, json.toString()); put(RawContacts.SYNC4, backendOwner)
                    // DIRTY is set by Switch's insert itself. Without an original
                    // etag/baseline a differing value could be an edit or stale
                    // source data; retain it as a conflict, never overwrite Google.
                    if (divergent) put(RawContacts.SYNC3, JSONObject().put("kind", "conflict").put("reason", "unverified_import").toString())
                    put(RawContacts.RAW_CONTACT_IS_READ_ONLY, if (prefs.mode == SyncMode.TWO_WAY) 0 else 1)
                }
                provider.applyBatch(arrayListOf(assertImport(candidate), ContentProviderOperation.newUpdate(syncUri(RawContacts.CONTENT_URI))
                    .withSelection(rawScope(candidate.id), args).withValues(values).withExpectedCount(1).build()))
                val current = contact(candidate.id)
                owned[current.id] = current; index(current)
                checked.remove(candidate.id)
            }
        } catch (error: UnreadableContact) { checked[candidate.id] = candidate.version; unverified++ }
        prefs.importChecks(backendOwner, checked)
        return unverified
    }
    private fun collapseImport(candidate: LocalContact, keeper: LocalContact, remote: Person?, fetch: ((String) -> Person?)? = null): Boolean {
        if (candidate.unsupported || candidate.deleted || keeper.deleted) return false
        val json = state(keeper.id)
        val signature = importSignature(candidate)
        val signatures = importSignatures(json)
        val sameFields = importFields(candidate.fields) in setOf(importFields(keeper.fields), importFields(keeper.baseline))
        val remoteBlocksPhoto = remote != null && (remote.deleted || remote.photoUnreadable() || ContactPhotos.reference(remote) != null)
        var copyPhoto = signature !in signatures && sameFields && candidate.hasPhoto && !keeper.hasPhoto &&
            prefs.mode == SyncMode.TWO_WAY && !remoteBlocksPhoto && !json.optBoolean("_photoDeleted") &&
            photoBaseline(json) == null && (json.isNull("_photoRemote") || json.optString("_photoRemote").isEmpty())
        val keeperResource = keeper.resource
        if (copyPhoto && fetch != null && keeperResource != null) {
            // List snapshots can lag behind a recent cloud photo write or deletion; verify via direct read before
            // copying the local photo and deleting the imported row.
            val live = fetch(keeperResource)
            if (live == null || live.deleted || live.photoUnreadable() || ContactPhotos.reference(live) != null) copyPhoto = false
        }
        // Google re-encodes and resizes every uploaded photo, so a copy's photo bytes never match the photo Google serves
        // back. With the same contact data (and either a matching source ID or a non-name field, so two different people
        // sharing only a name and different photos are never collapsed), a clean Google-backed keeper's photo wins only
        // while Google still has a live photo for that contact: the copy and its photo are dropped, its labels and
        // favorite are kept. Image comparison could not tell a re-encode from a small edit either.
        val hasIdentifyingDetail = !candidate.resource.isNullOrEmpty() ||
            candidate.fields.any { (field, value) -> field != "names" && field != "memberships" && value != "[]" }
        val googlePhotoWins = sameFields && hasIdentifyingDetail && keeper.hasPhoto && !keeper.dirty &&
            keeper.pending == null && keeper.resource != null && !keeper.unsupported &&
            remote != null && !remote.deleted && ContactPhotos.reference(remote) != null
        if (signature !in signatures && (!sameFields || candidate.hasPhoto && !copyPhoto && !googlePhotoWins &&
                signature.split(':')[1] != importSignature(keeper).split(':')[1])) return false
        val operations = arrayListOf(assertImport(candidate), assertVersion(keeper))
        if (signature in signatures) {
            // The entire import (including photo, favorite and memberships) was
            // accounted for already. Keep subsequent edits and pending journals.
            operations.add(ContentProviderOperation.newDelete(syncUri(RawContacts.CONTENT_URI))
                .withSelection(rawScope(candidate.id), args).withExpectedCount(1).build())
            provider.applyBatch(operations)
            return true
        }
        if (keeper.pending != null) return false
        val candidateHasDisplayPhoto = copyPhoto && provider.query(Data.CONTENT_URI, arrayOf(Photo.PHOTO_FILE_ID),
            "${Data.RAW_CONTACT_ID}=? AND ${Data.MIMETYPE}=?", arrayOf(candidate.id.toString(), Photo.CONTENT_ITEM_TYPE), null)!!.use {
            it.moveToFirst() && !it.isNull(0) && it.getLong(0) > 0L
        }
        val photo = if (copyPhoto) {
            val bytes = photoBytes(PhotoContact(candidate, photoToken(candidate.id), null, null)) ?: throw UnreadableContact()
            if (bytes.size > 256 * 1024) PhotoEncoding.providerBytes(bytes) else bytes
        } else null
        // Memberships identify labels, not people. Retain any new imported label
        // when removing a repeated copy of the same complete contact data.
        fun groupIds(id: Long) = provider.query(Data.CONTENT_URI, arrayOf(GroupMembership.GROUP_ROW_ID),
            "${Data.RAW_CONTACT_ID}=? AND ${Data.MIMETYPE}=?", arrayOf(id.toString(), GroupMembership.CONTENT_ITEM_TYPE), null)!!.use { cursor ->
            buildSet { while (cursor.moveToNext()) add(cursor.getLong(0)) }
        }
        val groups = groupIds(candidate.id) - groupIds(keeper.id)
        val newStarred = starred(candidate.id) && !starred(keeper.id)
        for (id in groups) operations.add(ContentProviderOperation.newInsert(syncUri(Data.CONTENT_URI))
            .withValue(Data.RAW_CONTACT_ID, keeper.id).withValue(Data.MIMETYPE, GroupMembership.CONTENT_ITEM_TYPE).withValue(GroupMembership.GROUP_ROW_ID, id).build())
        if (photo != null) {
            operations.add(ContentProviderOperation.newDelete(syncUri(Data.CONTENT_URI))
                .withSelection("${Data.RAW_CONTACT_ID}=? AND ${Data.MIMETYPE}=?", arrayOf(keeper.id.toString(), Photo.CONTENT_ITEM_TYPE)).build())
            operations.add(ContentProviderOperation.newInsert(syncUri(Data.CONTENT_URI))
                .withValue(Data.RAW_CONTACT_ID, keeper.id).withValue(Data.MIMETYPE, Photo.CONTENT_ITEM_TYPE).withValue(Photo.PHOTO, photo).build())
            // ContactsProvider2's photo handler can silently return ID 0 on decode failure or drop the display photo
            // file on disk error. Assert the persisted row inside the same transaction before deleting candidate.
            val persisted = "${Data.RAW_CONTACT_ID}=? AND ${Data.MIMETYPE}=? AND ${Photo.PHOTO} IS NOT NULL AND length(${Photo.PHOTO})>0" +
                if (candidateHasDisplayPhoto) " AND ${Photo.PHOTO_FILE_ID} IS NOT NULL AND ${Photo.PHOTO_FILE_ID}>0" else ""
            operations.add(ContentProviderOperation.newAssertQuery(syncUri(Data.CONTENT_URI))
                .withSelection(persisted, arrayOf(keeper.id.toString(), Photo.CONTENT_ITEM_TYPE))
                .withExpectedCount(1).build())
        }
        json.put("_imports", org.json.JSONArray((signatures + signature).toList()))
        val values = ContentValues().apply {
            put(RawContacts.SYNC2, json.toString())
            if (newStarred) put(RawContacts.STARRED, 1)
            if (groups.isNotEmpty() || newStarred || photo != null) put(RawContacts.DIRTY, 1)
        }
        operations.add(ContentProviderOperation.newUpdate(syncUri(RawContacts.CONTENT_URI)).withSelection(rawScope(keeper.id), args).withValues(values).withExpectedCount(1).build())
        operations.add(ContentProviderOperation.newDelete(syncUri(RawContacts.CONTENT_URI)).withSelection(rawScope(candidate.id), args).withExpectedCount(1).build())
        try {
            provider.applyBatch(operations)
        } catch (error: android.content.OperationApplicationException) {
            if (photo == null) throw error
            // Distinguish a failed photo persistence assertion from a concurrent row edit so a bad photo
            // holds only this candidate as unverified while concurrent edits still abort cleanly.
            val unchanged = runCatching { provider.applyBatch(arrayListOf(assertImport(candidate), assertVersion(keeper))); true }.getOrDefault(false)
            if (unchanged) throw UnreadableContact() else throw error
        }
        return true
    }
    /** The SYNC2 that [write] stores for [person], carrying photo and import state over from [previous]. */
    private fun baseline(person: Person, previous: JSONObject?): String = JSONObject().apply {
        val incomplete = person.incompleteFields()
        for ((key, value) in project(person)) {
            if (key in incomplete && previous != null && previous.has(key)) put(key, previous.get(key))
            else put(key, org.json.JSONArray(value))
        }
        if (previous != null) {
            previous.optJSONObject("_photo")?.let { put("_photo", it) }
            previous.optJSONArray("_imports")?.let { put("_imports", it) }
        }
        if (person.photoUnreadable()) {
            if (previous != null) {
                if (previous.has("_photoRemote")) put("_photoRemote", previous.get("_photoRemote"))
                if (previous.has("_photoRevision")) put("_photoRevision", previous.get("_photoRevision"))
                if (previous.optBoolean("_photoDeleted")) put("_photoDeleted", true)
            }
            put("_photoUnreadable", true)
        } else {
            val ref = ContactPhotos.reference(person)
            if (previous != null) {
                val hadRemote = !previous.isNull("_photoRemote") && previous.optString("_photoRemote").isNotEmpty()
                if (ref == null && (previous.optBoolean("_photoDeleted") || hadRemote)) put("_photoDeleted", true)
            }
            put("_photoRemote", ref ?: JSONObject.NULL)
            put("_photoRevision", ContactPhotos.revision(person))
        }
    }.toString()
    private fun photoDirty(existing: LocalContact?): Boolean {
        if (existing == null) return false
        return try { photoToken(existing.id) != (photoBaseline(state(existing.id))?.token ?: ContactPhotos.NONE) }
        catch (error: UnreadableContact) { true }
    }

    override fun apply(person: Person, existing: LocalContact?, readOnly: Boolean) {
        write(person, existing, readOnly, person, false)
    }
    override fun isUpToDate(existing: LocalContact, remote: Person): Boolean {
        check(prefs.mode != SyncMode.OFF)
        // Android 17 ContactsProvider2 (enforce_strict_sql_checks) rejects RAW_CONTACT_IS_READ_ONLY in RawContacts
        // query projections; configureMode() already maintains read-only mode in bulk before ContactsSync runs.
        val (stored, starred) = provider.query(RawContacts.CONTENT_URI, arrayOf(RawContacts.SYNC2, RawContacts.STARRED),
            "${rawScope(existing.id)} AND ${RawContacts.VERSION}=? AND ${RawContacts.SYNC4}=?",
            args + arrayOf(existing.version.toString(), backendOwner), null)!!.use {
            if (!it.moveToFirst() || it.isNull(0)) return false
            JSONObject(it.getString(0)) to (it.getLong(1) != 0L)
        }
        // The same values write() would store; a legacy baseline (e.g. without memberships) differs and is rewritten.
        val membershipsIncomplete = "memberships" in remote.incompleteFields()
        val expectedStarred = when {
            membershipsIncomplete -> starred
            groupStore != null -> (groupStore.starredResource ?: STARRED) in Memberships.resources(remote)
            privateBackend && remote.json.has("_privateStarred") -> remote.json.getBoolean("_privateStarred")
            else -> starred
        }
        val photoClean = try { photoToken(existing.id) == (photoBaseline(stored)?.token ?: ContactPhotos.NONE) }
            catch (error: UnreadableContact) { false }
        return starred == expectedStarred && photoClean &&
            canonical(stored) == canonical(JSONObject(baseline(remote, stored)))
    }
    private fun write(person: Person, existing: LocalContact?, readOnly: Boolean, remoteBaseline: Person, dirty: Boolean) {
        check(prefs.mode != SyncMode.OFF)
        val previous = existing?.let { state(it.id) }
        if (groupStore != null && existing?.resource != null && previous?.has("memberships") == false) {
            val legacy = contact(existing.id)
            if (legacy.unsupported) throw UnreadableContact() // Do not reinterpret pre-mapping native edits as cloud changes.
        }
        val preserved = if (existing != null && previous != null) person.incompleteFields().filter { previous.has(it) }.toSet() else emptySet()
        val updateMemberships = groupStore != null && "memberships" !in preserved
        val memberships = if (updateMemberships) Memberships.resources(person) else emptySet()
        // Resolve groups BEFORE computing baseline() so newly discovered ignored system groups are excluded from SYNC2 too.
        val membershipIds = mutableListOf<Long>()
        if (updateMemberships) for (resource in memberships) {
            if (groupApi?.isIgnoredGroup(resource) == true) continue
            val existingId = groupStore!!.id(resource)
            if (existingId != null) membershipIds.add(existingId)
            else if (groupApi != null) groupStore.resolveOrIgnore(resource, groupApi)?.let(membershipIds::add)
            else throw UnreadableContact("unresolved_group")
        }
        val operations = arrayListOf<ContentProviderOperation>()
        existing?.let { operations.add(assertVersion(it)) }
        val rawIndex = operations.size
        val values = ContentValues().apply {
            put(RawContacts.ACCOUNT_NAME, account.name); put(RawContacts.ACCOUNT_TYPE, account.type)
            put(RawContacts.SOURCE_ID, person.resource); put(RawContacts.SYNC1, person.etag)
            put(RawContacts.SYNC2, baseline(remoteBaseline, previous)); putNull(RawContacts.SYNC3); put(RawContacts.SYNC4, backendOwner)
            put(RawContacts.DIRTY, if (dirty || photoDirty(existing)) 1 else 0)
            if (updateMemberships) put(RawContacts.STARRED, if ((groupStore?.starredResource ?: STARRED) in memberships) 1 else 0)
            put(RawContacts.RAW_CONTACT_IS_READ_ONLY, if (readOnly || prefs.mode != SyncMode.TWO_WAY) 1 else 0)
            if (groupStore == null && "memberships" !in preserved && privateBackend && person.json.has("_privateStarred")) {
                put(RawContacts.STARRED, if (person.json.getBoolean("_privateStarred")) 1 else 0)
            }
        }
        operations.add(if (existing == null) ContentProviderOperation.newInsert(syncUri(RawContacts.CONTENT_URI)).withValues(values).build()
            else ContentProviderOperation.newUpdate(syncUri(RawContacts.CONTENT_URI)).withSelection(rawScope(existing.id), args).withValues(values).withExpectedCount(1).build())
        if (existing != null) {
            val deleteMimes = ContactFieldMapper.specs.filter { it.field !in preserved }.map { it.mime }.toMutableSet()
            val preserveBirthdays = "birthdays" in preserved
            val preserveEvents = "events" in preserved
            if (!preserveBirthdays && !preserveEvents) deleteMimes.add(Event.CONTENT_ITEM_TYPE)
            if (deleteMimes.isNotEmpty()) {
                operations.add(ContentProviderOperation.newDelete(syncUri(Data.CONTENT_URI)).withSelection(
                    "${Data.RAW_CONTACT_ID}=? AND ${Data.MIMETYPE} IN (${deleteMimes.joinToString(",") { "?" }})",
                    arrayOf(existing.id.toString()) + deleteMimes).build())
            }
            if (preserveBirthdays != preserveEvents) {
                val eventPredicate = if (preserveEvents) "${Event.TYPE}=?" else "(${Event.TYPE} IS NULL OR ${Event.TYPE}!=?)"
                operations.add(ContentProviderOperation.newDelete(syncUri(Data.CONTENT_URI)).withSelection(
                    "${Data.RAW_CONTACT_ID}=? AND ${Data.MIMETYPE}=? AND $eventPredicate",
                    arrayOf(existing.id.toString(), Event.CONTENT_ITEM_TYPE, Event.TYPE_BIRTHDAY.toString())).build())
            }
        }
        if (updateMemberships) {
            val delete = ContentProviderOperation.newDelete(syncUri(Data.CONTENT_URI)).withSelection(
                "${Data.RAW_CONTACT_ID}=? AND ${Data.MIMETYPE}=?", arrayOf((existing?.id ?: 0L).toString(), GroupMembership.CONTENT_ITEM_TYPE))
            if (existing == null) delete.withSelectionBackReference(0, rawIndex)
            operations.add(delete.build())
        }
        val rows = ContactFieldMapper.rows(person, preserved) + membershipIds.map { id -> ContentValues().apply {
            put(Data.MIMETYPE, GroupMembership.CONTENT_ITEM_TYPE); put(GroupMembership.GROUP_ROW_ID, id)
        } }
        for (row in rows) {
            val operation = ContentProviderOperation.newInsert(syncUri(Data.CONTENT_URI)).withValues(row)
            if (existing == null) operation.withValueBackReference(Data.RAW_CONTACT_ID, rawIndex)
            else operation.withValue(Data.RAW_CONTACT_ID, existing.id)
            operations.add(operation.build())
        }
        provider.applyBatch(operations)
    }
    override fun remove(existing: LocalContact) {
        check(prefs.mode != SyncMode.OFF)
        provider.applyBatch(arrayListOf(assertVersion(existing), ContentProviderOperation.newDelete(syncUri(RawContacts.CONTENT_URI))
            .withSelection(rawScope(existing.id), args).withExpectedCount(1).build()))
    }
    override fun begin(existing: LocalContact, pending: JSONObject): LocalContact {
        check(prefs.mode == SyncMode.TWO_WAY)
        check(existing.resource != null || prefs.uploadNewContacts) { "Uploading new/imported contacts is disabled" }
        provider.applyBatch(arrayListOf(assertVersion(existing), ContentProviderOperation.newUpdate(syncUri(RawContacts.CONTENT_URI))
            .withSelection(rawScope(existing.id), args).withValue(RawContacts.SYNC3, pending.toString())
            .withValue(RawContacts.SYNC4, backendOwner).withExpectedCount(1).build()))
        val current = contact(existing.id)
        if (current.fields != existing.fields || current.deleted != existing.deleted) {
            rejected(current) // No network request has been dispatched yet.
            throw IllegalStateException("Contact changed before upload")
        }
        return current
    }
    override fun rejected(existing: LocalContact) {
        provider.update(syncUri(RawContacts.CONTENT_URI), ContentValues().apply { putNull(RawContacts.SYNC3) }, rawScope(existing.id), args)
    }
    override fun acknowledge(existing: LocalContact, remote: Person?) {
        val current = contact(existing.id)
        if (remote == null) {
            // A concurrent edit must survive an acknowledged remote deletion.
            if (current.version == existing.version && current.deleted) remove(current)
            else throw IllegalStateException("Contact changed during deletion")
        } else if (current.version == existing.version) apply(remote, current, prefs.mode != SyncMode.TWO_WAY)
        else {
            val sent = existing.pending?.optJSONObject("local")?.let { ContactsSync.jsonFields(it) } ?: existing.fields
            val merged = JSONObject(remote.json.toString())
            val remainingIncomplete = remote.incompleteFields().toMutableSet()
            for (field in PeopleApi.EDITABLE_FIELDS) {
                if ((current.fields[field] ?: "[]") != (sent[field] ?: "[]")) {
                    val value = if (field == "memberships" && field !in remainingIncomplete) {
                        Memberships.merge(sent[field], current.fields[field], project(remote)[field])
                    } else current.fields[field] ?: "[]"
                    merged.put(field, org.json.JSONArray(value))
                    remainingIncomplete.remove(field)
                }
            }
            if (remainingIncomplete.isEmpty()) merged.remove("_privateIncomplete")
            else merged.put("_privateIncomplete", org.json.JSONArray(remainingIncomplete.toList()))
            // Merge unchanged fields from the server, retain subsequent local
            // edits, and keep the actual server response as the next baseline.
            write(Person.parse(merged), current, prefs.mode != SyncMode.TWO_WAY, remote, true)
        }
    }
    /** A Photo data row: [stored] when it holds a display photo file or thumbnail bytes. */
    private class PhotoRow(val id: Long, val version: Long, val marker: String?, val stored: Boolean)
    private fun photoRow(values: ContentValues) = PhotoRow(values.getAsLong(Data._ID), values.getAsLong(Data.DATA_VERSION) ?: 0L,
        values.getAsString(Data.SYNC1), values.getAsLong(Photo.PHOTO_FILE_ID) != null || values.getAsByteArray(Photo.PHOTO)?.isNotEmpty() == true)
    private fun photoToken(rows: List<PhotoRow>): String {
        val row = rows.firstOrNull() ?: return ContactPhotos.NONE
        if (rows.size != 1) throw UnreadableContact()
        if (!row.stored) return ContactPhotos.NONE
        // AOSP initializes DATA_VERSION=0 and increments it on every data update.
        // A sync-created immutable row carries its nonce only while unedited.
        val untouched = row.marker != null && (row.marker.startsWith(PHOTO_MARKER) && row.version == 0L ||
            row.marker.startsWith(LEGACY_PHOTO_MARKER) && row.version <= 1L)
        return if (untouched) "sync:${row.marker}" else "${row.id}:${row.version}"
    }
    private fun photoToken(id: Long): String = provider.query(Data.CONTENT_URI,
        arrayOf(Data._ID, Data.DATA_VERSION, Data.SYNC1, Photo.PHOTO_FILE_ID, Photo.PHOTO),
        "${Data.RAW_CONTACT_ID}=? AND ${Data.MIMETYPE}=?", arrayOf(id.toString(), Photo.CONTENT_ITEM_TYPE), null)!!.use {
        photoToken(ContactFieldMapper.readRows(it).map(::photoRow))
    }
    /** Photo rows of many raw contacts in a few queries, without moving thumbnail bytes. */
    private fun photoRows(ids: List<Long>): Map<Long, List<PhotoRow>> {
        val result = mutableMapOf<Long, MutableList<PhotoRow>>()
        for (chunk in ids.chunked(500)) {
            val selection = "${Data.MIMETYPE}=? AND ${Data.RAW_CONTACT_ID} IN (${chunk.joinToString(",")})"
            val mime = arrayOf(Photo.CONTENT_ITEM_TYPE)
            val withBytes = provider.query(Data.CONTENT_URI, arrayOf(Data._ID),
                "$selection AND ${Photo.PHOTO} IS NOT NULL AND length(${Photo.PHOTO})>0", mime, null)!!.use { cursor ->
                buildSet { while (cursor.moveToNext()) add(cursor.getLong(0)) }
            }
            provider.query(Data.CONTENT_URI, arrayOf(Data._ID, Data.RAW_CONTACT_ID, Data.DATA_VERSION, Data.SYNC1, Photo.PHOTO_FILE_ID),
                selection, mime, null)!!.use { cursor ->
                while (cursor.moveToNext()) result.getOrPut(cursor.getLong(1)) { mutableListOf() }.add(PhotoRow(cursor.getLong(0),
                    cursor.getLong(2), cursor.getString(3), !cursor.isNull(4) || cursor.getLong(0) in withBytes))
            }
        }
        return result
    }
    private fun photoContact(row: LocalContact, state: JSONObject, token: String, unreadable: Boolean) = PhotoContact(row, token,
        photoBaseline(state), if (state.isNull("_photoRemote")) null else state.optString("_photoRemote").takeIf { it.isNotEmpty() }, unreadable,
        if (state.isNull("_photoRevision")) null else state.optString("_photoRevision"),
        remoteKnownNone = state.has("_photoRemote") && state.isNull("_photoRemote") && !state.optBoolean("_photoUnreadable"))
    /**
     * Reads raw contact columns and photo rows only, never names, numbers or labels: photo sync visits every contact each
     * pass, but writes only a few. The returned contacts carry no fields or baseline; the photo write paths reload their row.
     */
    override fun photoContacts(): List<PhotoContact> {
        val raws = provider.query(RawContacts.CONTENT_URI, arrayOf(RawContacts._ID, RawContacts.VERSION, RawContacts.SOURCE_ID,
            RawContacts.SYNC1, RawContacts.SYNC2, RawContacts.SYNC3, RawContacts.DIRTY, RawContacts.DELETED),
            "$scope AND ${RawContacts.SYNC4}=?", args + backendOwner, "${RawContacts._ID} ASC")!!.use { ContactFieldMapper.readRows(it) }
        val photos = photoRows(raws.map { it.getAsLong(RawContacts._ID) })
        return raws.map { raw ->
            val id = raw.getAsLong(RawContacts._ID)
            val state = raw.getAsString(RawContacts.SYNC2)?.let(::JSONObject) ?: JSONObject()
            var unreadable = false
            val token = try { photoToken(photos[id].orEmpty()) } catch (error: UnreadableContact) { unreadable = true; "unreadable" }
            val contact = LocalContact(id, raw.getAsLong(RawContacts.VERSION), raw.getAsString(RawContacts.SOURCE_ID),
                raw.getAsString(RawContacts.SYNC1), emptyMap(), emptyMap(), raw.getAsLong(RawContacts.DIRTY) != 0L,
                raw.getAsLong(RawContacts.DELETED) != 0L, raw.getAsString(RawContacts.SYNC3)?.let(::JSONObject),
                hasPhoto = unreadable || token != ContactPhotos.NONE, photoRevision = photoBaseline(state)?.revision)
            photoContact(contact, state, token, unreadable)
        }
    }
    /** One contact with its fields loaded, for the photo write paths. */
    private fun photoContact(id: Long): PhotoContact {
        val row = contact(id)
        var unreadable = false
        val token = try { photoToken(id) } catch (error: UnreadableContact) { unreadable = true; "unreadable" }
        return photoContact(row, state(id), token, unreadable)
    }
    override fun photoBytes(existing: PhotoContact): ByteArray? {
        if (existing.token == ContactPhotos.NONE) return null
        val uri = syncUri(ContentUris.withAppendedId(RawContacts.CONTENT_URI, existing.contact.id).buildUpon().appendPath("display_photo").build())
        try {
            provider.openAssetFile(uri, "r")?.use { asset ->
                asset.createInputStream().use { input ->
                    val out = ByteArrayOutputStream(); val buffer = ByteArray(8192)
                    while (true) {
                        val count = input.read(buffer); if (count < 0) break
                        if (out.size() + count > ContactPhotos.MAX_BYTES) throw UnreadableContact()
                        out.write(buffer, 0, count)
                    }
                    if (out.size() == 0) throw UnreadableContact()
                    return out.toByteArray()
                }
            }
        } catch (error: java.io.FileNotFoundException) { /* Older providers may have only a thumbnail. */ }
        return provider.query(Data.CONTENT_URI, arrayOf(Photo.PHOTO), "${Data.RAW_CONTACT_ID}=? AND ${Data.MIMETYPE}=?",
            arrayOf(existing.contact.id.toString(), Photo.CONTENT_ITEM_TYPE), null)!!.use {
            if (!it.moveToFirst() || it.isNull(0)) throw UnreadableContact()
            it.getBlob(0).also { bytes -> if (bytes.isEmpty() || bytes.size > ContactPhotos.MAX_BYTES) throw UnreadableContact() }
        }
    }
    override fun beginPhoto(existing: PhotoContact, pending: JSONObject): PhotoContact {
        val full = contact(existing.contact.id)
        if (full.version != existing.contact.version) throw IllegalStateException("Photo changed before upload")
        val saved = begin(full, pending)
        val current = photoContact(saved.id)
        if (current.token != existing.token) { rejected(current.contact); throw IllegalStateException("Photo changed before upload") }
        return current
    }
    override fun rejectPhoto(existing: PhotoContact) = rejected(existing.contact)
    private fun textDirty(contact: LocalContact) = contact.deleted || contact.unsupported || contact.fields != contact.baseline
    /** Clears DIRTY on contacts that match their baseline in every field and photo (CYC-965: photos installed with
     *  IS_PRIMARY read as edited, which kept them out of every pull and counted a conflict each pass). Only with labels
     *  mapped, where a starred change is a memberships field; each row is cleared only if unchanged since it was read. */
    fun clearUnchangedDirty(): Int {
        check(prefs.mode != SyncMode.OFF)
        if (groupStore == null) return 0
        var cleared = 0
        // Only owned DIRTY rows without a journal are read in full; a clean address book costs one query.
        for (contact in readContacts("$scope AND ${RawContacts.SYNC4}=? AND ${RawContacts.DIRTY}!=0 AND ${RawContacts.SYNC3} IS NULL", args + backendOwner)) {
            if (contact.resource == null || textDirty(contact) || photoDirty(contact)) continue
            try {
                provider.applyBatch(arrayListOf(assertVersion(contact), ContentProviderOperation.newUpdate(syncUri(RawContacts.CONTENT_URI))
                    .withSelection(rawScope(contact.id), args).withValue(RawContacts.DIRTY, 0).withExpectedCount(1).build()))
                cleared++
            } catch (error: android.content.OperationApplicationException) { /* Edited meanwhile: the next pass decides. */ }
        }
        return cleared
    }
    private fun photoState(json: JSONObject, token: String, remote: Person, hash: String?): JSONObject = json.apply {
        val hadPhoto = photoBaseline(this)?.remote != null || (!isNull("_photoRemote") && optString("_photoRemote").isNotEmpty())
        val ref = ContactPhotos.reference(remote)
        if (token == ContactPhotos.NONE && ref == null && hadPhoto) put("_photoDeleted", true)
        else if (token != ContactPhotos.NONE || ref != null) remove("_photoDeleted")
        put("_photo", JSONObject().put("token", token).put("remote", ref ?: JSONObject.NULL).put("revision", ContactPhotos.revision(remote)).put("hash", hash ?: JSONObject.NULL))
        put("_photoRemote", ref ?: JSONObject.NULL); put("_photoRevision", ContactPhotos.revision(remote))
        remove("_photoUnreadable")
    }
    override fun completePhoto(existing: PhotoContact, remote: Person, sentToken: String, remoteHash: String?) {
        check(prefs.mode != SyncMode.OFF)
        val current = photoContact(existing.contact.id)
        if (existing.contact.pending != null) check(current.contact.pending?.let(::canonical) == canonical(existing.contact.pending)) { "Photo operation changed" }
        val values = ContentValues().apply {
            put(RawContacts.SYNC2, photoState(state(current.contact.id), sentToken, remote, remoteHash).toString())
            putNull(RawContacts.SYNC3)
            if (current.contact.baseline == project(remote)) put(RawContacts.SYNC1, remote.etag)
            put(RawContacts.DIRTY, if (textDirty(current.contact) || current.token != sentToken) 1 else 0)
        }
        provider.applyBatch(arrayListOf(assertVersion(current.contact), ContentProviderOperation.newUpdate(syncUri(RawContacts.CONTENT_URI))
            .withSelection(rawScope(current.contact.id), args).withValues(values).withExpectedCount(1).build()))
    }
    override fun installPhoto(existing: PhotoContact, remote: Person, bytes: ByteArray?) {
        check(prefs.mode != SyncMode.OFF)
        // photoContacts() rows carry no fields; textDirty and the etag decision need this row's. A changed row fails the
        // version assertion below.
        val contact = contact(existing.contact.id)
        val prepared = bytes?.let(PhotoEncoding::providerBytes)
        val marker = PHOTO_MARKER + UUID.randomUUID()
        val token = if (prepared == null) ContactPhotos.NONE else "sync:$marker"
        val operations = arrayListOf(assertVersion(existing.contact), ContentProviderOperation.newDelete(syncUri(Data.CONTENT_URI))
            .withSelection("${Data.RAW_CONTACT_ID}=? AND ${Data.MIMETYPE}=?", arrayOf(existing.contact.id.toString(), Photo.CONTENT_ITEM_TYPE)).build())
        if (prepared != null) operations.add(ContentProviderOperation.newInsert(syncUri(Data.CONTENT_URI))
            .withValue(Data.RAW_CONTACT_ID, existing.contact.id).withValue(Data.MIMETYPE, Photo.CONTENT_ITEM_TYPE)
            .withValue(Data.SYNC1, marker).withValue(Photo.PHOTO, prepared).build())
        val values = ContentValues().apply {
            put(RawContacts.SYNC2, photoState(state(existing.contact.id), token, remote, bytes?.let(ContactPhotos::hash)).toString())
            putNull(RawContacts.SYNC3) // Closes a lost-reply photo journal in the same batch.
            put(RawContacts.DIRTY, if (textDirty(contact)) 1 else 0)
            if (contact.baseline == project(remote)) put(RawContacts.SYNC1, remote.etag)
        }
        operations.add(ContentProviderOperation.newUpdate(syncUri(RawContacts.CONTENT_URI)).withSelection(rawScope(existing.contact.id), args)
            .withValues(values).withExpectedCount(1).build())
        provider.applyBatch(operations)
    }

}
