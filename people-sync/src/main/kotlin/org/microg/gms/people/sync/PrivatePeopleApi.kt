/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.people.sync

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.math.BigInteger
import java.net.URLEncoder

class PeopleClientUpdateRequired : IOException("Contacts client needs an update")
class ContactsTwoWayUnavailable : IllegalStateException("Two-way contacts sync is not available")

/** One context definition for sync, direct reads and non-enabling probes. */
class PrivatePeopleContext(val version: String) {
    init { require(version.matches(Regex("[0-9]{1,3}\\.[0-9]{1,2}\\.[0-9]{1,2}"))) }
    // Canonical system IDs must match group list/get. GDATA compatibility
    // projects starred/My Contacts into different legacy IDs. Never mix cursors.
    val binding get() = "fsa2-normal-v2:$version:${PrivatePeopleApi.READ_MASK}"
    fun json() = JSONObject().put("clientVersion", JSONObject().put("clientType", CLIENT_TYPE).put("clientVersion", version))
        .put("migrationOptions", JSONObject().put("useNewRequestMaskBehavior", true))
    fun parameters() = linkedMapOf("context.clientVersion.clientType" to CLIENT_TYPE,
        "context.clientVersion.clientVersion" to version, "context.migrationOptions.useNewRequestMaskBehavior" to "true")
    fun syncParameters(mask: String, pageSize: Int, syncToken: String? = null, pageToken: String? = null) = parameters().apply {
        put("pageSize", pageSize.toString())
        put("syncParameters.fullSyncOption", if (syncToken == null) "FULL_SYNC_OK" else "FULL_SYNC_UNDESIRABLE")
        put("requestMask.includeField", mask); put("requestMask.productContactGroup", "PRODUCT_BESTIES")
        put("mergedPersonSourceOptions.personModelParams.personModel", "CONTACT_CENTRIC")
        put("mergedPersonSourceOptions.includedProfileStates", "CORE_ID")
        syncToken?.let { put("syncParameters.syncToken", it) }; pageToken?.let { put("pageToken", it) }
    }
    companion object {
        const val CLIENT_TYPE = "GMS FSA2"
        fun fromGmsVersionCode(code: Int): PrivatePeopleContext {
            require(code >= 10_000_000)
            return PrivatePeopleContext("${code / 10_000_000}.${code / 100_000 % 100}.${code / 1000 % 100}")
        }
    }
}

