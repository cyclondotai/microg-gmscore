/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.people.sync

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.URI
import java.net.URLDecoder

class PrivatePeopleApiTest {
    private val context = PrivatePeopleContext("25.24.32")
    private fun fixture(name: String) = javaClass.getResource("/private-people/$name.json")!!.readText()
    private fun person() = JSONObject(fixture("full")).getJSONArray("people").getJSONObject(0)
    private fun query(url: String) = URI(url).rawQuery.orEmpty().split('&').filter { it.isNotBlank() }.associate { value ->
        value.split('=', limit = 2).let { URLDecoder.decode(it[0], "UTF-8") to URLDecoder.decode(it[1], "UTF-8") }
    }
    private class Store : ContactStore {
        var saved: String? = null; var row: LocalContact? = null; var writes = 0; var removed = 0
        override fun checkpoint() = saved
        override fun checkpoint(token: String) { saved = token }
        override fun contacts() = listOfNotNull(row)
        override fun project(person: Person) = PeopleApi.EDITABLE_FIELDS.filter { person.json.has(it) }
            .associateWith { canonical(person.json.get(it)) }
        override fun apply(person: Person, existing: LocalContact?, readOnly: Boolean) {
            assertTrue(readOnly); assertTrue(existing == null || row!!.version == existing.version)
            writes++; row = LocalContact(1, (existing?.version ?: 0) + 1, person.resource, person.etag, project(person), project(person), false, false)
        }
        override fun remove(existing: LocalContact) { assertEquals(existing.version, row!!.version); row = null; removed++ }
        override fun begin(existing: LocalContact, pending: JSONObject): LocalContact = error("Read path must not upload")
        override fun rejected(existing: LocalContact) = error("Read path must not upload")
        override fun acknowledge(existing: LocalContact, remote: Person?) = error("Read path must not upload")
    }
    @Test fun fullAndPagedRequestsAndDirectReadsAllCarryTheSameAdvertisedContext() {
        assertEquals("25.24.32", PrivatePeopleContext.fromGmsVersionCode(252432048).version)
        assertEquals("26.41.31", PrivatePeopleContext.fromGmsVersionCode(264131035).version)
        assertNotEquals(context.binding, PrivatePeopleContext("26.41.31").binding)
        val requests = mutableListOf<Pair<String, Map<String, String>>>()
        val api = PrivatePeopleApi(HttpTransport { method, url, body ->
            assertTrue(url.startsWith(PrivatePeopleApi.ORIGIN)); requests.add(method to query(url))
            if (method == "POST") {
                val input = JSONObject(body!!)
                assertEquals(canonical(context.json()), canonical(input.getJSONObject("context")))
                assertEquals("c23", input.getJSONArray("personId").getString(0))
                assertEquals(PrivatePeopleApi.READ_MASK, input.getJSONObject("requestMask").getString("includeField"))
                HttpReply(200, fixture("get"))
            } else {
                assertTrue(context.parameters().all { (k, v) -> query(url)[k] == v })
                HttpReply(200, fixture("full"))
            }
        }, context)
        api.list(null, null); api.list("synthetic-cursor", "synthetic-page"); api.get("people/fsa_17")
        assertEquals("FULL_SYNC_OK", requests[0].second["syncParameters.fullSyncOption"])
        assertFalse(requests[0].second.containsKey("syncParameters.syncToken"))
        assertEquals("FULL_SYNC_UNDESIRABLE", requests[1].second["syncParameters.fullSyncOption"])
        assertEquals("synthetic-cursor", requests[1].second["syncParameters.syncToken"])
        assertEquals("synthetic-page", requests[1].second["pageToken"])
        assertEquals("PRODUCT_BESTIES", requests[0].second["requestMask.productContactGroup"])
        assertEquals("CORE_ID", requests[0].second["mergedPersonSourceOptions.includedProfileStates"])
        assertFalse(requests[0].second.containsKey("extensionSet.extensionNames"))
    }
    @Test fun recordedShapeMapsContactFieldsExtendedFieldsPhotosAndStarredWithoutPrivateTokens() {
        val result = PrivatePeopleApi.normalize(person()).single()
        assertEquals("people/fsa_17", result.resource); assertEquals("synthetic-etag", result.etag)
        assertEquals("phonetic", result.json.getJSONArray("names").getJSONObject(0).getString("phoneticGivenName"))
        assertEquals("Example", result.json.getJSONArray("addresses").getJSONObject(0).getString("city"))
        assertEquals("Description", result.json.getJSONArray("organizations").getJSONObject(0).getString("jobDescription"))
        assertEquals("work", result.json.getJSONArray("organizations").getJSONObject(0).getString("type"))
        assertEquals("Synthetic Relation", result.json.getJSONArray("relations").getJSONObject(0).getString("person"))
        assertEquals("synthetic-chat", result.json.getJSONArray("imClients").getJSONObject(0).getString("username"))
        for (field in listOf("phoneNumbers", "emailAddresses", "biographies", "birthdays", "events", "nicknames", "urls", "sipAddresses", "userDefined"))
            assertEquals(1, result.json.getJSONArray(field).length())
        assertTrue(result.json.getBoolean("_privateStarred"))
        assertTrue(ContactPhotos.reference(result)!!.startsWith("fsa2-photo:17:"))
        assertFalse(result.json.toString().contains("must-not-be-copied"))
        assertTrue(result.json.getJSONArray("phoneNumbers").getJSONObject(0).getJSONObject("metadata").getBoolean("sourcePrimary"))
    }
    @Test fun mergedPeopleAreSplitByContactSourceAndProfileFieldsAreNotImported() {
        val raw = person()
        raw.getJSONObject("metadata").getJSONArray("contactId").put("35")
        raw.getJSONObject("metadata").getJSONObject("identityInfo").getJSONArray("sourceIds").put(JSONObject()
            .put("containerType", "CONTACT").put("id", "23").put("sourceEtag", "other-etag"))
        raw.getJSONArray("name").put(JSONObject().put("givenName", "Other").put("metadata", JSONObject().put("containerType", "CONTACT").put("encodedContainerId", "23")))
            .put(JSONObject().put("givenName", "Profile").put("metadata", JSONObject().put("containerType", "PROFILE")))
        val people = PrivatePeopleApi.normalize(raw)
        assertEquals(listOf("people/fsa_17", "people/fsa_23"), people.map { it.resource })
        assertEquals("Other", people[1].json.getJSONArray("names").getJSONObject(0).getString("givenName"))
        assertEquals(0, people[1].json.getJSONArray("emailAddresses").length())
        assertFalse(people.toString().contains("Profile"))
    }
    @Test fun contactLevelMalformedMetadataQuarantinesTheContact() {
        val cases = listOf<Pair<(JSONObject) -> Any?, String>>(
            Pair({ it.getJSONObject("metadata").getJSONObject("identityInfo").getJSONArray("sourceIds").getJSONObject(0).remove("sourceEtag") }, "missing_etag"),
            Pair({ it.getJSONObject("metadata").remove("contactId") }, "missing_contact_id"),
            Pair({ it.put("personId", "bad-id") }, "invalid_person_id"),
            Pair({
                it.getJSONObject("metadata").getJSONObject("identityInfo").getJSONArray("sourceIds")
                    .put(JSONObject().put("containerType", "CONTACT").put("id", "17").put("sourceEtag", "conflicting-etag"))
            }, "conflicting_etag")
        )
        for ((mutate, expectedReason) in cases) {
            val raw = person(); mutate(raw)
            val diagnostics = SyncDiagnostics()
            val api = PrivatePeopleApi(HttpTransport { _, _, _ -> HttpReply(200, JSONObject().put("people", JSONArray().put(raw)).put("nextSyncToken", "next").toString()) }, context, diagnostics = diagnostics)
            val page = api.list(null, null)
            assertTrue(expectedReason, page.people.isEmpty()); assertEquals(expectedReason, 1, page.skipped)
            assertTrue(expectedReason, "people/fsa_17" in page.unreadableResources)
            assertEquals(expectedReason, 1, diagnostics.skipCounts()[expectedReason])
        }
    }
    @Test fun itemLevelMalformedValuesDegradeOnlyThatFieldAndHoldEdits() {
        val cases = listOf<Triple<(JSONObject) -> Any?, String, String>>(
            Triple({ it.getJSONArray("name").getJSONObject(0).put("givenName", 12) }, "names", "item_malformed"),
            Triple({ it.getJSONArray("name").getJSONObject(0).getJSONObject("metadata").put("encodedContainerId", "42") }, "names", "item_foreign_container"),
            Triple({ it.getJSONArray("name").getJSONObject(0).remove("metadata") }, "names", "item_missing_metadata"),
            Triple({ it.getJSONArray("birthday").getJSONObject(0).getJSONObject("calendarDay").put("day", 42) }, "birthdays", "date_unparseable"),
            Triple({ it.getJSONArray("name").getJSONObject(0).getJSONObject("metadata").put("otherDedupedContainers", JSONArray().put(JSONObject().put("containerType", "CONTACT").put("id", "23"))) }, "names", "deduped_contact")
        )
        for ((mutate, expectedField, expectedReason) in cases) {
            val raw = person(); mutate(raw)
            val diagnostics = SyncDiagnostics()
            val api = PrivatePeopleApi(HttpTransport { _, _, _ -> HttpReply(200, JSONObject().put("people", JSONArray().put(raw)).put("nextSyncToken", "next").toString()) }, context, diagnostics = diagnostics)
            val page = api.list(null, null)
            assertEquals(expectedReason, 0, page.skipped); assertEquals(expectedReason, 1, page.people.size)
            val contact = page.people.single()
            assertEquals(expectedReason, "people/fsa_17", contact.resource)
            assertEquals(expectedReason, 1, diagnostics.degradedCounts()[expectedReason])
            // Edits to the degraded field must be held so whole-array writes never drop server data.
            assertThrows(expectedReason, UnsupportedContactEdit::class.java) {
                api.prepareUpdate(contact, setOf(expectedField), JSONObject().put(expectedField, JSONArray()))
            }
        }
    }
    @Test fun partialSnapshotKeepsStoredCopyCheckpointAndAllDeletionCandidates() {
        val store = Store(); store.apply(PrivatePeopleApi.normalize(person()).single(), null, true); store.saved = "old"
        val bad = person(); bad.getJSONObject("metadata").getJSONObject("identityInfo").getJSONArray("sourceIds").getJSONObject(0).remove("sourceEtag")
        val reply = JSONObject(fixture("deleted")).put("people", JSONArray()
            .put(JSONObject(fixture("deleted")).getJSONArray("people").get(0)).put(bad))
        val api = PrivatePeopleApi(HttpTransport { _, _, _ -> HttpReply(200, reply.toString()) }, context)
        val report = ContactsSync(api, store) { SyncMode.DOWNLOAD }.sync()
        assertEquals(1, report.skipped); assertNotNull(store.row); assertEquals("old", store.saved); assertEquals(0, store.removed)
    }
    @Test fun sourceTombstoneWithoutFieldsDeletesOnlyAfterACompleteRead() {
        val store = Store(); store.apply(PrivatePeopleApi.normalize(person()).single(), null, true); store.saved = "old"
        val api = PrivatePeopleApi(HttpTransport { _, _, _ -> HttpReply(200, fixture("deleted")) }, context)
        ContactsSync(api, store) { SyncMode.DOWNLOAD }.sync()
        assertNull(store.row); assertEquals(1, store.removed); assertEquals("synthetic-sync-2", store.saved)
    }
    @Test fun expiredPrivateTokenRestartsFromFullSyncWithoutReusingIt() {
        val store = Store().apply { saved = "expired" }; var calls = 0
        val api = PrivatePeopleApi(HttpTransport { _, url, _ ->
            calls++
            if (calls == 1) {
                assertEquals("expired", query(url)["syncParameters.syncToken"])
                HttpReply(400, """{"error":{"status":"FAILED_PRECONDITION","details":[{"reason":"EXPIRED_SYNC_TOKEN"}]}}""")
            } else { assertFalse(query(url).containsKey("syncParameters.syncToken")); assertEquals("FULL_SYNC_OK", query(url)["syncParameters.fullSyncOption"]); HttpReply(200, fixture("full")) }
        }, context)
        ContactsSync(api, store) { SyncMode.DOWNLOAD }.sync()
        assertEquals(2, calls); assertNotNull(store.row); assertEquals("synthetic-sync-1", store.saved)
    }
    @Test fun directNotFoundIsRequiredBeforeDeletingAnAbsentContact() {
        val store = Store(); store.apply(PrivatePeopleApi.normalize(person()).single(), null, true)
        var gets = 0
        val api = PrivatePeopleApi(HttpTransport { method, _, _ ->
            if (method == "GET") HttpReply(200, """{"nextSyncToken":"new"}""")
            else { gets++; HttpReply(200, """{"personResponse":[{"personId":"c23","status":"NOT_FOUND","responseStatus":{"code":5}}]}""") }
        }, context)
        ContactsSync(api, store) { SyncMode.DOWNLOAD }.sync()
        assertEquals(1, gets); assertNull(store.row); assertEquals("new", store.saved)
    }
    @Test fun embeddedErrorsAndEndpoint404CannotMasqueradeAsDeletedContacts() {
        for (reply in listOf(HttpReply(404, "{}"), HttpReply(200, "{}"), HttpReply(200,
            """{"personResponse":[{"personId":"c23","status":"SUCCESS","responseStatus":{"code":5}}]}"""))) {
            val api = PrivatePeopleApi(HttpTransport { _, _, _ -> reply }, context)
            assertThrows(IOException::class.java) { api.get("people/fsa_17") }
        }
    }
    @Test fun contextRejectionsHaveAnExplicitNonSecretUpdateStatus() {
        var calls = 0
        val api = PrivatePeopleApi(HttpTransport { _, _, _ -> calls++; HttpReply(400, """{"error":{"status":"INVALID_ARGUMENT","message":"secret client context"}}""") }, context)
        val error = assertThrows(PeopleClientUpdateRequired::class.java) { api.list(null, null) }
        assertEquals(1, calls); assertEquals(ActivationFailure.NEEDS_UPDATE, activationFailure(ActivationStage.API, error))
        assertFalse(error.toString().contains("secret"))
    }
    @Test fun allMutationMethodsFailBeforeTransport() {
        val api = PrivatePeopleApi(HttpTransport { _, _, _ -> error("No mutation request permitted") }, context)
        val p = PrivatePeopleApi.normalize(person()).single()
        assertThrows(UploadDisabled::class.java) { api.create(JSONObject()) }
        assertThrows(UploadDisabled::class.java) { api.update(p, setOf("names"), JSONObject()) }
        assertThrows(UploadDisabled::class.java) { api.delete(p.resource) }
        assertThrows(UploadDisabled::class.java) { api.writePhoto(p.resource, byteArrayOf(1)) }
    }
    @Test fun exactInt64SourceIdsArePreservedAndRoundedNumbersRejected() {
        val raw = person(); raw.getJSONObject("metadata").put("contactId", JSONArray().put("9007199254740993"))
        raw.getJSONObject("metadata").getJSONObject("identityInfo").getJSONArray("sourceIds").getJSONObject(0).put("id", "20000000000001")
        for (key in raw.keys().asSequence().toList()) (raw.opt(key) as? JSONArray)?.let { a ->
            for (i in 0 until a.length()) a.optJSONObject(i)?.optJSONObject("metadata")?.put("encodedContainerId", "20000000000001")
        }
        assertEquals("people/fsa_20000000000001", PrivatePeopleApi.normalize(raw).single().resource)
        raw.getJSONObject("metadata").put("contactId", JSONArray().put(9007199254740992.0))
        assertThrows(IllegalArgumentException::class.java) { PrivatePeopleApi.normalize(raw) }
    }
    @Test fun defaultMonogramsDoNotRequireImageDownloads() {
        val raw = person(); raw.put("photo", JSONArray().put(JSONObject().put("metadata", JSONObject().put("containerType", "CONTACT").put("encodedContainerId", "17")).put("isMonogram", true)))
        assertNull(ContactPhotos.reference(PrivatePeopleApi.normalize(raw).single()))
    }
    @Test fun latePageFailureDoesNotWriteRowsOrAdvanceCheckpoint() {
        val store = Store(); var calls = 0
        val api = PrivatePeopleApi(HttpTransport { _, url, _ ->
            calls++
            if (calls == 1) HttpReply(200, JSONObject(fixture("full")).apply { remove("nextSyncToken"); put("nextPageToken", "page-two") }.toString())
            else { assertEquals("page-two", query(url)["pageToken"]); HttpReply(200, "not-json") }
        }, context)
        assertThrows(IOException::class.java) { ContactsSync(api, store) { SyncMode.DOWNLOAD }.sync() }
        assertEquals(0, store.writes); assertNull(store.saved)
    }
    @Test fun pagedIncrementalReadsFollowPagesThatAlsoCarryASyncToken() {
        val store = Store(); store.saved = "old"; var calls = 0
        val api = PrivatePeopleApi(HttpTransport { _, url, _ ->
            calls++
            assertEquals("old", query(url)["syncParameters.syncToken"])
            if (calls == 1) HttpReply(200, JSONObject(fixture("full")).apply { put("nextSyncToken", "early"); put("nextPageToken", "page-two") }.toString())
            else { assertEquals("page-two", query(url)["pageToken"]); HttpReply(200, """{"nextSyncToken":"final"}""") }
        }, context)
        ContactsSync(api, store) { SyncMode.DOWNLOAD }.sync()
        assertEquals(2, calls); assertNotNull(store.row); assertEquals("final", store.saved)
    }
    @Test fun explicitPartialFailureHoldsCheckpointAndDeletions() {
        val store = Store(); store.apply(PrivatePeopleApi.normalize(person()).single(), null, true); store.saved = "old"
        val reply = JSONObject(fixture("deleted")).put("partialFailureStates", JSONArray().put("EMAIL_LOOKUP_QUOTA_THROTTLED"))
        val diagnostics = SyncDiagnostics()
        val api = PrivatePeopleApi(HttpTransport { _, _, _ -> HttpReply(200, reply.toString()) }, context, diagnostics = diagnostics)
        val report = ContactsSync(api, store, diagnostics) { SyncMode.DOWNLOAD }.sync()
        assertEquals(0, report.skipped); assertTrue(report.partialFailure)
        assertNotNull(store.row); assertEquals("old", store.saved); assertEquals(0, store.removed)
        assertEquals(setOf("EMAIL_LOOKUP_QUOTA_THROTTLED"), diagnostics.partialFailureTokens())
    }
    @Test fun accessCheckDoesNotAcceptAnEmptyOrErrorEnvelope() {
        for (reply in listOf("{}", """{"error":{"status":"PERMISSION_DENIED"}}""")) {
            val api = PrivatePeopleApi(HttpTransport { _, _, _ -> HttpReply(200, reply) }, context)
            assertThrows(IOException::class.java) { api.checkAccess() }
        }
    }
    @Test fun privateAccessCheckIsOneCursorOnlyReadAndNeverLoadsPeople() {
        var calls = 0
        val api = PrivatePeopleApi(HttpTransport { method, url, body ->
            calls++; assertEquals("GET", method); assertNull(body)
            assertEquals("1", query(url)["pageSize"]); assertEquals("person.metadata", query(url)["requestMask.includeField"])
            assertEquals("nextPageToken,nextSyncToken", query(url)["fields"])
            HttpReply(200, """{"people":[{"malformed":true}],"nextSyncToken":"synthetic"}""")
        }, context)
        api.checkAccess(); assertEquals(1, calls)
    }
    @Test fun failedPageRestartsFromDurableCheckpointWithoutPartialImports() {
        val store = Store().apply { saved = "durable" }
        var requests = 0
        val api = PrivatePeopleApi(HttpTransport { _, url, _ ->
            val params = query(url); requests++
            assertEquals("durable", params["syncParameters.syncToken"])
            when (requests) {
                1 -> HttpReply(200, JSONObject(fixture("full")).apply { remove("nextSyncToken"); put("nextPageToken", "volatile-page") }.toString())
                2 -> { assertEquals("volatile-page", params["pageToken"]); throw IOException("Interrupted") }
                else -> { assertFalse(params.containsKey("pageToken")); HttpReply(200, fixture("full")) }
            }
        }, context)
        assertThrows(IOException::class.java) { ContactsSync(api, store) { SyncMode.DOWNLOAD }.sync() }
        assertEquals("durable", store.saved); assertEquals(0, store.writes)
        // A new engine instance has no volatile pagination state to resume.
        ContactsSync(api, store) { SyncMode.DOWNLOAD }.sync()
        assertEquals(3, requests); assertEquals(1, store.writes); assertEquals("synthetic-sync-1", store.saved)
    }
    @Test fun incrementalTombstonesWaitForTheFinalPageBeforeRemovingRows() {
        val store = Store(); store.apply(PrivatePeopleApi.normalize(person()).single(), null, true); store.saved = "old"
        var requests = 0; var first: Map<String, String>? = null
        val api = PrivatePeopleApi(HttpTransport { _, url, _ ->
            val params = query(url); requests++
            assertEquals(0, store.removed); assertEquals("old", store.saved)
            if (requests == 1) {
                first = params
                HttpReply(200, JSONObject(fixture("deleted")).apply { remove("nextSyncToken"); put("nextPageToken", "delta-page") }.toString())
            } else {
                assertEquals(first, params - "pageToken")
                HttpReply(200, """{"nextSyncToken":"final-delta"}""")
            }
        }, context)
        ContactsSync(api, store) { SyncMode.DOWNLOAD }.sync()
        assertEquals(2, requests); assertEquals(1, store.removed); assertEquals("final-delta", store.saved)
    }
    @Test fun intermediateSyncTokensAreNeverReturnedAsCheckpoints() {
        val api = PrivatePeopleApi(HttpTransport { _, _, _ -> HttpReply(200,
            """{"nextPageToken":"page","nextSyncToken":"premature"}""") }, context)
        assertNull(api.list(null, null).nextSync)
        assertNull(api.listGroups(null, null).nextSync)
    }
    @Test fun bestiesProductMembershipImportsCleanlyAndRoundTripsOnStar() {
        val raw = person()
        val meta = JSONObject().put("containerType", "CONTACT").put("encodedContainerId", "17")
        raw.put("contactGroupMembership", JSONArray()
            .put(JSONObject().put("metadata", meta).put("systemContactGroupId", "MY_CONTACTS"))
            .put(JSONObject().put("metadata", meta).put("productContactGroupId", "PRODUCT_BESTIES").put("contactGroupId", "productBesties")))
        var sentBody: JSONObject? = null
        val api = PrivatePeopleApi(HttpTransport { method, _, body ->
            if (method == "GET") HttpReply(200, JSONObject().put("people", JSONArray().put(raw)).put("nextSyncToken", "next").toString())
            else {
                sentBody = JSONObject(body!!)
                HttpReply(200, JSONObject().put("personResponse", JSONObject().put("status", "SUCCESS")
                    .put("responseStatus", JSONObject().put("code", 0)).put("person", raw)).toString())
            }
        }, context, canUpload = { true })
        val page = api.list(null, null)
        assertEquals(0, page.skipped); assertEquals(1, page.people.size)
        val contact = page.people.single()
        assertEquals(setOf(PrivatePeopleApi.groupResource("myContacts")), Memberships.resources(contact))
        // Starring a Bestie must succeed and echo the product membership back so Besties status isn't erased.
        val updatedMemberships = setOf("myContacts", "starred").map(PrivatePeopleApi::groupResource).toSet()
        val payload = JSONObject().put("memberships", Memberships.json(updatedMemberships))
        api.update(contact, setOf("memberships"), api.prepareUpdate(contact, setOf("memberships"), payload))
        val outgoing = sentBody!!.getJSONArray("contactGroupMembership")
        val productEntries = (0 until outgoing.length()).map { outgoing.getJSONObject(it) }.filter { it.has("productContactGroupId") }
        assertEquals(1, productEntries.size)
        assertEquals("PRODUCT_BESTIES", productEntries.single().getString("productContactGroupId"))
        assertEquals("productBesties", productEntries.single().getString("contactGroupId"))
        assertEquals("17", productEntries.single().getJSONObject("metadata").getString("encodedContainerId"))
    }
    @Test fun canonicalSystemGroupEnumsAndUnknownMembershipIdsDoNotDropContact() {
        val raw = person()
        val meta = JSONObject().put("containerType", "CONTACT").put("encodedContainerId", "17")
        raw.put("contactGroupMembership", JSONArray()
            .put(JSONObject().put("metadata", meta).put("systemContactGroupId", "MY_CONTACTS"))
            .put(JSONObject().put("metadata", meta).put("systemContactGroupId", "CHAT_BUDDIES"))
            .put(JSONObject().put("metadata", meta).put("systemContactGroupId", "BLOCKED"))
            .put(JSONObject().put("metadata", meta).put("systemContactGroupId", "ALL")))
        val contact = PrivatePeopleApi.normalize(raw).single()
        assertEquals(setOf("myContacts", "chatBuddies", "blocked", "all").map(PrivatePeopleApi::groupResource).toSet(),
            Memberships.resources(contact))
        assertEquals(0, contact.json.getJSONArray("_privateUnsupported").length())
        // Unknown system enum, non-hex contactGroupId, and disagreeing IDs degrade memberships without dropping contact.
        raw.getJSONArray("contactGroupMembership")
            .put(JSONObject().put("metadata", meta).put("systemContactGroupId", "FUTURE_SYSTEM_GROUP"))
            .put(JSONObject().put("metadata", meta).put("contactGroupId", "not-hex-id"))
            .put(JSONObject().put("metadata", meta).put("contactGroupId", "42").put("systemContactGroupId", "FRIENDS"))
        val diagnostics = SyncDiagnostics()
        val api = PrivatePeopleApi(HttpTransport { _, _, _ -> HttpReply(200, JSONObject().put("people", JSONArray().put(raw)).put("nextSyncToken", "next").toString()) }, context, diagnostics = diagnostics)
        val page = api.list(null, null)
        assertEquals(0, page.skipped); assertEquals(1, page.people.size)
        assertTrue(PrivatePeopleApi.groupResource("42") in Memberships.resources(page.people.single()))
        assertEquals(1, diagnostics.degradedCounts()["membership_unknown_system"])
        assertEquals(1, diagnostics.degradedCounts()["membership_invalid_group_id"])
        assertEquals(1, diagnostics.degradedCounts()["membership_id_mismatch"])
        assertThrows(UnsupportedContactEdit::class.java) {
            api.prepareUpdate(page.people.single(), setOf("memberships"), JSONObject().put("memberships", JSONArray()))
        }
    }
    @Test fun dateMsAndTextBirthdaysAndEventsParseWithoutDroppingContact() {
        val raw = person()
        val meta = JSONObject().put("containerType", "CONTACT").put("encodedContainerId", "17")
        val yearlessMs = java.util.GregorianCalendar(java.util.TimeZone.getTimeZone("UTC"), java.util.Locale.ROOT).apply {
            gregorianChange = java.util.Date(Long.MIN_VALUE); clear()
            set(java.util.GregorianCalendar.ERA, java.util.GregorianCalendar.BC); set(1, 4, 21, 0, 0, 0)
        }.timeInMillis
        val regularMs = java.util.GregorianCalendar(java.util.TimeZone.getTimeZone("UTC"), java.util.Locale.ROOT).apply {
            gregorianChange = java.util.Date(Long.MIN_VALUE); clear(); set(1990, 9, 15, 0, 0, 0)
        }.timeInMillis
        raw.put("birthday", JSONArray()
            .put(JSONObject().put("metadata", meta).put("dateMs", yearlessMs.toString()))
            .put(JSONObject().put("metadata", meta).put("calendarDay", JSONObject().put("year", 1990)).put("value", "05/12"))
            .put(JSONObject().put("metadata", meta).put("value", "March 5")))
        raw.put("event", JSONArray()
            .put(JSONObject().put("metadata", meta).put("timestampMillis", regularMs.toString()).put("type", "anniversary"))
            .put(JSONObject().put("metadata", meta).put("calendarDay", JSONObject().put("year", 2020)).put("type", "other")))
        val diagnostics = SyncDiagnostics()
        val api = PrivatePeopleApi(HttpTransport { _, _, _ -> HttpReply(200, JSONObject().put("people", JSONArray().put(raw)).put("nextSyncToken", "next").toString()) }, context, diagnostics = diagnostics)
        val page = api.list(null, null)
        assertEquals(0, page.skipped); assertEquals(1, page.people.size)
        val contact = page.people.single()
        assertEquals(2, contact.json.getJSONArray("birthdays").length())
        assertEquals("--05-21", ContactDates.format(contact.json.getJSONArray("birthdays").getJSONObject(0).getJSONObject("date")))
        assertEquals("--05-12", ContactDates.format(contact.json.getJSONArray("birthdays").getJSONObject(1).getJSONObject("date")))
        assertEquals(1, contact.json.getJSONArray("events").length())
        assertEquals("1990-10-15", ContactDates.format(contact.json.getJSONArray("events").getJSONObject(0).getJSONObject("date")))
        assertEquals(2, diagnostics.degradedCounts()["date_unparseable"])
        assertThrows(UnsupportedContactEdit::class.java) { api.prepareUpdate(contact, setOf("birthdays"), JSONObject().put("birthdays", JSONArray())) }
        assertThrows(UnsupportedContactEdit::class.java) { api.prepareUpdate(contact, setOf("events"), JSONObject().put("events", JSONArray())) }
    }
    @Test fun dedupedProfileWithContactContainerIncludesFieldAndHoldsEdits() {
        val raw = person()
        raw.put("email", JSONArray().put(JSONObject().put("value", "deduped@example.invalid").put("metadata", JSONObject()
            .put("containerType", "PROFILE")
            .put("otherDedupedContainers", JSONArray().put(JSONObject().put("containerType", "CONTACT").put("id", "17"))))))
        val diagnostics = SyncDiagnostics()
        val api = PrivatePeopleApi(HttpTransport { _, _, _ -> HttpReply(200, JSONObject().put("people", JSONArray().put(raw)).put("nextSyncToken", "next").toString()) }, context, diagnostics = diagnostics)
        val page = api.list(null, null)
        assertEquals(0, page.skipped); assertEquals(1, page.people.size)
        val contact = page.people.single()
        assertEquals("deduped@example.invalid", contact.json.getJSONArray("emailAddresses").getJSONObject(0).getString("value"))
        assertEquals(1, diagnostics.degradedCounts()["deduped_contact"])
        assertThrows(UnsupportedContactEdit::class.java) { api.prepareUpdate(contact, setOf("emailAddresses"), JSONObject().put("emailAddresses", JSONArray())) }
    }
    @Test fun mergedPersonIsolatesBadContactAndKeepsHealthySibling() {
        val raw = person()
        raw.getJSONObject("metadata").getJSONArray("contactId").put("35")
        raw.getJSONObject("metadata").getJSONObject("identityInfo").getJSONArray("sourceIds")
            .put(JSONObject().put("containerType", "CONTACT").put("id", "23")) // missing sourceEtag
        val diagnostics = SyncDiagnostics()
        val api = PrivatePeopleApi(HttpTransport { _, _, _ -> HttpReply(200, JSONObject().put("people", JSONArray().put(raw)).put("nextSyncToken", "next").toString()) }, context, diagnostics = diagnostics)
        val page = api.list(null, null)
        assertEquals(listOf("people/fsa_17"), page.people.map { it.resource })
        assertEquals(1, page.skipped); assertEquals(setOf("people/fsa_23"), page.unreadableResources)
        assertEquals(1, diagnostics.skipCounts()["missing_etag"])
    }
    @Test fun multipleContactPhotosPickPrimaryOrFirstWithoutDroppingContact() {
        val raw = person()
        val meta = JSONObject().put("containerType", "CONTACT").put("encodedContainerId", "17")
        raw.put("photo", JSONArray()
            .put(JSONObject().put("metadata", meta).put("url", "https://lh3.googleusercontent.com/first").put("photoToken", "tok1").put("isDefault", false))
            .put(JSONObject().put("metadata", meta).put("url", "https://lh3.googleusercontent.com/second").put("photoToken", "tok2").put("isDefault", false)))
        val firstSelected = PrivatePeopleApi.normalize(raw).single()
        assertNotNull(ContactPhotos.reference(firstSelected))
        // When the second photo is marked containerPrimary, it wins over the first.
        raw.getJSONArray("photo").getJSONObject(1).put("metadata", JSONObject(meta.toString()).put("containerPrimary", true))
        val secondSelected = PrivatePeopleApi.normalize(raw).single()
        assertNotEquals(ContactPhotos.reference(firstSelected), ContactPhotos.reference(secondSelected))
    }
    @Test fun extraSourceIdsAreIgnoredAndNewestLastUpdatedMicrosWins() {
        val raw = person()
        val sources = raw.getJSONObject("metadata").getJSONObject("identityInfo").getJSONArray("sourceIds")
        sources.getJSONObject(0).put("lastUpdatedMicros", "100")
        sources.put(JSONObject().put("containerType", "CONTACT").put("id", "17").put("sourceEtag", "newer-etag").put("lastUpdatedMicros", "200"))
        sources.put(JSONObject().put("containerType", "CONTACT").put("id", "99").put("sourceEtag", "extra-unlisted"))
        val contact = PrivatePeopleApi.normalize(raw).single()
        assertEquals("people/fsa_17", contact.resource); assertEquals("newer-etag", contact.etag)
    }
    @Test fun conflictingDeletedFlagAcrossDuplicateSourcesQuarantinesContact() {
        val raw = person()
        val sources = raw.getJSONObject("metadata").getJSONObject("identityInfo").getJSONArray("sourceIds")
        sources.getJSONObject(0).put("lastUpdatedMicros", "200")
        sources.put(JSONObject().put("containerType", "CONTACT").put("id", "17").put("deleted", true).put("lastUpdatedMicros", "100"))
        val diagnostics = SyncDiagnostics()
        val api = PrivatePeopleApi(HttpTransport { _, _, _ -> HttpReply(200, JSONObject().put("people", JSONArray().put(raw)).put("nextSyncToken", "next").toString()) }, context, diagnostics = diagnostics)
        val page = api.list(null, null)
        assertTrue(page.people.isEmpty())
        assertEquals(1, page.skipped)
        assertEquals(setOf("people/fsa_17"), page.unreadableResources)
        assertEquals(1, diagnostics.skipCounts()["conflicting_deleted"])
    }
    @Test fun ambiguousContainerAndUnparseableDedupedEntryHoldOutboundEdits() {
        val raw = person()
        raw.put("email", JSONArray()
            .put(JSONObject().put("value", "empty-meta@example.invalid").put("metadata", JSONObject()))
            .put(JSONObject().put("value", "good@example.invalid").put("metadata", JSONObject().put("containerType", "CONTACT").put("encodedContainerId", "17"))))
        raw.put("phone", JSONArray()
            .put(JSONObject().put("value", "+15550000").put("metadata", JSONObject().put("containerType", "PROFILE").put("container", "CONTACT"))))
        raw.put("nickname", JSONArray()
            .put(JSONObject().put("value", "star").put("metadata", JSONObject().put("containerType", "PROFILE")
                .put("otherDedupedContainers", JSONArray().put(JSONObject().put("containerType", "CONTACT"))))))
        val diagnostics = SyncDiagnostics()
        val api = PrivatePeopleApi(HttpTransport { _, _, _ -> HttpReply(200, JSONObject().put("people", JSONArray().put(raw)).put("nextSyncToken", "next").toString()) }, context, diagnostics = diagnostics)
        val contact = api.list(null, null).people.single()
        assertEquals(setOf("emailAddresses", "phoneNumbers", "nicknames"), contact.incompleteFields())
        assertEquals(2, diagnostics.degradedCounts()["item_missing_container"])
        assertEquals(1, diagnostics.degradedCounts()["deduped_contact"])
        for (field in listOf("emailAddresses", "phoneNumbers", "nicknames")) {
            assertThrows(UnsupportedContactEdit::class.java) { api.prepareUpdate(contact, setOf(field), JSONObject().put(field, JSONArray())) }
        }
    }
    @Test fun tokenOnlyPhotoIsAcceptedAndMalformedPhotoMarksPhotoUnreadable() {
        val raw = person()
        val meta = JSONObject().put("containerType", "CONTACT").put("encodedContainerId", "17")
        raw.put("photo", JSONArray().put(JSONObject().put("metadata", meta).put("photoToken", "tok-only").put("isDefault", false)))
        val tokenOnly = PrivatePeopleApi.normalize(raw).single()
        assertNotNull(ContactPhotos.reference(tokenOnly))
        assertFalse(tokenOnly.photoUnreadable())
        // Malformed photo item marks photoUnreadable so PhotosSync never deletes an installed photo.
        raw.put("photo", JSONArray().put(JSONObject().put("metadata", meta).put("isDefault", false)))
        val unreadable = PrivatePeopleApi.normalize(raw).single()
        assertNull(ContactPhotos.reference(unreadable))
        assertTrue(unreadable.photoUnreadable())
    }
    @Test fun ignoredSystemGroupIsClassifiedAndPreservedAcrossUpdate() {
        val rawGroup = JSONObject().put("statusCode", "OK").put("result", JSONObject()
            .put("id", JSONObject().put("id", "99")).put("groupType", JSONObject().put("type", "SYSTEM_CONTACT_GROUP"))
            .put("name", JSONObject().put("value", "Future System")))
        val rawPerson = person().put("contactGroupMembership", JSONArray()
            .put(JSONObject().put("metadata", JSONObject().put("containerType", "CONTACT").put("encodedContainerId", "17")).put("contactGroupId", "myContacts"))
            .put(JSONObject().put("metadata", JSONObject().put("containerType", "CONTACT").put("encodedContainerId", "17")).put("contactGroupId", "99")))
        var putBody: JSONObject? = null
        val api = PrivatePeopleApi(HttpTransport { method, url, body ->
            when {
                url.contains("contactGroups/list") -> HttpReply(200, JSONObject().put("groups", JSONArray().put(rawGroup)).put("nextSyncToken", "g1").toString())
                url.contains("people/sync") -> HttpReply(200, JSONObject().put("people", JSONArray().put(rawPerson)).put("nextSyncToken", "p1").toString())
                method == "PUT" -> {
                    putBody = JSONObject(body!!)
                    HttpReply(200, JSONObject().put("personResponse", JSONObject().put("status", "SUCCESS").put("person", rawPerson)).toString())
                }
                else -> error("Unexpected $method $url")
            }
        }, context, { true })
        val groupPage = api.listGroups(null, null)
        assertEquals(0, groupPage.skipped); assertTrue(groupPage.groups.isEmpty())
        assertTrue(api.isIgnoredGroup(PrivatePeopleApi.groupResource("99")))
        val contact = api.list(null, null).people.single()
        assertEquals(setOf(PrivatePeopleApi.groupResource("myContacts")), Memberships.resources(contact))
        // Updating memberships preserves the ignored system group membership in the outbound PUT.
        val updated = JSONObject().put("memberships", Memberships.json(setOf(PrivatePeopleApi.groupResource("myContacts"), PrivatePeopleApi.groupResource("starred"))))
        api.update(contact, setOf("memberships"), updated)
        val sentMemberships = putBody!!.getJSONArray("contactGroupMembership")
        val sentIds = (0 until sentMemberships.length()).map { sentMemberships.getJSONObject(it).optString("contactGroupId") }.toSet()
        assertEquals(setOf("myContacts", "starred", "99"), sentIds)
    }
    @Test fun malformedPartialFailureStatesMarksPartialFailureAndRecordsUnknown() {
        val diagnostics = SyncDiagnostics()
        val api = PrivatePeopleApi(HttpTransport { _, _, _ ->
            HttpReply(200, JSONObject().put("people", JSONArray().put(person())).put("partialFailureStates", "BAD_SHAPE").put("nextSyncToken", "next").toString())
        }, context, diagnostics = diagnostics)
        val page = api.list(null, null)
        assertTrue(page.partialFailure)
        assertEquals(setOf("UNKNOWN"), diagnostics.partialFailureTokens())
    }

}