/** Private REST client. Every mutation rechecks the opt-in immediately before dispatch. */
class PrivatePeopleApi(private val transport: HttpTransport, val context: PrivatePeopleContext,
    private val canUpload: () -> Boolean = { false }, private val deviceInfo: String = "microG - Android",
    private val diagnostics: SyncDiagnostics? = null) : ContactsApi, PhotosApi, GroupsApi {
    companion object {
        const val ORIGIN = "https://people-pa.googleapis.com/v2/"
        // Google's sync generates new contact IDs as (random & MASK) | BIT; other IDs are rejected.
        private const val CLIENT_ID_MASK = 0x7fffffff87ffffffL
        private const val CLIENT_ID_BIT = 0x08000000L
        fun isClientContactId(value: String): Boolean {
            if (!value.matches(Regex("[1-9][0-9]{0,18}"))) return false
            val id = value.toLongOrNull() ?: return false
            return id and CLIENT_ID_MASK.inv() == CLIENT_ID_BIT // bits 27-30 = 0001, bit 63 clear
        }
        const val OWNER = "microg-people-fsa2-read-v1"
        private val fields = linkedMapOf("name" to "names", "phone" to "phoneNumbers", "email" to "emailAddresses",
            "address" to "addresses", "organization" to "organizations", "about" to "biographies", "birthday" to "birthdays",
            "nickname" to "nicknames", "website" to "urls", "relation" to "relations", "event" to "events", "im" to "imClients",
            "sipAddress" to "sipAddresses", "userDefined" to "userDefined", "photo" to "photos")
        // Private field masks use singular snake_case paths, not public v1 names.
        val READ_MASK = (listOf("metadata", "name", "phone", "email", "address", "organization", "about", "birthday",
            "nickname", "website", "relation", "event", "im", "sip_address", "user_defined", "photo", "contact_group_membership", "client_data"))
            .joinToString(",") { "person.$it" }
        val SYSTEM_GROUPS = setOf("starred", "friends", "family", "coworkers", "myContacts", "chatBuddies", "all", "blocked")
        private val OPTIONAL_SYSTEM_GROUP_RESOURCES = setOf("chatBuddies", "all", "blocked").map { "contactGroups/fsa_s_$it" }.toSet()
        private val SYSTEM_GROUP_ENUMS = mapOf(
            "MY_CONTACTS" to "myContacts", "STARRED" to "starred", "FRIENDS" to "friends",
            "FAMILY" to "family", "COWORKERS" to "coworkers",
            "CHAT_BUDDIES" to "chatBuddies", "BLOCKED" to "blocked", "ALL" to "all"
        )
        private val SYSTEM_GROUP_TITLES = mapOf(
            "myContacts" to "My Contacts", "starred" to "Starred", "friends" to "Friends",
            "family" to "Family", "coworkers" to "Coworkers",
            "chatBuddies" to "Chat contacts", "all" to "All Contacts", "blocked" to "Blocked"
        )
        fun groupResource(id: String): String = if (id in SYSTEM_GROUPS) "contactGroups/fsa_s_$id" else "contactGroups/fsa_g_${groupHex(id)}"
        private fun groupId(resource: String): String {
            val id = when {
                resource.startsWith("contactGroups/fsa_s_") -> resource.removePrefix("contactGroups/fsa_s_").also { require(it in SYSTEM_GROUPS) }
                resource.startsWith("contactGroups/fsa_g_") -> groupHex(resource.removePrefix("contactGroups/fsa_g_"))
                else -> throw IllegalArgumentException("Invalid private group resource")
            }
            require(groupResource(id) == resource); return id
        }
        fun isPhotoReference(value: String) = value.matches(Regex("fsa2-photo:[0-9a-f]{1,16}:[0-9a-f]{64}"))
        private fun decodePhoto(value: String): ByteArray {
            require(value.length <= (ContactPhotos.MAX_BYTES + 2) / 3 * 4 && value.length % 4 == 0)
            require(value.matches(Regex("[A-Za-z0-9+/]*={0,2}")))
            val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
            val padding = value.takeLastWhile { it == '=' }.length
            val bytes = ByteArray(value.length / 4 * 3 - padding)
            var out = 0
            for (i in value.indices step 4) {
                val a = alphabet.indexOf(value[i]); val b = alphabet.indexOf(value[i + 1])
                val c = if (value[i + 2] == '=') 0 else alphabet.indexOf(value[i + 2])
                val d = if (value[i + 3] == '=') 0 else alphabet.indexOf(value[i + 3])
                require(a >= 0 && b >= 0 && c >= 0 && d >= 0)
                if (value[i + 2] == '=') require(i + 4 == value.length && value[i + 3] == '=' && b and 15 == 0)
                if (value[i + 3] == '=') require(i + 4 == value.length && c and 3 == 0)
                if (out < bytes.size) bytes[out++] = ((a shl 2) or (b shr 4)).toByte()
                if (out < bytes.size) bytes[out++] = ((b shl 4) or (c shr 2)).toByte()
                if (out < bytes.size) bytes[out++] = ((c shl 6) or d).toByte()
            }
            require(bytes.isNotEmpty() && bytes.size <= ContactPhotos.MAX_BYTES)
            return bytes
        }
        private fun text(json: JSONObject, key: String): String {
            val value = json.get(key); require(value is String); return value
        }
        private fun hex(value: String): String {
            require(value.matches(Regex("[0-9a-fA-F]{1,16}")))
            val number = BigInteger(value, 16)
            require(number.signum() > 0 && number.bitLength() <= 63)
            return number.toString(16)
        }
        private fun groupHex(value: String): String {
            require(value.matches(Regex("[0-9a-fA-F]{1,16}")))
            val number = BigInteger(value, 16)
            require(number.signum() > 0 && number.bitLength() <= 64)
            return number.toString(16)
        }
        private fun decimal(value: Any): String {
            require(value is String || value is Long || value is Int)
            val text = value.toString(); require(text.matches(Regex("[0-9]{1,19}")))
            val number = BigInteger(text); require(number.signum() > 0 && number.bitLength() <= 63)
            return number.toString(16)
        }
        private fun resource(id: String) = "people/fsa_${hex(id)}"
        private fun containerOrNull(meta: JSONObject): String? {
            val modern = if (meta.has("containerType") && !meta.isNull("containerType")) meta.opt("containerType") as? String ?: return null else null
            val legacy = if (meta.has("container") && !meta.isNull("container")) meta.opt("container") as? String ?: return null else null
            if (modern != null && legacy != null && modern != legacy) return null
            return modern ?: legacy
        }
        private fun container(meta: JSONObject): String = containerOrNull(meta) ?: throw UnreadableContact("missing_container")
        private fun dedupedContactIds(meta: JSONObject): Set<String> {
            val deduped = meta.optJSONArray("otherDedupedContainers") ?: return emptySet()
            return buildSet {
                for (i in 0 until deduped.length()) {
                    val entry = deduped.optJSONObject(i) ?: continue
                    if (containerOrNull(entry) != "CONTACT") continue
                    val id = when {
                        entry.has("id") && entry.opt("id") is String -> runCatching { hex(entry.getString("id")) }.getOrNull()
                        entry.optJSONObject("id")?.opt("id") is String -> runCatching { hex(entry.getJSONObject("id").getString("id")) }.getOrNull()
                        entry.has("encodedContainerId") && entry.opt("encodedContainerId") is String -> runCatching { hex(entry.getString("encodedContainerId")) }.getOrNull()
                        entry.has("containerId") && !entry.isNull("containerId") -> runCatching { decimal(entry.get("containerId")) }.getOrNull()
                        else -> null
                    }
                    add(id ?: "*")
                }
            }
        }
        fun resourceHints(raw: JSONObject?): Set<String> = buildSet {
            val meta = raw?.optJSONObject("metadata") ?: return@buildSet
            meta.optJSONArray("contactId")?.let { ids ->
                for (i in 0 until ids.length()) runCatching { resource(decimal(ids.get(i))) }.getOrNull()?.let(::add)
            }
            meta.optJSONObject("identityInfo")?.optJSONArray("sourceIds")?.let { sources ->
                for (i in 0 until sources.length()) runCatching {
                    val source = sources.getJSONObject(i); require(containerOrNull(source) == "CONTACT"); resource(text(source, "id"))
                }.getOrNull()?.let(::add)
            }
        }
        private enum class ItemMatch { INCLUDE, INCLUDE_DEDUPED, SKIP, SKIP_UNSUPPORTED }
        private class ItemDegraded(val reason: String) : Exception()
        private fun itemMembership(value: JSONObject, id: String, all: Set<String>): Pair<ItemMatch, String?> {
            val meta = value.optJSONObject("metadata") ?: return ItemMatch.SKIP_UNSUPPORTED to "item_missing_metadata"
            val deduped = dedupedContactIds(meta)
            val kind = containerOrNull(meta)
            if (kind == null || kind.isBlank() || kind == "UNKNOWN" || kind == "UNKNOWN_CONTAINER") {
                return if (id in deduped) ItemMatch.INCLUDE_DEDUPED to "deduped_contact" else ItemMatch.SKIP_UNSUPPORTED to "item_missing_container"
            }
            if (kind != "CONTACT") {
                return when {
                    id in deduped -> ItemMatch.INCLUDE_DEDUPED to "deduped_contact"
                    "*" in deduped -> ItemMatch.SKIP_UNSUPPORTED to "deduped_contact"
                    else -> ItemMatch.SKIP to null
                }
            }
            val source = when {
                meta.has("encodedContainerId") && !meta.isNull("encodedContainerId") ->
                    runCatching { hex(text(meta, "encodedContainerId")) }.getOrNull() ?: return ItemMatch.SKIP_UNSUPPORTED to "item_foreign_container"
                meta.has("containerId") && !meta.isNull("containerId") ->
                    runCatching { decimal(meta.get("containerId")) }.getOrNull() ?: return ItemMatch.SKIP_UNSUPPORTED to "item_foreign_container"
                all.size == 1 -> id
                else -> return ItemMatch.SKIP_UNSUPPORTED to "item_missing_container_id"
            }
            if (source !in all) {
                return if (id in deduped) ItemMatch.INCLUDE_DEDUPED to "deduped_contact" else ItemMatch.SKIP_UNSUPPORTED to "item_foreign_container"
            }
            if (source == id) {
                return if (deduped.isNotEmpty()) ItemMatch.INCLUDE_DEDUPED to "deduped_contact" else ItemMatch.INCLUDE to null
            }
            return when {
                id in deduped -> ItemMatch.INCLUDE_DEDUPED to "deduped_contact"
                "*" in deduped -> ItemMatch.SKIP_UNSUPPORTED to "deduped_contact"
                else -> ItemMatch.SKIP to null
            }
        }
        private fun mappedKeys(kind: String): List<String> = when (kind) {
            "name" -> listOf("givenName", "middleName", "familyName", "honorificPrefix", "honorificSuffix", "unstructuredName", "displayName", "yomiGivenName", "yomiMiddleName", "yomiFamilyName")
            "address" -> listOf("formatted", "streetAddress", "poBox", "extendedAddress", "locality", "region", "postalCode", "country", "type")
            "organization" -> listOf("name", "title", "department", "description", "symbol", "yomiName", "stringType", "type")
            "email" -> listOf("value", "type", "displayName")
            "about" -> listOf("value", "contentType")
            "im" -> listOf("value", "type", "protocol")
            "userDefined" -> listOf("key", "value")
            "relation", "phone", "website", "sipAddress" -> listOf("value", "type")
            "nickname" -> listOf("value")
            "photo" -> listOf("url", "photoToken", "isDefault", "isMonogram")
            "birthday" -> listOf("type", "calendarDay", "value")
            "event" -> listOf("type", "calendarDay")
            else -> emptyList()
        }
        // These are derived readback annotations, not writable contact data.
        // Keep this per field: email.displayName and address.formatted are editable.
        private fun generatedKeys(kind: String): Set<String> = setOf("formattedType", "canonicalForm") + when (kind) {
            "name" -> setOf("displayNameLastFirst", "formattedName", "shortDisplayName", "displayNameSource")
            "phone" -> setOf("canonicalizedForm", "uri")
            "organization" -> setOf("formattedStringType")
            "relation" -> setOf("canonicalValue")
            "im" -> setOf("formattedProtocol")
            "birthday" -> setOf("dateMs", "dateMsAsNumber")
            "event" -> setOf("timestampMillis")
            else -> emptySet()
        }
        private fun parseEpochMillis(value: JSONObject, key: String): Long? {
            if (!value.has(key) || value.isNull(key)) return null
            return when (val raw = value.get(key)) {
                is Long -> raw
                is Int -> raw.toLong()
                is String -> raw.toLongOrNull()
                else -> null
            }
        }
        private fun parseDate(value: JSONObject, kind: String): JSONObject? {
            if (value.has("calendarDay") && !value.isNull("calendarDay")) {
                val cal = value.optJSONObject("calendarDay")
                if (cal != null && cal.length() > 0) {
                    val clean = JSONObject()
                    var valid = true
                    for (key in listOf("year", "month", "day")) if (cal.has(key) && !cal.isNull(key)) {
                        val part = cal.get(key)
                        if (part !is Int) { valid = false; break }
                        clean.put(key, part)
                    }
                    if (valid && ContactDates.format(clean) != null) return clean
                }
            }
            if (kind == "birthday") {
                for (key in listOf("dateMs", "dateMsAsNumber")) {
                    parseEpochMillis(value, key)?.let { ContactDates.fromEpochMillis(it)?.let { date -> return date } }
                }
                if (value.has("value") && !value.isNull("value")) {
                    val rawText = value.opt("value") as? String
                    if (rawText != null) ContactDates.parse(rawText)?.let { return it }
                }
            } else if (kind == "event") {
                parseEpochMillis(value, "timestampMillis")?.let { ContactDates.fromEpochMillis(it)?.let { date -> return date } }
            }
            return null
        }
        private fun field(value: JSONObject, kind: String): JSONObject {
            val output = JSONObject()
            val aliases = when (kind) {
                "name" -> mapOf("yomiGivenName" to "phoneticGivenName", "yomiMiddleName" to "phoneticMiddleName", "yomiFamilyName" to "phoneticFamilyName")
                "address" -> mapOf("formatted" to "formattedValue", "locality" to "city")
                "organization" -> mapOf("description" to "jobDescription", "yomiName" to "phoneticName")
                "relation" -> mapOf("value" to "person")
                "im" -> mapOf("value" to "username")
                else -> emptyMap()
            }
            // Only mapped values enter the normalized model, never private
            // lookup tokens, fingerprints, owner/profile data or debug info.
            val keys = mappedKeys(kind) - setOf("calendarDay", "isDefault", "isMonogram") - (if (kind == "birthday" || kind == "event") setOf("value") else emptySet())
            for (key in keys) if (value.has(key) && !value.isNull(key)) {
                val itemVal = value.get(key)
                if (itemVal !is String) throw ItemDegraded("item_malformed")
                output.put(aliases[key] ?: key, itemVal)
            }
            if (kind == "organization") {
                val type = if (value.has("stringType") && !value.isNull("stringType")) {
                    val raw = value.get("stringType")
                    if (raw !is String) throw ItemDegraded("item_malformed")
                    raw
                } else when (value.optString("type")) {
                    "WORK" -> "work"; "SCHOOL" -> "school"; else -> "other"
                }
                output.remove("stringType"); output.put("type", type)
            }
            if (kind == "birthday" || kind == "event") {
                val date = parseDate(value, kind) ?: throw ItemDegraded("date_unparseable")
                output.put("date", date)
            }
            val meta = value.optJSONObject("metadata")
            if (meta?.has("containerPrimary") == true && !meta.isNull("containerPrimary") && meta.get("containerPrimary") !is Boolean) {
                throw ItemDegraded("item_malformed")
            }
            output.put("metadata", JSONObject().put("sourcePrimary", meta?.optBoolean("containerPrimary") == true)
                .put("source", JSONObject().put("type", "CONTACT")))
            if (kind == "photo") {
                for (flag in listOf("isDefault", "isMonogram")) {
                    if (value.has(flag) && !value.isNull(flag) && value.get(flag) !is Boolean) throw ItemDegraded("photo_invalid")
                }
                val hasUrl = output.has("url") && output.optString("url").isNotBlank()
                val hasToken = output.has("photoToken") && output.optString("photoToken").isNotBlank()
                if (!hasUrl && !hasToken) throw ItemDegraded("photo_invalid")
                output.put("default", value.optBoolean("isDefault") || value.optBoolean("isMonogram"))
            }
            return output
        }
        private fun parseMicros(source: JSONObject): Long? {
            if (!source.has("lastUpdatedMicros") || source.isNull("lastUpdatedMicros")) return null
            return when (val v = source.get("lastUpdatedMicros")) {
                is Long -> v
                is Int -> v.toLong()
                is String -> v.toLongOrNull()
                else -> null
            }
        }
        internal data class NormalizedBatch(val people: List<Person>, val skipped: Int, val unreadable: Set<String>,
            val fatalError: Exception? = null)
        internal fun normalizeBatch(raw: JSONObject, diagnostics: SyncDiagnostics? = null,
            ignoredSystemGroupIds: Set<String> = emptySet(),
            ignoredSystemGroupResources: Set<String> = emptySet()): NormalizedBatch {
            val meta = raw.optJSONObject("metadata")
                ?: return NormalizedBatch(emptyList(), 1, resourceHints(raw), UnreadableContact("missing_metadata")).also { diagnostics?.recordSkip("missing_metadata") }
            val contactIdsJson = meta.optJSONArray("contactId")
                ?: return NormalizedBatch(emptyList(), 1, resourceHints(raw), UnreadableContact("missing_contact_id")).also { diagnostics?.recordSkip("missing_contact_id") }
            val ids = try {
                (0 until contactIdsJson.length()).map { decimal(contactIdsJson.get(it)) }.distinct()
            } catch (e: Exception) {
                diagnostics?.recordSkip("invalid_contact_id")
                return NormalizedBatch(emptyList(), 1, resourceHints(raw), e)
            }
            if (ids.isEmpty()) {
                diagnostics?.recordSkip("missing_contact_id")
                return NormalizedBatch(emptyList(), 1, resourceHints(raw), IllegalArgumentException("Missing contact IDs"))
            }
            val sourceValues = meta.optJSONObject("identityInfo")?.optJSONArray("sourceIds")
                ?: return NormalizedBatch(emptyList(), ids.size, ids.map(::resource).toSet(), UnreadableContact("missing_source_ids")).also {
                    repeat(ids.size) { diagnostics?.recordSkip("missing_source_ids") }
                }
            val sourcesById = mutableMapOf<String, MutableList<JSONObject>>()
            for (i in 0 until sourceValues.length()) {
                val entry = sourceValues.optJSONObject(i) ?: continue
                if (containerOrNull(entry) != "CONTACT") continue
                val sid = runCatching { hex(text(entry, "id")) }.getOrNull() ?: continue
                sourcesById.getOrPut(sid) { mutableListOf() }.add(entry)
            }
            val allIds = ids.toSet()
            val people = mutableListOf<Person>()
            val unreadable = mutableSetOf<String>()
            var skipped = 0
            var firstFatal: Exception? = null
            for (id in ids) {
                val res = resource(id)
                try {
                    val matching = sourcesById[id].orEmpty()
                    if (matching.isEmpty()) throw UnreadableContact("missing_source_id")
                    for (entry in matching) {
                        if (entry.has("deleted") && !entry.isNull("deleted") && entry.get("deleted") !is Boolean) {
                            throw UnreadableContact("invalid_deleted_flag")
                        }
                    }
                    val deletedValues = matching.map { it.optBoolean("deleted") }.distinct()
                    if (deletedValues.size > 1) throw UnreadableContact("conflicting_deleted")
                    val deleted = deletedValues.single()
                    val etag = if (deleted) "" else {
                        val validSources = matching.filter { it.has("sourceEtag") && !it.isNull("sourceEtag") && (it.opt("sourceEtag") as? String)?.isNotBlank() == true }
                        if (validSources.isEmpty()) throw UnreadableContact("missing_etag")
                        val distinctEtags = validSources.map { it.getString("sourceEtag") }.distinct()
                        if (distinctEtags.size == 1) distinctEtags.single()
                        else {
                            val withMicros = validSources.mapNotNull { s -> parseMicros(s)?.let { it to s.getString("sourceEtag") } }
                            val maxMicros = withMicros.maxOfOrNull { it.first }
                            val newest = withMicros.filter { it.first == maxMicros }.map { it.second }.distinct()
                            if (newest.size == 1) newest.single() else throw UnreadableContact("conflicting_etag")
                        }
                    }
                    val normalized = JSONObject().put("resourceName", res).put("metadata", JSONObject()
                        .put("deleted", deleted).put("sources", JSONArray().put(JSONObject().put("type", "CONTACT")
                            .put("id", id).put("etag", etag))))
                    if (!deleted) {
                        // Keep identities separate: this is the returned private Person ID,
                        // whereas resource/source IDs below are hex CONTACT identifiers.
                        val personId = raw.opt("personId") as? String
                        if (personId == null || !personId.matches(Regex("c[0-9]{1,19}"))) throw UnreadableContact("invalid_person_id")
                        normalized.put("_privatePersonId", personId).put("_privateMerged", ids.size != 1)
                        val unsupportedSet = linkedSetOf<String>()
                        val incompleteSet = linkedSetOf<String>()
                        var photoUnreadable = false
                        for ((kind, target) in fields) if (raw.has(kind) && !raw.isNull(kind)) {
                            val values = raw.optJSONArray(kind)
                            if (values == null) {
                                if (kind == "photo") photoUnreadable = true else { unsupportedSet.add(target); incompleteSet.add(target) }
                                diagnostics?.recordDegraded("field_not_array"); continue
                            }
                            val result = JSONArray()
                            for (i in 0 until values.length()) {
                                val value = values.optJSONObject(i)
                                if (value == null) {
                                    if (kind == "photo") photoUnreadable = true else { unsupportedSet.add(target); incompleteSet.add(target) }
                                    diagnostics?.recordDegraded("item_malformed"); continue
                                }
                                val (match, matchReason) = itemMembership(value, id, allIds)
                                when (match) {
                                    ItemMatch.SKIP -> continue
                                    ItemMatch.SKIP_UNSUPPORTED -> {
                                        if (kind == "photo") photoUnreadable = true else { unsupportedSet.add(target); incompleteSet.add(target) }
                                        matchReason?.let { diagnostics?.recordDegraded(it) }
                                        continue
                                    }
                                    ItemMatch.INCLUDE_DEDUPED -> {
                                        if (kind != "photo") unsupportedSet.add(target)
                                        matchReason?.let { diagnostics?.recordDegraded(it) }
                                    }
                                    ItemMatch.INCLUDE -> {}
                                }
                                if (kind == "photo") {
                                    val badFlag = listOf("isDefault", "isMonogram").any {
                                        value.has(it) && !value.isNull(it) && value.get(it) !is Boolean
                                    }
                                    if (badFlag) { photoUnreadable = true; diagnostics?.recordDegraded("photo_invalid"); continue }
                                    if (value.optBoolean("isDefault") || value.optBoolean("isMonogram")) continue
                                }
                                val mapped = try { field(value, kind) } catch (e: ItemDegraded) {
                                    if (kind == "photo") photoUnreadable = true else { unsupportedSet.add(target); incompleteSet.add(target) }
                                    diagnostics?.recordDegraded(e.reason)
                                    continue
                                } catch (e: Exception) {
                                    if (kind == "photo") photoUnreadable = true else { unsupportedSet.add(target); incompleteSet.add(target) }
                                    diagnostics?.recordDegraded(if (kind == "photo") "photo_invalid" else "item_malformed")
                                    continue
                                }
                                // Unknown writable attributes cannot be discarded by a
                                // whole-array replacement. Hold that field for review.
                                val known = mappedKeys(kind) + generatedKeys(kind) + "metadata"
                                if (kind != "photo" && value.keys().asSequence().any { it !in known }) unsupportedSet.add(target)
                                if (kind == "photo") {
                                    val revision = ContactPhotos.hash(canonical(mapped).toByteArray(Charsets.UTF_8))
                                    mapped.put("url", "fsa2-photo:$id:$revision")
                                }
                                result.put(mapped)
                            }
                            normalized.put(target, result)
                        }
                        val memberships = linkedSetOf<String>()
                        val extraMemberships = JSONArray()
                        fun captureExtra(value: JSONObject, includeProduct: Boolean, includeSystem: Boolean, includeContactGroup: Boolean) {
                            val extra = JSONObject()
                            if (includeProduct && value.has("productContactGroupId") && !value.isNull("productContactGroupId")) {
                                extra.put("productContactGroupId", value.get("productContactGroupId"))
                            }
                            if (includeSystem && value.has("systemContactGroupId") && !value.isNull("systemContactGroupId")) {
                                (value.opt("systemContactGroupId") as? String)?.let { extra.put("systemContactGroupId", it) }
                            }
                            if (includeContactGroup && value.has("contactGroupId") && !value.isNull("contactGroupId")) {
                                (value.opt("contactGroupId") as? String)?.let { extra.put("contactGroupId", it) }
                            }
                            value.optJSONObject("metadata")?.let { m ->
                                if (m.has("containerPrimary") && !m.isNull("containerPrimary") && m.get("containerPrimary") is Boolean) {
                                    extra.put("_primary", m.getBoolean("containerPrimary"))
                                }
                            }
                            if (extra.length() > 0) extraMemberships.put(extra)
                        }
                        if (raw.has("contactGroupMembership") && !raw.isNull("contactGroupMembership")) {
                            val groups = raw.optJSONArray("contactGroupMembership")
                            if (groups == null) {
                                unsupportedSet.add("memberships"); incompleteSet.add("memberships"); diagnostics?.recordDegraded("field_not_array")
                            } else for (i in 0 until groups.length()) {
                                val value = groups.optJSONObject(i)
                                if (value == null) {
                                    unsupportedSet.add("memberships"); incompleteSet.add("memberships"); diagnostics?.recordDegraded("item_malformed"); continue
                                }
                                val (match, matchReason) = itemMembership(value, id, allIds)
                                when (match) {
                                    ItemMatch.SKIP -> continue
                                    ItemMatch.SKIP_UNSUPPORTED -> {
                                        unsupportedSet.add("memberships"); incompleteSet.add("memberships")
                                        matchReason?.let { diagnostics?.recordDegraded(it) }
                                        continue
                                    }
                                    ItemMatch.INCLUDE_DEDUPED -> {
                                        unsupportedSet.add("memberships")
                                        matchReason?.let { diagnostics?.recordDegraded(it) }
                                    }
                                    ItemMatch.INCLUDE -> {}
                                }
                                // Check product/delegated memberships FIRST: GMS writes productBesties in contactGroupId
                                // alongside productContactGroupId, which is not a hex group ID.
                                if (value.has("productContactGroupId") && !value.isNull("productContactGroupId")) {
                                    if (value.has("delegatedGroupInfo") && !value.isNull("delegatedGroupInfo")) {
                                        unsupportedSet.add("memberships")
                                    }
                                    captureExtra(value, includeProduct = true, includeSystem = false, includeContactGroup = true)
                                    continue
                                }
                                if (value.has("delegatedGroupInfo") && !value.isNull("delegatedGroupInfo")) {
                                    unsupportedSet.add("memberships")
                                    continue
                                }
                                // Check systemContactGroupId BEFORE contactGroupId so an unknown system group
                                // never leaks its contactGroupId into user-label resolution.
                                val sysResource = if (value.has("systemContactGroupId") && !value.isNull("systemContactGroupId")) {
                                    val rawSys = value.opt("systemContactGroupId") as? String
                                    val mappedSys = rawSys?.let { SYSTEM_GROUP_ENUMS[it] }
                                    if (rawSys == null) {
                                        unsupportedSet.add("memberships"); incompleteSet.add("memberships")
                                        diagnostics?.recordDegraded("membership_unknown_system"); continue
                                    }
                                    if (mappedSys == null) {
                                        diagnostics?.recordDegraded("membership_unknown_system")
                                        captureExtra(value, includeProduct = false, includeSystem = true, includeContactGroup = true)
                                        if (!value.has("contactGroupId") || value.opt("contactGroupId") !is String) {
                                            unsupportedSet.add("memberships")
                                        }
                                        continue
                                    }
                                    groupResource(mappedSys)
                                } else null
                                val cgResource = if (value.has("contactGroupId") && !value.isNull("contactGroupId")) {
                                    val rawCg = value.opt("contactGroupId") as? String
                                    if (rawCg == null) {
                                        unsupportedSet.add("memberships"); incompleteSet.add("memberships")
                                        diagnostics?.recordDegraded("membership_invalid_group_id"); continue
                                    }
                                    if (rawCg in ignoredSystemGroupIds) {
                                        captureExtra(value, includeProduct = false, includeSystem = false, includeContactGroup = true)
                                        continue
                                    }
                                    val resolved = runCatching { groupResource(rawCg) }.getOrElse {
                                        unsupportedSet.add("memberships"); incompleteSet.add("memberships")
                                        diagnostics?.recordDegraded("membership_invalid_group_id"); continue
                                    }
                                    if (resolved in ignoredSystemGroupResources) {
                                        captureExtra(value, includeProduct = false, includeSystem = false, includeContactGroup = true)
                                        continue
                                    }
                                    resolved
                                } else null
                                when {
                                    cgResource != null && sysResource != null -> {
                                        if (cgResource != sysResource) {
                                            unsupportedSet.add("memberships"); incompleteSet.add("memberships")
                                            diagnostics?.recordDegraded("membership_id_mismatch")
                                        }
                                        memberships.add(cgResource)
                                    }
                                    cgResource != null -> memberships.add(cgResource)
                                    sysResource != null -> memberships.add(sysResource)
                                }
                            }
                        }
                        // The contact ID is the creation marker (see newCreationId).
                        normalized.put("clientData", JSONArray().put(JSONObject().put("key", Person.CREATE_KEY)
                            .put("value", BigInteger(id, 16).toString())))
                        val unsupported = JSONArray().apply { unsupportedSet.forEach { put(it) } }
                        normalized.put("_privateUnsupported", unsupported)
                        if (incompleteSet.isNotEmpty()) normalized.put("_privateIncomplete", JSONArray(incompleteSet.toList()))
                        if (photoUnreadable) normalized.put("_privatePhotoUnreadable", true)
                        if (extraMemberships.length() > 0) normalized.put("_privateExtraMemberships", extraMemberships)
                        normalized.put("memberships", Memberships.json(memberships))
                        normalized.put("_privateStarred", groupResource("starred") in memberships)
                    }
                    people.add(Person.parse(normalized))
                } catch (e: UnreadableContact) {
                    skipped++; unreadable.add(res); diagnostics?.recordSkip(e.reason ?: "unreadable_contact")
                    if (firstFatal == null) firstFatal = e
                } catch (e: org.json.JSONException) {
                    skipped++; unreadable.add(res); diagnostics?.recordSkip("contact_json_error")
                    if (firstFatal == null) firstFatal = e
                } catch (e: IllegalArgumentException) {
                    skipped++; unreadable.add(res); diagnostics?.recordSkip("contact_invalid_argument")
                    if (firstFatal == null) firstFatal = e
                }
            }
            return NormalizedBatch(people, skipped, unreadable, firstFatal)
        }
        fun normalize(raw: JSONObject): List<Person> {
            val batch = normalizeBatch(raw, null)
            if (batch.skipped > 0) throw batch.fatalError ?: UnreadableContact("normalize_failed")
            return batch.people
        }
    }
    private val ignoredSystemGroupIds = mutableSetOf<String>()
    private val ignoredSystemGroupResources = mutableSetOf<String>()
    override fun isIgnoredGroup(resource: String): Boolean = resource in ignoredSystemGroupResources
    private fun url(path: String, params: Map<String, String>) = ORIGIN + path + params.entries.joinToString("&", "?") {
        URLEncoder.encode(it.key, "UTF-8") + "=" + URLEncoder.encode(it.value, "UTF-8")
    }
    private fun call(method: String, path: String, params: Map<String, String>, body: JSONObject? = null): JSONObject {
        val read = method == "GET" || method == "POST" && path == "people:batchGet"
        if (!read && !canUpload()) throw UploadDisabled()
        val reply = transport.request(method, url(path, params), body?.toString())
        if (reply.status !in 200..299) {
            val status = ContactsDiagnostics.apiStatus(reply.body)
            val reason = ContactsDiagnostics.apiReason(reply.body)
            val expired = reply.status in setOf(400, 409, 410, 412) && runCatching {
                val error = JSONObject(reply.body).getJSONObject("error")
                val text = error.optString("message")
                val details = error.optJSONArray("details") ?: JSONArray()
                listOf("EXPIRED_SYNC_TOKEN", "INVALID_PAGE_TOKEN").any { marker ->
                    text.contains(marker) || (0 until details.length()).any { details.optJSONObject(it)?.optString("reason") == marker }
                }
            }.getOrDefault(false)
            val fingerprintMismatch = reply.status in setOf(400, 409, 412) && reply.body.contains("FingerprintMismatch")
            if (fingerprintMismatch) throw ApiException(412, reason = "FINGERPRINT_MISMATCH", code = "FAILED_PRECONDITION")
            // A read's INVALID_ARGUMENT can reject the fixed client context.
            // Mutation validation is an ordinary definite rejection: let the
            // engine clear its journal and preserve the edit as a conflict.
            if (!expired && (reply.status == 426 || read && reply.status == 400 && status == "INVALID_ARGUMENT")) throw PeopleClientUpdateRequired()
            throw ApiException(reply.status, expired, reply.retryAfterSeconds, reason, status)
        }
        val result = try { JSONObject(reply.body) } catch (error: Exception) { throw IOException("Invalid private contacts response") }
        if (result.has("error")) throw IOException("Invalid private contacts response")
        return result
    }
    private fun params(syncToken: String?, pageToken: String?, probe: Boolean = false) =
        context.syncParameters(if (probe) "person.metadata" else READ_MASK, if (probe) 1 else 100, syncToken, pageToken).apply {
            if (probe) put("fields", "nextPageToken,nextSyncToken")
        }
    fun checkAccess() {
        val result = call("GET", "people/sync", params(null, null, true))
        if (token(result, "nextPageToken") == null && token(result, "nextSyncToken") == null) throw IOException("Invalid private contacts access response")
    }
    private fun token(json: JSONObject, key: String): String? {
        if (!json.has(key)) return null
        val value = json.get(key); require(value is String && value.isNotBlank())
        return value
    }
    override fun list(syncToken: String?, pageToken: String?): Page {
        val json = call("GET", "people/sync", params(syncToken, pageToken))
        val values = if (json.has("people")) json.getJSONArray("people") else JSONArray()
        val people = mutableListOf<Person>(); val unreadable = mutableSetOf<String>()
        var partialFailure = false
        if (json.has("partialFailureStates") && !json.isNull("partialFailureStates")) {
            val states = json.optJSONArray("partialFailureStates")
            if (states == null) {
                partialFailure = true
                diagnostics?.recordPartialFailure("UNKNOWN")
            } else if (states.length() > 0) {
                partialFailure = true
                for (i in 0 until states.length()) {
                    diagnostics?.recordPartialFailure((states.opt(i) as? String) ?: "UNKNOWN")
                }
            }
        }
        var skipped = 0
        for (i in 0 until values.length()) {
            val rawPerson = values.optJSONObject(i)
            if (rawPerson == null) {
                skipped++; diagnostics?.recordSkip("person_not_object"); continue
            }
            val batch = normalizeBatch(rawPerson, diagnostics, ignoredSystemGroupIds, ignoredSystemGroupResources)
            people.addAll(batch.people)
            skipped += batch.skipped
            unreadable.addAll(batch.unreadable)
        }
        val nextPage = token(json, "nextPageToken")
        val nextSync = token(json, "nextSyncToken")
        // Intermediate pages may carry a sync token too; only the final page's token is a checkpoint.
        return Page(people, nextPage, if (nextPage == null) nextSync else null, skipped, unreadable, partialFailure)
    }
    override fun get(resource: String): Person? {
        val suffix = resource.removePrefix("people/fsa_")
        require(resource == resource(suffix))
        val personId = "c" + BigInteger(suffix, 16).toString()
        val result = call("POST", "people:batchGet", emptyMap(), JSONObject().put("personId", JSONArray().put(personId))
            .put("requestMask", JSONObject().put("includeField", READ_MASK).put("productContactGroup", JSONArray().put("PRODUCT_BESTIES")))
            .put("mergedPersonSourceOptions", JSONObject().put("personModelParams", JSONObject().put("personModel", "CONTACT_CENTRIC"))
                .put("includedProfileStates", JSONArray().put("CORE_ID"))).put("context", context.json()))
        try {
            val responses = result.getJSONArray("personResponse"); require(responses.length() == 1)
            val response = responses.getJSONObject(0); require(text(response, "personId") == personId)
            val status = if (response.has("status")) text(response, "status") else null
            val code = response.optJSONObject("responseStatus")?.let { if (it.has("code")) it.getInt("code") else 0 } ?: 0
            if ((status == "NOT_FOUND" && code in setOf(0, 5)) || status == null && code == 5) return null
            require((status == null || status == "SUCCESS") && code == 0)
            val batch = normalizeBatch(response.getJSONObject("person"), null, ignoredSystemGroupIds, ignoredSystemGroupResources)
            if (resource in batch.unreadable) throw UnreadableContact("get_unreadable")
            return batch.people.singleOrNull { it.resource == resource } ?: throw UnreadableContact("get_missing_resource")
        } catch (error: org.json.JSONException) { throw UnreadableContact("get_json_error") }
        catch (error: IllegalArgumentException) { throw UnreadableContact("get_invalid_argument") }
    }
    private fun contactId(resource: String): String = resource.removePrefix("people/fsa_").also { require(resource == resource(it)) }
    private fun mutationParams() = context.parameters().apply {
        put("deletionContext.mutationContext.source", "ANDROID_FSA2")
        put("deletionContext.mutationContext.androidDeviceInfo.id", deviceInfo)
    }
    private val random = java.security.SecureRandom()
    private fun postGetRequest() = JSONObject().put("context", context.json())
        .put("requestMask", JSONObject().put("includeField", READ_MASK).put("productContactGroup", JSONArray().put("PRODUCT_BESTIES")))
        .put("mergedPersonSourceOptions", JSONObject().put("personModelParams", JSONObject().put("personModel", "CONTACT_CENTRIC"))
            .put("includedProfileStates", JSONArray().put("CORE_ID")))
    private fun postGetParams() = context.parameters().mapKeys { "getPeopleRequest." + it.key }.toMutableMap().apply {
        put("getPeopleRequest.requestMask.includeField", READ_MASK)
        put("getPeopleRequest.requestMask.productContactGroup", "PRODUCT_BESTIES")
        put("getPeopleRequest.mergedPersonSourceOptions.personModelParams.personModel", "CONTACT_CENTRIC")
        put("getPeopleRequest.mergedPersonSourceOptions.includedProfileStates", "CORE_ID")
    }
    private val privateFields = fields.entries.associate { it.value to it.key } + ("memberships" to "contactGroupMembership") + ("clientData" to "clientData")
    private fun mask(fields: Set<String>) = fields.sorted().joinToString(",") {
        "person." + when (val key = privateFields.getValue(it)) {
            "contactGroupMembership" -> "contact_group_membership"; "sipAddress" -> "sip_address"
            "userDefined" -> "user_defined"; "clientData" -> "client_data"; else -> key
        }
    }
    override fun prepareUpdate(person: Person, changed: Set<String>, payload: JSONObject): JSONObject {
        if (person.json.optBoolean("_privateMerged")) throw UnsupportedContactEdit()
        val unsupported = person.json.optJSONArray("_privateUnsupported") ?: JSONArray()
        if ((0 until unsupported.length()).any { unsupported.getString(it) in changed }) throw UnsupportedContactEdit()
        return PeopleApi.retainUnmapped(person, changed, payload)
    }
    private fun writable(body: JSONObject, selected: Set<String>, id: String? = null, extraMemberships: JSONArray? = null): JSONObject {
        require((PeopleApi.EDITABLE_FIELDS + "clientData").containsAll(selected))
        val output = JSONObject()
        for (target in selected) {
            val kind = privateFields.getValue(target)
            val values = body.optJSONArray(target) ?: JSONArray(); val next = JSONArray()
            for (i in 0 until values.length()) {
                val value = values.getJSONObject(i)
                val mapped = JSONObject()
                if (target == "memberships") {
                    val resource = value.getJSONObject("contactGroupMembership").getString("contactGroupResourceName")
                    mapped.put("contactGroupId", groupId(resource))
                } else {
                    val aliases = when (kind) {
                        "name" -> mapOf("phoneticGivenName" to "yomiGivenName", "phoneticMiddleName" to "yomiMiddleName", "phoneticFamilyName" to "yomiFamilyName")
                        "address" -> mapOf("formattedValue" to "formatted", "city" to "locality")
                        "organization" -> mapOf("jobDescription" to "description", "phoneticName" to "yomiName", "type" to "stringType")
                        "relation" -> mapOf("person" to "value"); "im" -> mapOf("username" to "value")
                        else -> emptyMap()
                    }
                    for (key in value.keys().asSequence().toList()) {
                        if (key == "metadata" || key in generatedKeys(kind) || kind == "name" && key == "displayName") continue
                        if (key == "date") {
                            val date = value.getJSONObject(key)
                            mapped.put("calendarDay", JSONObject(date.toString()))
                            ContactDates.toEpochMillis(date)?.let { millis ->
                                if (kind == "birthday") mapped.put("dateMs", millis.toString())
                                else if (kind == "event") mapped.put("timestampMillis", millis.toString())
                            }
                        } else mapped.put(aliases[key] ?: key, value.get(key))
                    }
                }
                mapped.put("metadata", JSONObject().put("containerType", "CONTACT").apply {
                    id?.let { put("encodedContainerId", it) }
                    value.optJSONObject("metadata")?.let { if (it.has("sourcePrimary")) put("containerPrimary", it.getBoolean("sourcePrimary")) }
                })
                next.put(mapped)
            }
            if (target == "memberships" && extraMemberships != null) {
                for (i in 0 until extraMemberships.length()) {
                    val extra = extraMemberships.getJSONObject(i)
                    val mapped = JSONObject()
                    if (extra.has("productContactGroupId")) mapped.put("productContactGroupId", extra.get("productContactGroupId"))
                    if (extra.has("contactGroupId")) mapped.put("contactGroupId", extra.getString("contactGroupId"))
                    if (extra.has("systemContactGroupId")) mapped.put("systemContactGroupId", extra.getString("systemContactGroupId"))
                    mapped.put("metadata", JSONObject().put("containerType", "CONTACT").apply {
                        id?.let { put("encodedContainerId", it) }
                        if (extra.has("_primary")) put("containerPrimary", extra.getBoolean("_primary"))
                    })
                    next.put(mapped)
                }
            }
            output.put(kind, next)
        }
        return output
    }
    private fun personReceipt(json: JSONObject, expected: String? = null): Person {
        try {
            val response = json.getJSONObject("personResponse")
            require(response.has("status") || response.has("responseStatus"))
            val code = response.optJSONObject("responseStatus")?.optInt("code") ?: 0
            if (code == 9) throw ApiException(412, reason = "FINGERPRINT_MISMATCH", code = "FAILED_PRECONDITION")
            if (code != 0 || response.has("status") && text(response, "status") != "SUCCESS") {
                // A malformed/partial receipt stays journaled. Only an explicit
                // embedded rejection can clear an operation with no remote effect.
                if (code in setOf(3, 5, 6, 7, 16)) throw ApiException(when (code) { 5 -> 404; 7 -> 403; 16 -> 401; else -> 400 })
                throw UnreadableContact()
            }
            val batch = normalizeBatch(response.getJSONObject("person"), null, ignoredSystemGroupIds, ignoredSystemGroupResources)
            if (batch.skipped > 0) throw batch.fatalError ?: UnreadableContact("receipt_unreadable")
            val people = batch.people
            val person = if (expected == null) people.single() else people.single { it.resource == expected }
            if (person.deleted) throw UnreadableContact()
            return person
        } catch (error: org.json.JSONException) { throw UnreadableContact() }
        catch (error: IllegalArgumentException) { throw UnreadableContact() }
        catch (error: NoSuchElementException) { throw UnreadableContact() }
    }
    // Like Google's sync, the client chooses the new contact's ID (same bit pattern) and journals
    // it before sending. Google rejects client markers on contacts, but an insert that reuses the
    // ID returns the existing contact, and every read reports the ID as the creation marker.
    override fun newCreationId(): String =
        java.lang.Long.toUnsignedString((random.nextLong() and CLIENT_ID_MASK) or CLIENT_ID_BIT)
    override fun create(body: JSONObject): Person {
        if (!canUpload()) throw UploadDisabled()
        val creationId = Person("", body).creationId()
        require(creationId != null && isClientContactId(creationId)) { "Missing client contact ID" }
        val selected = body.keys().asSequence().filter {
            it != "clientData" && (it != "memberships" || body.getJSONArray(it).length() != 0)
        }.toSet()
        val request = JSONObject().put("contactToInsert", JSONArray().put(JSONObject()
                .put("contactId", creationId).put("contactPerson", writable(body, selected))))
            .put("fieldMask", mask(selected)).put("getPeopleRequest", postGetRequest()).put("context", context.json())
        val reply = call("POST", "people/bulkInsertContacts", emptyMap(), request)
        val inserted = try { reply.getJSONArray("insertedPerson").also { require(it.length() == 1) }.getJSONObject(0) }
            catch (error: org.json.JSONException) { throw UnreadableContact() }
            catch (error: IllegalArgumentException) { throw UnreadableContact() }
        val response = inserted.optJSONObject("personResponse") ?: throw UnreadableContact()
        return personReceipt(JSONObject().put("personResponse", response), resource(BigInteger(creationId).toString(16)))
    }
    override fun update(person: Person, fields: Set<String>, body: JSONObject): Person {
        if (!canUpload()) throw UploadDisabled()
        require(fields.isNotEmpty() && PeopleApi.EDITABLE_FIELDS.containsAll(fields))
        prepareUpdate(person, fields, body)
        val id = contactId(person.resource)
        val personId = person.json.getString("_privatePersonId"); require(personId.matches(Regex("c[0-9]{1,19}")))
        val request = writable(body, fields, id, person.json.optJSONArray("_privateExtraMemberships")).put("personId", personId).put("metadata", JSONObject()
            .put("model", "CONTACT_CENTRIC").put("contactId", JSONArray().put(BigInteger(id, 16).toString()))
            .put("identityInfo", JSONObject().put("sourceIds", JSONArray().put(JSONObject()
                .put("containerType", "CONTACT").put("id", id).put("sourceEtag", person.etag)))))
        return personReceipt(call("PUT", "people/$personId", postGetParams().apply {
            put("container", "CONTACT"); put("fieldMask", mask(fields))
        }, request), person.resource)
    }
    override fun delete(resource: String) {
        val id = contactId(resource)
        call("DELETE", "people", mutationParams().apply { put("contactId", id) })
        // DeletePeople has no per-item receipt. Only a checked NOT_FOUND read
        // acknowledges deletion; endpoint HTTP 200 alone cannot remove a row.
        if (get(resource) != null) throw UnreadableContact()
    }
    override fun writePhoto(resource: String, bytes: ByteArray?): Person {
        if (!canUpload()) throw UploadDisabled()
        val id = contactId(resource)
        if (bytes == null) call("DELETE", "people/photos/delete", context.parameters().apply { put("contactId", id) })
        else {
            require(bytes.isNotEmpty() && bytes.size <= ContactPhotos.MAX_BYTES)
            val png = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
            val format = when {
                bytes.size >= 8 && bytes.take(8).toByteArray().contentEquals(png) -> "PNG"
                bytes.size >= 3 && bytes[0] == (-1).toByte() && bytes[1] == (-40).toByte() && bytes[2] == (-1).toByte() -> "JPEG"
                else -> throw UnreadableContact()
            }
            val response = call("PUT", "people/photos", emptyMap(), JSONObject().put("type", "CONTACT_PHOTO")
                .put("containerId", id).put("format", format).put("photoBytes", ContactPhotos.base64(bytes)).put("context", context.json()))
            if (response.has("personResponse")) return personReceipt(response, resource)
            if (!response.has("photoUrl") || !response.has("photoToken")) throw UnreadableContact()
        }
        return get(resource) ?: throw UnreadableContact()
    }
    override fun readPhoto(url: String): ByteArray {
        if (!isPhotoReference(url)) throw UnreadableContact()
        val id = hex(url.split(':')[1])
        val result = try { call("GET", "people/photosEncoded", context.parameters().apply {
            put("type", "CONTACT_PHOTO"); put("containerId", id); put("useBytes", "true")
        }) } catch (error: ApiException) { if (error.status == 404) throw UnreadableContact() else throw error }
        try {
            require(text(result, "format") in setOf("PNG", "JPEG"))
            return decodePhoto(text(result, "photoBytes"))
        } catch (error: org.json.JSONException) { throw UnreadableContact() }
        catch (error: IllegalArgumentException) { throw UnreadableContact() }
    }
    private fun parseGroup(raw: JSONObject, allowDeleted: Boolean): ContactGroup? {
        val group = raw.optJSONObject("result")
        val id = group?.optJSONObject("id")?.takeIf { it.has("id") && !it.isNull("id") }?.let { text(it, "id") }
            ?: raw.optJSONObject("id")?.takeIf { it.has("id") && !it.isNull("id") }?.let { text(it, "id") }
            ?: if (raw.has("groupId") && !raw.isNull("groupId")) text(raw, "groupId") else throw UnreadableContact("group_missing_id")
        val status = if (raw.has("statusCode") && !raw.isNull("statusCode")) text(raw, "statusCode") else "OK"
        val error = if (raw.has("error") && !raw.isNull("error")) text(raw, "error") else ""
        if (status == "NOT_FOUND" && group == null && allowDeleted) {
            val resource = runCatching { groupResource(id) }.getOrNull() ?: return null
            return ContactGroup.parse(JSONObject().put("resourceName", resource)
                .put("metadata", JSONObject().put("deleted", true)))
        }
        if (status != "OK" || error.isNotBlank() || group == null) throw UnreadableContact("group_error_status")
        val type = group.optJSONObject("groupType")?.let { text(it, "type") }
            ?: throw UnreadableContact("group_missing_type")
        require(type in setOf("CONTACT_GROUP", "SYSTEM_CONTACT_GROUP"))
        // Unknown system group IDs are skipped silently, matching GMS fzxl.c.
        if (type == "SYSTEM_CONTACT_GROUP" && id !in SYSTEM_GROUPS) {
            diagnostics?.recordDegraded("group_unknown_system")
            ignoredSystemGroupIds.add(id)
            runCatching { groupResource(id) }.getOrNull()?.let(ignoredSystemGroupResources::add)
            return null
        }
        require(type != "CONTACT_GROUP" || id !in SYSTEM_GROUPS)
        val resource = groupResource(id)
        raw.optJSONObject("id")?.takeIf { it.has("id") && !it.isNull("id") }?.let { require(groupResource(text(it, "id")) == resource) }
        // Incremental lists report a deleted group as a nameless entry with attribute DELETED (seen live).
        val attributes = group.optJSONArray("attribute")
        if (attributes != null && (0 until attributes.length()).any { attributes.optJSONObject(it)?.optString("attribute") == "DELETED" }) {
            if (!allowDeleted) throw UnreadableContact("group_unexpected_deleted")
            return ContactGroup.parse(JSONObject().put("resourceName", resource).put("metadata", JSONObject().put("deleted", true)))
        }
        val name = group.optJSONObject("name")
        val rawValue = name?.takeIf { it.has("value") && !it.isNull("value") }?.let { text(it, "value") }?.takeIf { it.isNotBlank() }
        val rawFormatted = name?.takeIf { it.has("formattedValue") && !it.isNull("formattedValue") }?.let { text(it, "formattedValue") }?.takeIf { it.isNotBlank() }
        val value = rawValue ?: rawFormatted ?: (if (type == "SYSTEM_CONTACT_GROUP") SYSTEM_GROUP_TITLES[id] else null)
            ?: throw UnreadableContact("group_missing_name")
        val formatted = rawFormatted ?: value
        val normalized = JSONObject().put("resourceName", resource).put("name", value)
            .put("formattedName", formatted)
            .put("groupType", if (type == "SYSTEM_CONTACT_GROUP") "SYSTEM_CONTACT_GROUP" else "USER_CONTACT_GROUP")
        if (id in SYSTEM_GROUPS) normalized.put("_privateSystemId", id)
        group.optJSONArray("clientData")?.let { values ->
            val markers = JSONArray()
            for (i in 0 until values.length()) {
                val item = values.getJSONObject(i)
                if (item.optString("key") == ContactGroup.CREATE_KEY) markers.put(JSONObject()
                    .put("key", ContactGroup.CREATE_KEY).put("value", text(item, "value")))
            }
            normalized.put("clientData", markers)
        }
        val etag = if (raw.has("fingerprint") && !raw.isNull("fingerprint")) text(raw, "fingerprint").also { require(it.isNotBlank()) }
            else "read-only:" + ContactPhotos.hash(canonical(normalized).toByteArray(Charsets.UTF_8))
        return ContactGroup.parse(normalized.put("etag", etag))
    }
    override fun listGroups(syncToken: String?, pageToken: String?): GroupPage {
        val result = call("GET", "people/contactGroups/list", context.parameters().apply {
            put("pageSize", "100"); syncToken?.let { put("syncToken", it); put("options", "INCLUDE_DELETED") }
            pageToken?.let { put("pageToken", it) }
        })
        val values = if (result.has("groups")) result.getJSONArray("groups") else JSONArray()
        val groups = mutableListOf<ContactGroup>(); val unreadable = mutableSetOf<String>(); var skipped = 0
        for (i in 0 until values.length()) try { parseGroup(values.getJSONObject(i), syncToken != null)?.let(groups::add) }
        catch (error: UnreadableContact) { skipped++; diagnostics?.recordSkip(error.reason ?: "group_unreadable"); groupHint(values.optJSONObject(i))?.let(unreadable::add) }
        catch (error: org.json.JSONException) { skipped++; diagnostics?.recordSkip("group_json_error"); groupHint(values.optJSONObject(i))?.let(unreadable::add) }
        catch (error: IllegalArgumentException) { skipped++; diagnostics?.recordSkip("group_invalid_argument"); groupHint(values.optJSONObject(i))?.let(unreadable::add) }
        val nextPage = token(result, "nextPageToken")
        val nextSync = token(result, "nextSyncToken")
        return GroupPage(groups, nextPage, if (nextPage == null) nextSync else null, skipped, unreadable)
    }
    private fun groupHint(raw: JSONObject?): String? = runCatching {
        val id = raw!!.optJSONObject("result")?.optJSONObject("id") ?: raw.optJSONObject("id")
        groupResource(id?.let { text(it, "id") } ?: text(raw, "groupId"))
    }.getOrNull()
    // Google rejects direct group reads for this client (403). A complete fresh list is the
    // authoritative view: a group that is missing or marked deleted there no longer exists.
    override fun getGroup(resource: String): ContactGroup? {
        groupId(resource)
        val seen = mutableSetOf<String>()
        var pageToken: String? = null
        var skipped = false
        do {
            val page = listGroups(null, pageToken)
            if (resource in page.unreadable) throw UnreadableContact()
            skipped = skipped || page.skipped > 0
            page.groups.firstOrNull { it.resource == resource }?.let { return it.takeUnless { group -> group.deleted } }
            pageToken = page.nextPage
            check(pageToken == null || seen.add(pageToken) && seen.size <= 1_000) { "Invalid group pagination" }
        } while (pageToken != null)
        // An unreadable entry could be this group: absence is only proven by a fully readable list.
        if (skipped) throw UnreadableContact("group_list_incomplete")
        // Optional system groups absent from Google's group list (e.g. ALL/BLOCKED/CHAT_BUDDIES) are ignored cleanly
        // so contacts carrying those memberships never stall sync or refetch the full group list on every contact.
        if (resource in OPTIONAL_SYSTEM_GROUP_RESOURCES) {
            ignoredSystemGroupResources.add(resource)
        }
        return null
    }
    private fun groupReceipt(json: JSONObject, expected: String? = null, deleted: Boolean = false): ContactGroup? {
        try {
            val values = json.getJSONArray("groups"); require(values.length() == 1)
            val raw = values.getJSONObject(0)
            val status = raw.optString("statusCode", "OK")
            if (status == "ABORTED" || raw.optString("error").contains("FingerprintMismatch")) throw ApiException(412)
            if (status in setOf("INVALID_ARGUMENT", "ALREADY_EXISTS")) throw ApiException(400)
            if (deleted) {
                require(status in setOf("OK", "NOT_FOUND"))
                require(groupHint(raw) == expected)
                return null
            }
            return (parseGroup(raw, false) ?: throw UnreadableContact("group_unknown_system")).also { require(expected == null || it.resource == expected) }
        } catch (error: org.json.JSONException) { throw UnreadableContact() }
        catch (error: IllegalArgumentException) { throw UnreadableContact() }
    }
    override fun createGroup(name: String, creationId: String): ContactGroup {
        require(name.isNotBlank() && creationId.isNotBlank())
        val group = JSONObject().put("name", JSONObject().put("value", name)).put("groupType", JSONObject().put("type", "CONTACT_GROUP"))
            .put("clientData", JSONArray().put(JSONObject().put("key", ContactGroup.CREATE_KEY).put("value", creationId)))
        return groupReceipt(call("POST", "people/contactGroups", emptyMap(), JSONObject()
            .put("groups", JSONArray().put(JSONObject().put("group", group))).put("context", context.json())))!!
    }
    override fun updateGroup(group: ContactGroup, name: String): ContactGroup {
        val id = groupId(group.resource); require(!group.system && id !in SYSTEM_GROUPS && name.isNotBlank())
        val identity = JSONObject().put("id", id)
        val entry = JSONObject().put("id", identity).put("fingerprint", group.etag).put("group", JSONObject()
            .put("id", identity).put("name", JSONObject().put("value", name)).put("groupType", JSONObject().put("type", "CONTACT_GROUP")))
        return groupReceipt(call("PUT", "people/contactGroups", emptyMap(), JSONObject().put("groups", JSONArray().put(entry))
            .put("updateMask", "name").put("fingerprintMismatchAction", "FAIL_REQUEST").put("context", context.json())), group.resource)!!
    }
    override fun deleteGroup(resource: String) {
        val id = groupId(resource); require(id !in SYSTEM_GROUPS)
        groupReceipt(call("DELETE", "people/contactGroups", mutationParams().apply {
            put("groupId", id); put("deleteContacts", "false")
        }), resource, true)
        if (getGroup(resource) != null) throw UnreadableContact()
    }
}
