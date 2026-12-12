/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.people

import android.accounts.Account
import android.app.Application
import android.content.ContentProviderClient
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.Organization
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Event
import android.provider.ContactsContract.CommonDataKinds.Im
import android.provider.ContactsContract.CommonDataKinds.Nickname
import android.provider.ContactsContract.CommonDataKinds.Website
import android.provider.ContactsContract.Data
import android.provider.ContactsContract.RawContacts
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.people.sync.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [28])
class ImportedContactsSyncTest {
    private val account = Account("switch-fixture@invalid", "com.google")
    private fun person(id: String = "17", name: String = "Synthetic", phone: String = "123", etag: String = "e1"): Person = Person.parse(
        JSONObject().put("resourceName", "people/fsa_$id").put("metadata", JSONObject().put("sources", JSONArray()
            .put(JSONObject().put("type", "CONTACT").put("id", id).put("etag", etag))))
            .put("names", JSONArray().put(JSONObject().put("givenName", name)))
            .put("phoneNumbers", JSONArray().put(JSONObject().put("value", phone).put("type", "mobile"))))

    private inner class Api : ContactsApi {
        val remote = linkedMapOf<String, Person>()
        val tombstones = mutableListOf<Person>()
        val listTokens = mutableListOf<String?>()
        var creates = 0; var updates = 0; var deletes = 0; var skipped = 0
        var canUpload: () -> Boolean = { true }
        var afterList: (() -> Unit)? = null
        var directGet: ((String) -> Person?)? = null
        /** What an incremental read returns; by default every read lists every contact. */
        var changes: List<Person>? = null
        override fun list(syncToken: String?, pageToken: String?): Page {
            listTokens.add(syncToken)
            val people = changes?.takeIf { syncToken != null } ?: (remote.values.toList() + tombstones)
            return Page(people, null, "cursor", skipped).also { afterList?.invoke() }
        }
        override fun get(resource: String) = directGet?.invoke(resource) ?: remote[resource]
        override fun create(body: JSONObject): Person {
            if (!canUpload()) throw UploadDisabled()
            creates++
            val json = JSONObject(body.toString()).put("resourceName", "people/fsa_a${creates}")
                .put("metadata", JSONObject().put("sources", JSONArray().put(JSONObject().put("type", "CONTACT")
                    .put("id", "a$creates").put("etag", "created"))))
            return Person.parse(json).also { remote[it.resource] = it }
        }
        override fun update(person: Person, fields: Set<String>, body: JSONObject): Person {
            if (!canUpload()) throw UploadDisabled()
            updates++
            val json = JSONObject(remote.getValue(person.resource).json.toString())
            for (field in fields) json.put(field, body.getJSONArray(field))
            json.getJSONObject("metadata").getJSONArray("sources").getJSONObject(0).put("etag", "updated-$updates")
            return Person.parse(json).also { remote[it.resource] = it }
        }
        override fun delete(resource: String) {
            if (!canUpload()) throw UploadDisabled()
            deletes++; remote.remove(resource)
        }
    }
    private inner class Fixture(val provider: ImportContactsProvider, val client: ContentProviderClient, val prefs: ContactSyncPreferences) {
        val api = Api()
        val store get() = AndroidContactStore(client, account, prefs, backendOwner = PrivatePeopleApi.OWNER)
        fun sync() = ContactsSync(api, store) { prefs.mode }.sync()
        fun imported(source: String? = null, data: Person = person(), rawAccount: Account? = account, owner: String? = null,
            dirty: Boolean = true, dataset: String? = null, deleted: Boolean = false): Long =
            provider.addRaw(rawAccount, source, owner, dirty, dataset, deleted).also { provider.addFields(it, data) }
        fun editPhone(id: Long, number: String) = provider.update(Data.CONTENT_URI, ContentValues().apply { put(Phone.NUMBER, number) },
            "${Data.RAW_CONTACT_ID}=? AND ${Data.MIMETYPE}=?", arrayOf(id.toString(), Phone.CONTENT_ITEM_TYPE))
        // Native provider-shaped columns, deliberately independent of ContactFieldMapper.rows().
        fun nativeImported(source: String?, extra: ContentValues? = null): Long = provider.addRaw(account, source).also { id ->
            val rows = listOf(ContentValues().apply {
                put(Data.MIMETYPE, StructuredName.CONTENT_ITEM_TYPE); put(StructuredName.GIVEN_NAME, "Synthetic")
                put(StructuredName.DISPLAY_NAME, "Synthetic")
                put(StructuredName.FULL_NAME_STYLE, 1); put(StructuredName.PHONETIC_NAME_STYLE, 0)
            }, ContentValues().apply {
                put(Data.MIMETYPE, Phone.CONTENT_ITEM_TYPE); put(Phone.NUMBER, "123"); put(Phone.TYPE, Phone.TYPE_MOBILE)
            }) + listOfNotNull(extra)
            for (row in rows) provider.insert(Data.CONTENT_URI, ContentValues(row).apply { put(Data.RAW_CONTACT_ID, id) })
        }
        fun data(id: Long, mime: String, column: String): String? = provider.query(Data.CONTENT_URI, arrayOf(column),
            "${Data.RAW_CONTACT_ID}=? AND ${Data.MIMETYPE}=?", arrayOf(id.toString(), mime), null).use {
            if (it.moveToFirst()) it.getString(0) else null
        }
        fun raw(id: Long, column: String): String? = provider.query(RawContacts.CONTENT_URI, arrayOf(column), "_id=?", arrayOf(id.toString()), null).use {
            assertTrue(it.moveToFirst()); it.getString(0)
        }
        fun syncWrite(uri: android.net.Uri, values: ContentValues, selection: String, vararg args: String) = provider.update(
            uri.buildUpon().appendQueryParameter(ContactsContract.CALLER_IS_SYNCADAPTER, "true").build(), values, selection, arrayOf(*args))
        fun dataIds(id: Long): List<Long> = provider.query(Data.CONTENT_URI, arrayOf(Data._ID), "${Data.RAW_CONTACT_ID} IN (?)", arrayOf(id.toString()),
            "${Data._ID} ASC").use { buildList { while (it.moveToNext()) add(it.getLong(0)) } }
        fun people(count: Int) = (1..count).map { person("$it", name = "Synthetic $it", phone = "30$it") }.onEach { api.remote[it.resource] = it }
    }
    private fun fixture(mode: SyncMode = SyncMode.TWO_WAY, block: Fixture.() -> Unit) {
        val context: Context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("contacts-sync", 0).edit().clear().commit()
        context.getSharedPreferences("contacts-migration-privacy", 0).edit().clear().commit()
        val provider = ImportContactsProvider()
        provider.attachInfo(context, ProviderInfo().apply { authority = ContactsContract.AUTHORITY })
        ShadowContentResolver.registerProviderInternal(ContactsContract.AUTHORITY, provider)
        val prefs = ContactSyncPreferences(context, account)
        prefs.configure(mode, 0)
        context.contentResolver.acquireContentProviderClient(ContactsContract.AUTHORITY)!!.use {
            try { Fixture(provider, it, prefs).block() } finally { provider.shutdown() }
        }
    }

    @Test fun exactGoogleSourceIdAdoptsTheImportedRawRowBeforeDownload() = fixture {
        val original = person(); api.remote[original.resource] = original
        val id = imported("17")
        sync()
        val row = store.contacts().single()
        assertEquals(id, row.id); assertEquals(original.resource, row.resource); assertEquals(original.etag, row.etag)
        assertEquals(PrivatePeopleApi.OWNER, raw(id, RawContacts.SYNC4)); assertFalse(row.dirty)
        assertEquals(listOf(id), provider.rawIds); assertEquals(0, api.creates); assertEquals(0, api.updates)
    }
    @Test fun sourceLessImportUploadsOnceAndDownloadUsesTheSameRawRow() = fixture {
        val id = imported()
        assertEquals(1, sync().uploaded)
        assertEquals(1, api.creates); assertEquals(id, store.contacts().single().id)
        assertNotNull(store.contacts().single().resource)
        sync(); assertEquals(1, api.creates); assertEquals(listOf(id), provider.rawIds)
    }
    @Test fun sourceLessImportCanMatchOneCompleteRemoteContactWithoutCreatingItAgain() = fixture {
        val original = person(); api.remote[original.resource] = original
        val id = imported()
        sync()
        assertEquals(original.resource, store.contacts().single().resource); assertEquals(listOf(id), provider.rawIds)
        assertEquals(0, api.creates)
    }
    @Test fun preAdoptionDirtyEditSurvivesAsAConflictWithoutAnOriginalEtag() = fixture {
        val original = person(); api.remote[original.resource] = original
        val id = imported("17")
        editPhone(id, "456")
        assertEquals(1, sync().conflicts)
        assertEquals(0, api.updates); assertEquals(0, api.creates)
        assertEquals("123", api.remote.getValue(original.resource).json.getJSONArray("phoneNumbers").getJSONObject(0).getString("value"))
        val row = store.contacts().single()
        assertEquals(id, row.id); assertTrue(row.dirty); assertEquals("conflict", row.pending!!.getString("kind"))
        assertEquals("456", JSONArray(row.fields.getValue("phoneNumbers")).getJSONObject(0).getString("value"))
        sync(); assertEquals(0, api.updates)
    }
    @Test fun importedProjectionDoesNotEraseCloudFieldsThatSwitchDidNotCopy() = fixture {
        val original = person().also { it.json.put("emailAddresses", JSONArray().put(JSONObject().put("value", "synthetic@invalid").put("type", "home"))) }
        api.remote[original.resource] = original
        imported("17")
        sync()
        assertEquals(0, api.updates)
        assertEquals("synthetic@invalid", api.remote.getValue(original.resource).json.getJSONArray("emailAddresses").getJSONObject(0).getString("value"))
        assertEquals(store.project(api.remote.getValue(original.resource)), store.contacts().single().fields)
    }
    @Test fun foreignOrUnknownSourceIdsAreNeverAdoptedByContentOrGuessedNumericAliases() = fixture {
        val original = person(); api.remote[original.resource] = original
        val foreign = listOf("foreign-id", "23", "people/c23").map { imported(it) }
        assertEquals(3, sync().unverifiedImports)
        assertEquals(1, store.contacts().size); assertEquals(0, api.creates); assertEquals(0, api.updates)
        for (id in foreign) { assertNull(raw(id, RawContacts.SYNC4)); assertEquals("1", raw(id, RawContacts.DIRTY)) }
        assertEquals(4, provider.rawIds.size)
    }
    @Test fun accountDatasetAndOtherAdaptersRowsRemainSeparate() = fixture {
        val excluded = listOf(imported("17", rawAccount = Account("other@invalid", "com.google")), imported("17", rawAccount = null),
            imported("17", dataset = "foreign"), imported("17", owner = "foreign-adapter"))
        api.remote[person().resource] = person()
        sync()
        assertEquals(1, store.contacts().size); assertEquals(5, provider.rawIds.size)
        assertNull(raw(excluded[0], RawContacts.SYNC4)); assertNull(raw(excluded[1], RawContacts.SYNC4))
        assertNull(raw(excluded[2], RawContacts.SYNC4)); assertEquals("foreign-adapter", raw(excluded[3], RawContacts.SYNC4))
    }
    @Test fun twoSourceIdCopiesBeforeTheFirstSyncConvergeToOneRawRow() = fixture {
        api.remote[person().resource] = person()
        val first = imported("17"); imported("17")
        sync()
        assertEquals(listOf(first), provider.rawIds); assertEquals(0, api.creates); assertEquals(0, api.updates)
    }
    @Test fun secondSourceLessTransferAfterUploadAndLocalEditDoesNotRevertOrDuplicate() = fixture {
        val first = imported(); sync()
        editPhone(first, "456"); sync()
        imported(); sync(); sync()
        assertEquals(listOf(first), provider.rawIds); assertEquals(1, api.creates); assertEquals(1, api.updates)
        assertEquals("456", store.contacts().single().fields.let { JSONArray(it.getValue("phoneNumbers")).getJSONObject(0).getString("value") })
    }
    @Test fun downloadAfterImportAndSecondGoogleTransferBothKeepTheOriginalRawId() = fixture {
        val original = person(); api.remote[original.resource] = original
        val id = imported("17"); sync()
        api.remote[original.resource] = person(name = "Changed on Google", etag = "e2")
        sync(); assertEquals(id, store.contacts().single().id)
        imported("17"); sync()
        assertEquals(listOf(id), provider.rawIds); assertEquals(0, api.updates); assertEquals(0, api.creates)
        assertEquals(store.project(api.remote.getValue(original.resource)), store.contacts().single().fields)
    }
    @Test fun downloadOnlyKeepsDirtyImportEditsWithoutUploading() = fixture(SyncMode.DOWNLOAD) {
        val original = person(); api.remote[original.resource] = original
        val id = imported("17"); editPhone(id, "456")
        sync(); sync()
        val row = store.contacts().single()
        assertEquals(id, row.id); assertTrue(row.dirty); assertEquals("1", raw(id, RawContacts.RAW_CONTACT_IS_READ_ONLY))
        assertEquals("456", JSONArray(row.fields.getValue("phoneNumbers")).getJSONObject(0).getString("value"))
        assertEquals(SyncMode.DOWNLOAD, prefs.mode); assertEquals(0, api.updates)
    }
    @Test fun syncOffDoesNotReadOrAdoptAnything() = fixture(SyncMode.OFF) {
        val id = imported("17"); sync()
        assertTrue(api.listTokens.isEmpty()); assertNull(raw(id, RawContacts.SYNC4)); assertEquals(SyncMode.OFF, prefs.mode)
    }
    @Test fun migrationHoldSurvivesAdoptionAndResumesTheSameDirtyRow() = fixture {
        val privacy = ContactMigrationPrivacy(RuntimeEnvironment.getApplication())
        privacy.developerControlsEnabled = true; privacy.beginMigration()
        api.canUpload = { !ContactMigrationPrivacy(RuntimeEnvironment.getApplication()).held }
        val id = imported()
        sync()
        assertTrue(privacy.held); assertTrue(store.contacts().single().dirty); assertNull(store.contacts().single().pending)
        assertEquals(0, api.creates); assertEquals(listOf(id), provider.rawIds)
        privacy.ownerResume(); sync()
        assertEquals(1, api.creates); assertFalse(store.contacts().single().dirty)
    }
    @Test fun developerImportGateAndFloorStillExcludeUnownedRows() = fixture {
        ContactMigrationPrivacy(RuntimeEnvironment.getApplication()).developerControlsEnabled = true
        val old = imported("17")
        prefs.initializePrivateFloors(old, 0)
        prefs.uploadNewContacts = false
        val later = imported()
        sync(); assertTrue(store.contacts().isEmpty()); assertNull(raw(old, RawContacts.SYNC4)); assertNull(raw(later, RawContacts.SYNC4))
        prefs.uploadNewContacts = true; sync()
        assertEquals(1, api.creates); assertNull(raw(old, RawContacts.SYNC4)); assertEquals(later, store.contacts().single().id)
    }
    @Test fun incompleteSnapshotCannotAdoptOrUploadANewImport() = fixture {
        val id = imported(); api.skipped = 1
        val report = sync()
        assertEquals(1, report.skipped); assertNull(raw(id, RawContacts.SYNC4)); assertEquals(0, api.creates)
        assertNull(store.checkpoint())
    }
    @Test fun concurrentEditDuringAdoptionFailsTheVersionAssertionAndKeepsNativeData() = fixture {
        val id = imported("17"); api.remote[person().resource] = person()
        provider.beforeBatch = { provider.beforeBatch = null; editPhone(id, "456") }
        assertThrows(android.content.OperationApplicationException::class.java) { sync() }
        assertNull(raw(id, RawContacts.SYNC4)); assertEquals(listOf(id), provider.rawIds)
        sync(); assertEquals(0, api.updates); assertTrue(store.contacts().single().dirty)
    }
    @Test fun ambiguousContentAndDifferentDirtyDuplicateAreKeptForReview() = fixture {
        api.remote[person().resource] = person(); api.remote[person("18").resource] = person("18")
        val ambiguous = imported()
        assertTrue(sync().unverifiedImports > 0); assertNull(raw(ambiguous, RawContacts.SYNC4)); assertEquals(0, api.creates)
        val changed = imported("17", person(phone = "999"))
        assertTrue(sync().unverifiedImports > 0); assertNull(raw(changed, RawContacts.SYNC4)); assertEquals(0, api.updates)
    }
    @Test fun sourceLessRepeatFindsOwnedIdentityEvenWithADirtyNativeEdit() = fixture {
        val original = person(); api.remote[original.resource] = original
        sync()
        val keeper = store.contacts().single().id
        editPhone(keeper, "456")
        imported()
        sync()
        assertEquals(listOf(keeper), provider.rawIds); assertEquals(1, api.updates); assertEquals(0, api.creates)
    }
    @Test fun identicalSecondImportCollapsesWhileFirstImportIsHeldInConflict() = fixture {
        api.remote[person().resource] = person()
        val first = imported("17", person(phone = "456")); sync()
        val pending = canonical(store.contacts().single().pending)
        imported("17", person(phone = "456")); sync()
        assertEquals(listOf(first), provider.rawIds)
        assertEquals(pending, canonical(store.contacts().single().pending)); assertEquals(0, api.updates)
    }
    @Test fun unknownSourceDoesNotHoldCheckpointOrUnrelatedRemoteDeletion() = fixture {
        api.remote[person().resource] = person()
        val foreign = imported("foreign")
        assertEquals(1, sync().unverifiedImports); assertEquals("cursor", store.checkpoint())
        val downloaded = store.contacts().single().id
        api.remote.clear()
        api.tombstones.add(Person.parse(JSONObject().put("resourceName", person().resource).put("metadata", JSONObject().put("deleted", true))))
        assertEquals(1, sync().unverifiedImports)
        assertEquals(listOf(null, "cursor"), api.listTokens)
        assertEquals(listOf(foreign), provider.rawIds); assertFalse(provider.rawIds.contains(downloaded))
    }
    @Test fun unknownSourceCanBeRevisitedWhenTheRemoteIdentityAppearsLater() = fixture {
        val id = imported("17")
        sync(); assertNull(raw(id, RawContacts.SYNC4))
        api.remote[person().resource] = person()
        sync()
        assertEquals(listOf(id), provider.rawIds); assertEquals(person().resource, store.contacts().single().resource)
        assertEquals(listOf(null, "cursor"), api.listTokens)
    }
    @Test fun nativeEditAndDeletionAfterAdoptionUseTheSameCloudIdentity() = fixture {
        val original = person(); api.remote[original.resource] = original
        val id = imported("17"); sync()
        editPhone(id, "456"); sync()
        assertEquals(1, api.updates); assertEquals(0, api.creates)
        provider.delete(RawContacts.CONTENT_URI, "_id=?", arrayOf(id.toString()))
        sync(); assertEquals(1, api.deletes); assertTrue(provider.rawIds.isEmpty())
    }
    @Test fun repeatedImportRetainsTheFavoriteFlag() = fixture {
        api.remote[person().resource] = person()
        val id = imported("17"); sync()
        val duplicate = imported("17")
        provider.update(RawContacts.CONTENT_URI, ContentValues().apply { put(RawContacts.STARRED, 1) }, "_id=?", arrayOf(duplicate.toString()))
        // Reconciliation itself must retain STARRED even without a group mapper.
        store.reconcileImports(listOf(person()), full = true)
        assertEquals(listOf(id), provider.rawIds); assertEquals("1", raw(id, RawContacts.STARRED)); assertTrue(store.contacts().single().dirty)
    }
    @Test fun photoOnlySourceLessContactRemainsEligibleForCreation() = fixture {
        val empty = Person.parse(JSONObject().put("resourceName", "people/fsa_17").put("metadata", JSONObject().put("sources", JSONArray()
            .put(JSONObject().put("type", "CONTACT").put("id", "17").put("etag", "e1")))))
        val id = imported(data = empty)
        provider.insert(Data.CONTENT_URI, ContentValues().apply {
            put(Data.RAW_CONTACT_ID, id); put(Data.MIMETYPE, ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE)
            put(ContactsContract.CommonDataKinds.Photo.PHOTO, byteArrayOf(1, 2, 3))
        })
        sync(); assertEquals(1, api.creates); assertEquals(listOf(id), provider.rawIds)
    }
    @Test fun originalFavoriteDoesNotReturnWhenTheSameImportIsRepeatedAfterAnUnstar() = fixture {
        api.remote[person().resource] = person()
        val id = imported("17")
        provider.update(RawContacts.CONTENT_URI, ContentValues().apply { put(RawContacts.STARRED, 1) }, "_id=?", arrayOf(id.toString()))
        store.reconcileImports(listOf(person()), full = true)
        provider.update(RawContacts.CONTENT_URI, ContentValues().apply { put(RawContacts.STARRED, 0) }, "_id=?", arrayOf(id.toString()))
        val duplicate = imported("17")
        provider.update(RawContacts.CONTENT_URI, ContentValues().apply { put(RawContacts.STARRED, 1) }, "_id=?", arrayOf(duplicate.toString()))
        store.reconcileImports(listOf(person()), full = true)
        assertEquals(listOf(id), provider.rawIds); assertEquals("0", raw(id, RawContacts.STARRED))
    }
    @Test fun differentPhotoOnlyImportsDoNotShareAnEmptyTextIdentity() = fixture {
        val empty = Person.parse(JSONObject().put("resourceName", "people/fsa_17").put("metadata", JSONObject().put("sources", JSONArray()
            .put(JSONObject().put("type", "CONTACT").put("id", "17").put("etag", "e1")))))
        fun photo(bytes: ByteArray): Long = imported(data = empty).also { id ->
            provider.insert(Data.CONTENT_URI, ContentValues().apply {
                put(Data.RAW_CONTACT_ID, id); put(Data.MIMETYPE, ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE)
                put(ContactsContract.CommonDataKinds.Photo.PHOTO, bytes)
            })
        }
        val first = photo(byteArrayOf(1, 2, 3)); sync()
        val second = photo(byteArrayOf(4, 5, 6)); sync()
        assertEquals(2, api.creates); assertEquals(listOf(first, second), provider.rawIds)
        photo(byteArrayOf(1, 2, 3)); sync()
        assertEquals(2, api.creates); assertEquals(listOf(first, second), provider.rawIds)
    }
    @Test fun incompleteImportSnapshotStillAllowsOwnedContactsToConverge() = fixture {
        val original = person(); api.remote[original.resource] = original; sync()
        val owned = store.contacts().single().id
        editPhone(owned, "456")
        api.remote[original.resource] = person(name = "Remote edit", etag = "e2")
        val unowned = imported(data = person("18", name = "New copy"))
        api.remote[person("19").resource] = person("19", name = "New cloud contact")
        api.skipped = 1
        val report = sync()
        assertEquals(1, report.skipped); assertEquals(1, report.uploaded)
        assertEquals(1, api.updates); assertEquals(0, api.creates)
        assertNull(raw(unowned, RawContacts.SYNC4)); assertEquals(listOf(owned, unowned), provider.rawIds)
        assertEquals(store.project(api.remote.getValue(original.resource)), store.contacts().single().fields)
    }
    private fun nativeOrganization(office: String? = null) = ContentValues().apply {
        put(Data.MIMETYPE, Organization.CONTENT_ITEM_TYPE); put(Organization.COMPANY, "Fixture Co")
        put(Organization.TYPE, Organization.TYPE_WORK)
        office?.let { put(Organization.OFFICE_LOCATION, it) }
    }
    private fun organizationPerson() = person().also { it.json.put("organizations", JSONArray()
        .put(JSONObject().put("name", "Fixture Co").put("type", "work"))) }
    private fun firstNativeOfficeImport(source: String?) = fixture {
        val remote = organizationPerson(); api.remote[remote.resource] = remote
        val id = nativeImported(source, nativeOrganization("Floor 4"))
        val report = sync()
        assertEquals("Floor 4", data(id, Organization.CONTENT_ITEM_TYPE, Organization.OFFICE_LOCATION))
        assertNull(raw(id, RawContacts.SYNC4)); assertEquals(1, report.unverifiedImports)
        assertEquals(0, api.creates + api.updates + api.deletes)
        sync()
        assertEquals("Floor 4", data(id, Organization.CONTENT_ITEM_TYPE, Organization.OFFICE_LOCATION))
    }
    @Test fun firstSourceIdImportKeepsNativeOfficeLocationUnowned() = firstNativeOfficeImport("17")
    @Test fun firstSourceLessImportKeepsNativeOfficeLocationUnowned() = firstNativeOfficeImport(null)
    private fun repeatedNativeOfficeImport(source: String?) = fixture {
        val remote = organizationPerson(); api.remote[remote.resource] = remote
        val first = nativeImported(source, nativeOrganization()); sync()
        val second = nativeImported(source, nativeOrganization("Floor 4"))
        val report = sync()
        assertEquals("Floor 4", data(second, Organization.CONTENT_ITEM_TYPE, Organization.OFFICE_LOCATION))
        assertEquals(listOf(first, second), provider.rawIds); assertNull(raw(second, RawContacts.SYNC4))
        assertEquals(1, report.unverifiedImports); assertEquals(0, api.creates + api.updates + api.deletes)
    }
    @Test fun repeatSourceIdImportKeepsUnaccountedNativeOfficeLocation() = repeatedNativeOfficeImport("17")
    @Test fun repeatSourceLessImportKeepsUnaccountedNativeOfficeLocation() = repeatedNativeOfficeImport(null)
    @Test fun nativeMappedRepeatStillAdoptsAndCollapses() {
        for (source in listOf(null, "17")) fixture {
            val remote = organizationPerson(); api.remote[remote.resource] = remote
            val first = nativeImported(source, nativeOrganization()); sync()
            nativeImported(source, nativeOrganization()); sync()
            assertEquals(listOf(first), provider.rawIds); assertEquals(first, store.contacts().single().id)
            assertEquals("Fixture Co", data(first, Organization.CONTENT_ITEM_TYPE, Organization.COMPANY))
            assertEquals(0, api.creates + api.updates + api.deletes)
        }
    }
    @Test fun otherLossySwitchNativeColumnsStayUnownedForReview() {
        fun native(mime: String, fill: ContentValues.() -> Unit) = ContentValues().apply { put(Data.MIMETYPE, mime); fill() }
        val rows = listOf(
            nativeOrganization().apply { put(Organization.PHONETIC_NAME_STYLE, 3) },
            native(StructuredName.CONTENT_ITEM_TYPE) { put(StructuredName.GIVEN_NAME, "Synthetic"); put(StructuredName.FULL_NAME_STYLE, 3) },
            native(StructuredName.CONTENT_ITEM_TYPE) { put(StructuredName.GIVEN_NAME, "Synthetic"); put(StructuredName.PHONETIC_NAME_STYLE, 3) },
            native(StructuredName.CONTENT_ITEM_TYPE) { put(StructuredName.GIVEN_NAME, "Synthetic"); put(StructuredName.DISPLAY_NAME, "Custom display") },
            native(Organization.CONTENT_ITEM_TYPE) { put(Organization.COMPANY, "Fixture Co"); put(Organization.TYPE, Organization.TYPE_CUSTOM); put(Organization.LABEL, "work") },
            native(Nickname.CONTENT_ITEM_TYPE) { put(Nickname.NAME, "Nickname"); put(Nickname.TYPE, Nickname.TYPE_DEFAULT) },
            native(Nickname.CONTENT_ITEM_TYPE) { put(Nickname.NAME, "Nickname"); put(Nickname.LABEL, "Custom nickname") },
            native(Phone.CONTENT_ITEM_TYPE) { put(Phone.NUMBER, "123"); put(Phone.TYPE, Phone.TYPE_CAR) },
            native(Website.CONTENT_ITEM_TYPE) { put(Website.URL, "https://example.invalid"); put(Website.TYPE, 99) },
            native(Email.CONTENT_ITEM_TYPE) { put(Email.ADDRESS, "native@invalid"); put(Email.TYPE, Email.TYPE_HOME); put(Email.LABEL, "Extra label") },
            native(Email.CONTENT_ITEM_TYPE) { put(Email.ADDRESS, "native@invalid"); put(Email.TYPE, Email.TYPE_CUSTOM); put(Email.LABEL, "home") },
            native(Im.CONTENT_ITEM_TYPE) { put(Im.DATA, "Native"); put(Im.PROTOCOL, 42) },
            native(Im.CONTENT_ITEM_TYPE) { put(Im.DATA, "Native"); put(Im.PROTOCOL, Im.PROTOCOL_AIM); put(Im.CUSTOM_PROTOCOL, "Extra protocol") },
            native(Event.CONTENT_ITEM_TYPE) { put(Event.START_DATE, "2000-01-01"); put(Event.TYPE, Event.TYPE_BIRTHDAY); put(Event.LABEL, "Extra label") },
            nativeOrganization().apply { put(Data.DATA14, 1.5) },
            nativeOrganization().apply { put(Data.DATA15, byteArrayOf(1, 2, 3)) }
        )
        for ((index, row) in rows.withIndex()) fixture {
            val remote = person(); api.remote[remote.resource] = remote
            val id = nativeImported("17", row)
            val report = sync()
            assertNull("native row $index must remain unowned", raw(id, RawContacts.SYNC4))
            assertEquals(1, report.unverifiedImports); assertTrue(id in provider.rawIds)
            assertEquals(0, api.creates + api.updates + api.deletes)
        }
    }
    @Test fun nativeRoundTripKeepsMeaningfulZeroesAndSeparatePhotoGroupColumns() {
        val aim = ContentValues().apply {
            put(Data.MIMETYPE, Im.CONTENT_ITEM_TYPE); put(Im.DATA, "Native"); put(Im.TYPE, Im.TYPE_WORK); put(Im.PROTOCOL, Im.PROTOCOL_AIM)
        }
        assertTrue(ContactFieldMapper.losslessImport(aim)) // AIM=0 is a real protocol, not an absent value.
        val custom = ContentValues().apply {
            put(Data.MIMETYPE, Email.CONTENT_ITEM_TYPE); put(Email.ADDRESS, "native@invalid")
            put(Email.TYPE, Email.TYPE_CUSTOM); put(Email.LABEL, "Special")
        }
        assertTrue(ContactFieldMapper.losslessImport(custom))
        custom.put(Email.LABEL, "home")
        assertFalse(ContactFieldMapper.losslessImport(custom)) // TYPE_CUSTOM=0 must not normalize to TYPE_HOME.
        val phone = ContentValues().apply {
            put(Data.MIMETYPE, Phone.CONTENT_ITEM_TYPE); put(Phone.NUMBER, "+14155550123")
            put(Phone.NORMALIZED_NUMBER, "+14155550123"); put(Phone.TYPE, Phone.TYPE_MOBILE)
            put(Data.IS_PRIMARY, 1); put(Data.IS_SUPER_PRIMARY, 0); put(Data.IS_READ_ONLY, 0)
        }
        assertTrue(ContactFieldMapper.losslessImport(phone))
        for ((mime, column, value) in listOf(
            Triple(ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE, Data.DATA15, byteArrayOf(1, 2, 3)),
            Triple(ContactsContract.CommonDataKinds.GroupMembership.CONTENT_ITEM_TYPE, Data.DATA1, 7L)
        )) {
            val row = ContentValues().apply {
                put(Data.MIMETYPE, mime)
                if (value is ByteArray) put(column, value) else put(column, value as Long)
            }
            assertTrue(ContactFieldMapper.losslessImport(row))
            row.put(Data.DATA2, "Unaccounted value")
            assertFalse(ContactFieldMapper.losslessImport(row))
        }
    }
    @Test fun providerGeneratedNameSourceLessImportUploadsAndRepeatsWithoutDuplicates() = fixture {
        val first = nativeImported(null)
        assertEquals(1, sync().uploaded)
        assertEquals(first, store.contacts().single().id); assertEquals(1, api.creates)
        nativeImported(null); sync(); sync()
        assertEquals(listOf(first), provider.rawIds); assertEquals(1, api.creates); assertEquals(0, api.updates)
    }
    @Test fun providerGeneratedNameGoogleImportAdoptsBeforeDownloadAndRepeats() = fixture {
        val remote = person(); api.remote[remote.resource] = remote
        val first = nativeImported("17")
        assertEquals(0, sync().unverifiedImports)
        assertEquals(first, store.contacts().single().id); assertEquals(remote.resource, store.contacts().single().resource)
        nativeImported("17"); sync(); sync()
        assertEquals(listOf(first), provider.rawIds); assertEquals(0, api.creates + api.updates)
    }
    @Test fun providerCompletionReceivesOnlyReconstructedInputsAndDoesNotChangeRows() = fixture {
        nativeImported("17")
        val before = provider.rawIds.associateWith { raw(it, RawContacts.VERSION) }
        assertTrue(store.hasImportCandidates())
        assertTrue(provider.nameInputs.isNotEmpty())
        for (input in provider.nameInputs) {
            assertEquals(mapOf(StructuredName.GIVEN_NAME to "Synthetic"), input)
        }
        assertEquals(before, provider.rawIds.associateWith { raw(it, RawContacts.VERSION) })
    }
    @Test fun providerGeneratedPhoneticStylesAdoptAndDifferentNameValuesRemainForReview() = fixture {
        val native = ContentValues().apply {
            put(Data.MIMETYPE, StructuredName.CONTENT_ITEM_TYPE); put(StructuredName.GIVEN_NAME, "太郎"); put(StructuredName.FAMILY_NAME, "山田")
            put(StructuredName.PHONETIC_GIVEN_NAME, "タロウ"); put(StructuredName.PHONETIC_FAMILY_NAME, "ヤマダ")
            put(StructuredName.DISPLAY_NAME, "山田 太郎"); put(StructuredName.FULL_NAME_STYLE, 4); put(StructuredName.PHONETIC_NAME_STYLE, 4)
        }
        // Literal lineage-23.0 name completion for these mapped components.
        provider.completeNameResponse = { input ->
            assertEquals("太郎", input[StructuredName.GIVEN_NAME]); assertEquals("山田", input[StructuredName.FAMILY_NAME])
            assertFalse(input.containsKey(StructuredName.DISPLAY_NAME)); assertFalse(input.containsKey(Data.DATA10))
            ContentValues(native)
        }
        val remote = person().also { it.json.put("names", JSONArray().put(JSONObject().put("givenName", "太郎").put("familyName", "山田")
            .put("phoneticGivenName", "タロウ").put("phoneticFamilyName", "ヤマダ"))) }
        api.remote[remote.resource] = remote
        fun insert(name: ContentValues): Long = provider.addRaw(account, "17").also { id ->
            provider.insert(Data.CONTENT_URI, ContentValues(name).apply { put(Data.RAW_CONTACT_ID, id) })
            provider.insert(Data.CONTENT_URI, ContentValues().apply {
                put(Data.RAW_CONTACT_ID, id); put(Data.MIMETYPE, Phone.CONTENT_ITEM_TYPE); put(Phone.NUMBER, "123"); put(Phone.TYPE, Phone.TYPE_MOBILE)
            })
        }
        val first = insert(native); sync(); insert(native); sync()
        assertEquals(listOf(first), provider.rawIds); assertEquals(first, store.contacts().single().id)
        for (different in listOf(
            ContentValues(native).apply { put(StructuredName.DISPLAY_NAME, "Preferred name") },
            ContentValues(native).apply { put(StructuredName.FULL_NAME_STYLE, 3) },
            ContentValues(native).apply { put(StructuredName.PHONETIC_NAME_STYLE, 3) }
        )) {
            val id = insert(different)
            assertTrue(sync().unverifiedImports > 0)
            assertNull(raw(id, RawContacts.SYNC4))
            assertEquals(different.getAsString(StructuredName.DISPLAY_NAME), data(id, StructuredName.CONTENT_ITEM_TYPE, StructuredName.DISPLAY_NAME))
        }
        assertEquals(0, api.creates + api.updates)
    }
    @Test fun earlierReviewCacheCannotStrandNowRepresentableNativeNames() = fixture {
        val id = nativeImported(null)
        val previousKey = "${account.type}:${account.name}:importChecks:${PrivatePeopleApi.OWNER}"
        RuntimeEnvironment.getApplication().getSharedPreferences("contacts-sync", 0).edit()
            .putString(previousKey, JSONObject().put(id.toString(), raw(id, RawContacts.VERSION)!!.toLong()).toString()).commit()
        store.checkpoint("old-cursor")
        sync()
        assertEquals(listOf<String?>(null), api.listTokens); assertEquals(1, api.creates); assertEquals(id, store.contacts().single().id)
    }
    @Test fun unavailableCompletionHoldsDataAndCanRecoverWithoutANativeEdit() = fixture {
        val id = nativeImported(null)
        provider.completeNameAvailable = false
        assertEquals(1, sync().unverifiedImports); assertNull(raw(id, RawContacts.SYNC4))
        assertEquals("Synthetic", data(id, StructuredName.CONTENT_ITEM_TYPE, StructuredName.DISPLAY_NAME))
        val version = raw(id, RawContacts.VERSION)
        provider.completeNameAvailable = true
        assertEquals(version, raw(id, RawContacts.VERSION)); sync()
        assertEquals(1, api.creates); assertEquals(listOf(id), provider.rawIds)
        assertEquals(listOf<String?>(null, null), api.listTokens)
    }
    @Test fun providerDerivedNormalizedNumbersNeverHoldABareNationalNumber() = fixture {
        // ContactsProvider derives data4 from the number and the phone's country, or a transfer keeps the old phone's:
        // either way the owner entered only the number, and Google rebuilds the rest.
        val number = ContentValues().apply {
            put(Data.MIMETYPE, Phone.CONTENT_ITEM_TYPE); put(Phone.NUMBER, "0491 570 156"); put(Phone.TYPE, Phone.TYPE_MOBILE)
            put(Phone.NORMALIZED_NUMBER, "+61491570156")
        }
        val first = nativeImported(null, number)
        assertEquals(0, sync().unverifiedImports); assertEquals(1, api.creates); assertEquals(PrivatePeopleApi.OWNER, raw(first, RawContacts.SYNC4))
        // A copy made where the same number normalizes differently (or not at all) is the same contact.
        nativeImported(null, ContentValues(number).apply { put(Phone.NORMALIZED_NUMBER, "+44491570156") }); sync()
        nativeImported(null, ContentValues(number).apply { remove(Phone.NORMALIZED_NUMBER) }); sync()
        assertEquals(1, api.creates); assertEquals(listOf(first), provider.rawIds)
    }
    @Test fun providerPhotoFileReferencesDoNotBlockContentVerifiedImports() = fixture {
        fun photo(file: Long) = ContentValues().apply {
            put(Data.MIMETYPE, ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE)
            put(ContactsContract.CommonDataKinds.Photo.PHOTO_FILE_ID, file)
            put(ContactsContract.CommonDataKinds.Photo.PHOTO, byteArrayOf(1, 2, 3))
        }
        val first = nativeImported(null, photo(7)); sync()
        nativeImported(null, photo(8)); sync()
        assertEquals(1, api.creates); assertEquals(listOf(first), provider.rawIds)
    }

    @Test fun websiteHomepageAndFtpTypesRoundTripAndCollapse() = fixture {
        val remote = person().also {
            it.json.put("urls", JSONArray()
                .put(JSONObject().put("value", "https://example.invalid").put("type", "homePage"))
                .put(JSONObject().put("value", "ftp://files.example.invalid").put("type", "ftp")))
        }
        api.remote[remote.resource] = remote
        sync()
        val keeper = store.contacts().single().id
        val copied = nativeImported(null, ContentValues().apply {
            put(Data.MIMETYPE, Website.CONTENT_ITEM_TYPE)
            put(Website.URL, "https://example.invalid"); put(Website.TYPE, Website.TYPE_HOMEPAGE)
        })
        provider.insert(Data.CONTENT_URI, ContentValues().apply {
            put(Data.RAW_CONTACT_ID, copied); put(Data.MIMETYPE, Website.CONTENT_ITEM_TYPE)
            put(Website.URL, "ftp://files.example.invalid"); put(Website.TYPE, Website.TYPE_FTP)
        })
        val report = sync()
        assertEquals(0, report.unverifiedImports)
        assertEquals(listOf(keeper), provider.rawIds)
        assertEquals(0, api.creates + api.updates)
        // Fresh download also stores native TYPE_HOMEPAGE (1) and TYPE_FTP (6).
        val types = provider.query(Data.CONTENT_URI, arrayOf(Website.TYPE),
            "${Data.RAW_CONTACT_ID}=? AND ${Data.MIMETYPE}=?", arrayOf(keeper.toString(), Website.CONTENT_ITEM_TYPE), "${Website.TYPE} ASC").use { c ->
            buildList { while (c.moveToNext()) add(c.getInt(0)) }
        }
        assertEquals(listOf(Website.TYPE_HOMEPAGE, Website.TYPE_FTP), types)
    }

    @Test fun untypedCustomOrganizationAndPrimaryNameFlagsAdoptAndCollapse() = fixture {
        val remote = person().also {
            it.json.put("organizations", JSONArray().put(JSONObject().put("name", "Acme").put("type", "other")))
        }
        api.remote[remote.resource] = remote
        sync()
        val keeper = store.contacts().single().id
        val copied = provider.addRaw(account, null)
        provider.insert(Data.CONTENT_URI, ContentValues().apply {
            put(Data.RAW_CONTACT_ID, copied); put(Data.MIMETYPE, StructuredName.CONTENT_ITEM_TYPE)
            put(StructuredName.GIVEN_NAME, "Synthetic"); put(StructuredName.DISPLAY_NAME, "Synthetic")
            put(StructuredName.FULL_NAME_STYLE, 1); put(StructuredName.PHONETIC_NAME_STYLE, 0)
            put(Data.IS_PRIMARY, 1); put(Data.IS_SUPER_PRIMARY, 1)
        })
        provider.insert(Data.CONTENT_URI, ContentValues().apply {
            put(Data.RAW_CONTACT_ID, copied); put(Data.MIMETYPE, Phone.CONTENT_ITEM_TYPE)
            put(Phone.NUMBER, "123"); put(Phone.TYPE, Phone.TYPE_MOBILE)
        })
        provider.insert(Data.CONTENT_URI, ContentValues().apply {
            put(Data.RAW_CONTACT_ID, copied); put(Data.MIMETYPE, Organization.CONTENT_ITEM_TYPE)
            put(Organization.COMPANY, "Acme"); put(Organization.TYPE, Organization.TYPE_CUSTOM)
        })
        val report = sync()
        assertEquals(0, report.unverifiedImports)
        assertEquals(listOf(keeper), provider.rawIds)
        assertEquals(0, api.creates + api.updates)

        // Note IS_PRIMARY / IS_SUPER_PRIMARY, Nickname IS_SUPER_PRIMARY, and untyped Event TYPE_CUSTOM=0 pass losslessImport.
        val note = ContentValues().apply {
            put(Data.MIMETYPE, ContactsContract.CommonDataKinds.Note.CONTENT_ITEM_TYPE)
            put(ContactsContract.CommonDataKinds.Note.NOTE, "Memo")
            put(Data.IS_PRIMARY, 1); put(Data.IS_SUPER_PRIMARY, 1)
        }
        assertTrue(ContactFieldMapper.losslessImport(note))
        val nickname = ContentValues().apply {
            put(Data.MIMETYPE, Nickname.CONTENT_ITEM_TYPE)
            put(Nickname.NAME, "Alias"); put(Data.IS_PRIMARY, 1); put(Data.IS_SUPER_PRIMARY, 1)
        }
        assertTrue(ContactFieldMapper.losslessImport(nickname))
        val event = ContentValues().apply {
            put(Data.MIMETYPE, Event.CONTENT_ITEM_TYPE)
            put(Event.START_DATE, "2020-05-01"); put(Event.TYPE, Event.TYPE_CUSTOM)
        }
        assertTrue(ContactFieldMapper.losslessImport(event))
    }

    @Test fun aggregateDefaultPhoneSuperPrimaryRemainsProtected() = fixture {
        val remote = person().also {
            it.json.put("phoneNumbers", JSONArray()
                .put(JSONObject().put("value", "123").put("type", "mobile"))
                .put(JSONObject().put("value", "456").put("type", "work").put("metadata", JSONObject().put("sourcePrimary", true))))
        }
        api.remote[remote.resource] = remote
        val id = nativeImported(null, ContentValues().apply {
            put(Data.MIMETYPE, Phone.CONTENT_ITEM_TYPE)
            put(Phone.NUMBER, "456"); put(Phone.TYPE, Phone.TYPE_WORK)
            put(Data.IS_PRIMARY, 1); put(Data.IS_SUPER_PRIMARY, 1)
        })
        val report = sync()
        assertEquals(1, report.unverifiedImports)
        assertNull(raw(id, RawContacts.SYNC4))
        assertEquals(0, api.creates + api.updates)
    }

    @Test fun existingCustomHomePageAndFtpWebsiteRowsStayCleanOnUpgrade() = fixture {
        val remote = person().also {
            it.json.put("urls", JSONArray()
                .put(JSONObject().put("value", "https://example.invalid").put("type", "homePage"))
                .put(JSONObject().put("value", "ftp://files.example.invalid").put("type", "ftp")))
        }
        api.remote[remote.resource] = remote
        sync()
        val keeper = store.contacts().single().id
        // Rewrite the synced website rows to the pre-fix representation (TYPE_CUSTOM=0 with labels "homePage"/"ftp")
        // while keeping the existing sync2 baseline untouched.
        val syncDataUri = Data.CONTENT_URI.buildUpon().appendQueryParameter(ContactsContract.CALLER_IS_SYNCADAPTER, "true").build()
        provider.delete(syncDataUri, "${Data.RAW_CONTACT_ID}=? AND ${Data.MIMETYPE}=?", arrayOf(keeper.toString(), Website.CONTENT_ITEM_TYPE))
        provider.insert(syncDataUri, ContentValues().apply {
            put(Data.RAW_CONTACT_ID, keeper); put(Data.MIMETYPE, Website.CONTENT_ITEM_TYPE)
            put(Website.URL, "https://example.invalid"); put(Website.TYPE, Website.TYPE_CUSTOM); put(Website.LABEL, "homePage")
        })
        provider.insert(syncDataUri, ContentValues().apply {
            put(Data.RAW_CONTACT_ID, keeper); put(Data.MIMETYPE, Website.CONTENT_ITEM_TYPE)
            put(Website.URL, "ftp://files.example.invalid"); put(Website.TYPE, Website.TYPE_CUSTOM); put(Website.LABEL, "ftp")
        })
        val clean = sync()
        assertEquals(0, clean.uploaded + clean.conflicts + clean.uncertain + clean.skipped + clean.unverifiedImports)
        assertEquals(0, api.updates + api.creates)
        assertFalse(store.contacts().single().dirty)

        // A subsequent remote update rewrites them cleanly to native TYPE_HOMEPAGE and TYPE_FTP.
        api.remote[remote.resource] = Person.parse(JSONObject(remote.json.toString()).apply {
            getJSONObject("metadata").getJSONArray("sources").getJSONObject(0).put("etag", "e2")
        })
        sync()
        val types = provider.query(Data.CONTENT_URI, arrayOf(Website.TYPE),
            "${Data.RAW_CONTACT_ID}=? AND ${Data.MIMETYPE}=?", arrayOf(keeper.toString(), Website.CONTENT_ITEM_TYPE), "${Website.TYPE} ASC").use { c ->
            buildList { while (c.moveToNext()) add(c.getInt(0)) }
        }
        assertEquals(listOf(Website.TYPE_HOMEPAGE, Website.TYPE_FTP), types)
    }

    @Test fun collapseImportCopiesMissingPhotoOntoKeeperAndUploadsIt() = fixture {
        val remote = person(); api.remote[remote.resource] = remote
        sync()
        val keeper = store.contacts().single().id
        assertFalse(store.contacts().single().hasPhoto)

        val photoBytes = byteArrayOf(10, 20, 30, 40)
        val copied = nativeImported(null, ContentValues().apply {
            put(Data.MIMETYPE, ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE)
            put(ContactsContract.CommonDataKinds.Photo.PHOTO, photoBytes)
        })
        val report = sync()
        assertEquals(0, report.unverifiedImports)
        assertEquals(listOf(keeper), provider.rawIds)
        assertEquals(0, api.creates + api.updates)
        assertTrue(store.contacts().single().hasPhoto)
        assertTrue(store.contacts().single().dirty)

        // Next phase (PhotosSync) uploads the adopted photo onto the existing Google contact and clears dirty.
        val uploadedPhotos = mutableListOf<Pair<String, ByteArray?>>()
        val photosApi = object : PhotosApi {
            override fun readPhoto(url: String): ByteArray = uploadedPhotos.last().second!!
            override fun writePhoto(resource: String, bytes: ByteArray?): Person {
                uploadedPhotos.add(resource to bytes)
                val updated = JSONObject(api.remote.getValue(resource).json.toString())
                if (bytes != null) {
                    val rev = ContactPhotos.hash(bytes)
                    updated.put("photos", JSONArray().put(JSONObject()
                        .put("url", "fsa2-photo:17:$rev")
                        .put("metadata", JSONObject().put("source", JSONObject().put("type", "CONTACT")))))
                } else updated.remove("photos")
                return Person.parse(updated).also { api.remote[resource] = it }
            }
        }
        val photoReport = PhotosSync(api, photosApi, store) { prefs.mode }.sync()
        assertEquals(1, photoReport.uploaded)
        assertEquals(0, photoReport.conflicts + photoReport.uncertain + photoReport.skipped)
        assertEquals(1, uploadedPhotos.size)
        assertEquals(remote.resource, uploadedPhotos.single().first)
        assertArrayEquals(photoBytes, uploadedPhotos.single().second)
        assertFalse(store.contacts().single().dirty)

        // Google re-encodes uploads, so a later copy of this contact never carries the photo bytes Google serves. The clean
        // Google contact's photo wins: the copy is removed and the keeper's photo is neither replaced nor uploaded again.
        val keptPhoto = store.photoContacts().single().token
        nativeImported(null, ContentValues().apply {
            put(Data.MIMETYPE, ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE)
            put(ContactsContract.CommonDataKinds.Photo.PHOTO, byteArrayOf(99, 98, 97))
        })
        assertEquals(0, sync().unverifiedImports)
        assertEquals(listOf(keeper), provider.rawIds)
        assertEquals(keptPhoto, store.photoContacts().single().token); assertFalse(store.contacts().single().dirty)
        assertEquals(1, uploadedPhotos.size)

        // Delete keeper's photo locally and sync the deletion to Google.
        // Repeating the original copied import must not resurrect a photo the owner deleted.
        provider.delete(Data.CONTENT_URI, "${Data.RAW_CONTACT_ID}=? AND ${Data.MIMETYPE}=?",
            arrayOf(keeper.toString(), ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE))
        assertEquals(1, PhotosSync(api, photosApi, store) { prefs.mode }.sync().uploaded)
        assertFalse(store.contacts().single().hasPhoto)

        nativeImported(null, ContentValues().apply {
            put(Data.MIMETYPE, ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE)
            put(ContactsContract.CommonDataKinds.Photo.PHOTO, photoBytes)
        })
        assertEquals(0, sync().unverifiedImports)
        assertEquals(listOf(keeper), provider.rawIds)
        assertFalse(store.contacts().single().hasPhoto)

        // Even a different copied photo (not in _imports) must not auto-resurrect over a confirmed photo deletion.
        val otherAfterDelete = nativeImported(null, ContentValues().apply {
            put(Data.MIMETYPE, ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE)
            put(ContactsContract.CommonDataKinds.Photo.PHOTO, byteArrayOf(55, 66, 77))
        })
        assertEquals(1, sync().unverifiedImports)
        assertEquals(listOf(keeper, otherAfterDelete), provider.rawIds)
        assertFalse(store.contacts().single().hasPhoto)
    }

    @Test fun collapseImportRollsBackWhenPhotoInsertFailsSilentlyOrDropsDisplayPhoto() {
        // Silent insert failure (ContactsProvider2 DataRowHandlerForPhoto returning ID 0 without throwing).
        fixture {
            val remote = person(); api.remote[remote.resource] = remote
            sync()
            val keeper = store.contacts().single().id
            val copied = nativeImported(null, ContentValues().apply {
                put(Data.MIMETYPE, ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE)
                put(ContactsContract.CommonDataKinds.Photo.PHOTO, byteArrayOf(1, 2, 3))
            })
            provider.dropPhotoInsert = true
            val report = sync()
            assertEquals(1, report.unverifiedImports)
            assertEquals(listOf(keeper, copied), provider.rawIds)
            assertNull(raw(copied, RawContacts.SYNC4))
            assertFalse(store.contacts().single().hasPhoto)
        }
        // Thumbnail-only insert when candidate had a display photo (PHOTO_FILE_ID > 0).
        fixture {
            val remote = person(); api.remote[remote.resource] = remote
            sync()
            val keeper = store.contacts().single().id
            val copied = nativeImported(null, ContentValues().apply {
                put(Data.MIMETYPE, ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE)
                put(ContactsContract.CommonDataKinds.Photo.PHOTO, byteArrayOf(1, 2, 3))
                put(ContactsContract.CommonDataKinds.Photo.PHOTO_FILE_ID, 7L)
            })
            // ImportContactsProvider inserts data15 only without setting data14 (simulating display photo write failure).
            val report = sync()
            assertEquals(1, report.unverifiedImports)
            assertEquals(listOf(keeper, copied), provider.rawIds)
            assertNull(raw(copied, RawContacts.SYNC4))
            assertFalse(store.contacts().single().hasPhoto)
        }
    }

    @Test fun collapseImportRejectsDeletedKeeperAndPreservesLiveCandidate() = fixture {
        val remote = person(); api.remote[remote.resource] = remote
        sync()
        val keeper = store.contacts().single().id
        // Owner deletes keeper locally (pending tombstone) while a live photo-bearing copy arrives.
        provider.delete(RawContacts.CONTENT_URI, "_id=?", arrayOf(keeper.toString()))
        val copied = nativeImported(null, ContentValues().apply {
            put(Data.MIMETYPE, ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE)
            put(ContactsContract.CommonDataKinds.Photo.PHOTO, byteArrayOf(1, 2, 3))
        })
        val report = sync()
        assertEquals(1, report.unverifiedImports)
        assertEquals(1, api.deletes)
        // Live candidate survived keeper's deletion untouched.
        assertEquals(listOf(copied), provider.rawIds)
        assertNull(raw(copied, RawContacts.SYNC4))
    }

    @Test fun collapseImportDoesNotCopyPhotoOverNewCloudPhotoInCurrentSnapshot() = fixture {
        val remote = person(); api.remote[remote.resource] = remote
        sync() // Keeper has _photoRemote=null cached.
        val keeper = store.contacts().single().id
        // A photo is added in Google Contacts before the next sync runs.
        val cloudPhoto = "fsa2-photo:17:${ContactPhotos.hash(byteArrayOf(9, 9, 9))}"
        api.remote[remote.resource] = Person.parse(JSONObject(remote.json.toString()).apply {
            getJSONObject("metadata").getJSONArray("sources").getJSONObject(0).put("etag", "e2")
            put("photos", JSONArray().put(JSONObject().put("url", cloudPhoto)
                .put("metadata", JSONObject().put("source", JSONObject().put("type", "CONTACT")))))
        })
        val copied = nativeImported(null, ContentValues().apply {
            put(Data.MIMETYPE, ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE)
            put(ContactsContract.CommonDataKinds.Photo.PHOTO, byteArrayOf(1, 2, 3))
        })
        val report = sync()
        assertEquals(1, report.unverifiedImports)
        assertEquals(listOf(keeper, copied), provider.rawIds)
        assertNull(raw(copied, RawContacts.SYNC4))
        assertFalse(store.contacts().single().hasPhoto)
    }

    @Test fun downloadOnlyPhotoHoldRecoversWhenSwitchingToTwoWayWithValidCursor() = fixture(SyncMode.DOWNLOAD) {
        val remote = person(); api.remote[remote.resource] = remote
        sync()
        val keeper = store.contacts().single().id
        val copied = nativeImported(null, ContentValues().apply {
            put(Data.MIMETYPE, ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE)
            put(ContactsContract.CommonDataKinds.Photo.PHOTO, byteArrayOf(1, 2, 3))
        })
        // Held in DOWNLOAD mode, leaving valid checkpoint and cached DOWNLOAD-mode check.
        assertEquals(1, sync().unverifiedImports)
        assertEquals("cursor", store.checkpoint())
        assertEquals(listOf(keeper, copied), provider.rawIds)

        // Switching to TWO_WAY without clearing checkpoint must immediately re-check and copy the photo.
        api.listTokens.clear()
        prefs.configure(SyncMode.TWO_WAY, 0, requestImmediate = false)
        val report = sync()
        assertEquals(0, report.unverifiedImports)
        assertEquals(listOf<String?>(null), api.listTokens)
        assertEquals(listOf(keeper), provider.rawIds)
        assertTrue(store.contacts().single().hasPhoto)
    }

    @Test fun collapseImportDoesNotCopyPhotoInDownloadOnlyModeOrOverDeletedRemotePhoto() {
        fixture(SyncMode.DOWNLOAD) {
            val remote = person(); api.remote[remote.resource] = remote
            sync()
            val keeper = store.contacts().single().id
            val copied = nativeImported(null, ContentValues().apply {
                put(Data.MIMETYPE, ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE)
                put(ContactsContract.CommonDataKinds.Photo.PHOTO, byteArrayOf(1, 2, 3))
            })
            assertEquals(1, sync().unverifiedImports)
            assertEquals(listOf(keeper, copied), provider.rawIds)
            assertFalse(store.contacts().single().hasPhoto)
        }
        fixture(SyncMode.TWO_WAY) {
            val remotePhoto = "fsa2-photo:17:${ContactPhotos.hash(byteArrayOf(7, 7, 7))}"
            val remote = person().also {
                it.json.put("photos", JSONArray().put(JSONObject().put("url", remotePhoto)
                    .put("metadata", JSONObject().put("source", JSONObject().put("type", "CONTACT")))))
            }
            api.remote[remote.resource] = remote
            sync() // Metadata downloaded (_photoRemote set), photo not yet installed locally.
            val keeper = store.contacts().single().id
            assertFalse(store.contacts().single().hasPhoto)
            val copied = nativeImported(null, ContentValues().apply {
                put(Data.MIMETYPE, ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE)
                put(ContactsContract.CommonDataKinds.Photo.PHOTO, byteArrayOf(1, 2, 3))
            })
            assertEquals(1, sync().unverifiedImports)
            assertEquals(listOf(keeper, copied), provider.rawIds)
            assertFalse(store.contacts().single().hasPhoto)
        }
    }

    @Test fun providerV2ReviewCacheInvalidatesForPhotoDuplicateRecovery() = fixture {
        val remote = person(); api.remote[remote.resource] = remote
        sync()
        val keeper = store.contacts().single().id
        val copied = nativeImported(null, ContentValues().apply {
            put(Data.MIMETYPE, ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE)
            put(ContactsContract.CommonDataKinds.Photo.PHOTO, byteArrayOf(5, 6, 7))
        })
        // Simulate an already-cached positive check from provider-v2 (as on phones upgraded after import_review).
        val v2Key = "${account.type}:${account.name}:importChecks:provider-v2:${PrivatePeopleApi.OWNER}"
        RuntimeEnvironment.getApplication().getSharedPreferences("contacts-sync", 0).edit()
            .putString(v2Key, JSONObject().put(copied.toString(), raw(copied, RawContacts.VERSION)!!.toLong()).toString()).commit()
        store.checkpoint("old-cursor")
        api.listTokens.clear()

        val report = sync()
        assertEquals(0, report.unverifiedImports)
        assertEquals(listOf<String?>(null), api.listTokens)
        assertEquals(listOf(keeper), provider.rawIds)
        assertTrue(store.contacts().single().hasPhoto)
    }

    @Test fun collapseImportChecksKeeperRemoteWhenCloudEditsTextAndAddsPhotoTogether() = fixture {
        val remote = person(); api.remote[remote.resource] = remote
        sync() // Keeper caches _photoRemote=null and old phone "123".
        val keeper = store.contacts().single().id
        // Google changes BOTH phone ("123" -> "999") AND adds a photo in the same snapshot.
        val cloudPhoto = "fsa2-photo:17:${ContactPhotos.hash(byteArrayOf(8, 8, 8))}"
        api.remote[remote.resource] = Person.parse(JSONObject(person(phone = "999", etag = "e2").json.toString()).apply {
            put("photos", JSONArray().put(JSONObject().put("url", cloudPhoto)
                .put("metadata", JSONObject().put("source", JSONObject().put("type", "CONTACT")))))
        })
        // Source-less copy still has the old phone ("123") + a photo -> misses remoteByFields, matches local keeper.
        val copied = nativeImported(null, ContentValues().apply {
            put(Data.MIMETYPE, ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE)
            put(ContactsContract.CommonDataKinds.Photo.PHOTO, byteArrayOf(1, 2, 3))
        })
        val report = sync()
        assertEquals(1, report.unverifiedImports)
        assertEquals(listOf(keeper, copied), provider.rawIds)
        assertNull(raw(copied, RawContacts.SYNC4))
        assertFalse(store.contacts().single().hasPhoto)
    }

    @Test fun preUpgradeDeletedPhotoBaselineDoesNotResurrectOnNewCopiedPhoto() = fixture {
        val remote = person(); api.remote[remote.resource] = remote
        sync()
        val keeper = store.contacts().single().id
        // Simulate a pre-upgrade confirmed photo deletion: _photo={token:"none", remote:null} with NO _photoDeleted key.
        val legacyState = JSONObject(raw(keeper, RawContacts.SYNC2)!!).apply {
            put("_photo", JSONObject().put("token", ContactPhotos.NONE).put("remote", JSONObject.NULL)
                .put("revision", "old-rev").put("hash", JSONObject.NULL))
            remove("_photoDeleted")
        }
        val syncRawUri = RawContacts.CONTENT_URI.buildUpon().appendQueryParameter(ContactsContract.CALLER_IS_SYNCADAPTER, "true").build()
        provider.update(syncRawUri, ContentValues().apply { put(RawContacts.SYNC2, legacyState.toString()) }, "_id=?", arrayOf(keeper.toString()))

        val copied = nativeImported(null, ContentValues().apply {
            put(Data.MIMETYPE, ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE)
            put(ContactsContract.CommonDataKinds.Photo.PHOTO, byteArrayOf(4, 5, 6))
        })
        val report = sync()
        assertEquals(1, report.unverifiedImports)
        assertEquals(listOf(keeper, copied), provider.rawIds)
        assertFalse(store.contacts().single().hasPhoto)
    }

    @Test fun multipleStructuredNamesWithPrimarySelectionStayUnowned() = fixture {
        val remote = person().also {
            it.json.put("names", JSONArray()
                .put(JSONObject().put("givenName", "Synthetic"))
                .put(JSONObject().put("givenName", "Alt")))
        }
        api.remote[remote.resource] = remote
        sync()
        val keeper = store.contacts().single().id
        // Two StructuredName rows on one raw contact with IS_PRIMARY=1 choosing display name must remain unowned.
        val copied = nativeImported(null, ContentValues().apply {
            put(Data.MIMETYPE, StructuredName.CONTENT_ITEM_TYPE)
            put(StructuredName.GIVEN_NAME, "Alt"); put(StructuredName.DISPLAY_NAME, "Alt")
            put(StructuredName.FULL_NAME_STYLE, 1); put(StructuredName.PHONETIC_NAME_STYLE, 0)
            put(Data.IS_PRIMARY, 1); put(Data.IS_SUPER_PRIMARY, 1)
        })
        val report = sync()
        assertEquals(1, report.unverifiedImports)
        assertEquals(listOf(keeper, copied), provider.rawIds)
        assertNull(raw(copied, RawContacts.SYNC4))
    }

    @Test fun cloudPhotoRemovedBeforePhotoPassStillBlocksCopiedPhotoResurrection() = fixture {
        val cloudPhoto = "fsa2-photo:17:${ContactPhotos.hash(byteArrayOf(7, 7, 7))}"
        val withPhoto = Person.parse(JSONObject(person(etag = "e1").json.toString()).apply {
            put("photos", JSONArray().put(JSONObject().put("url", cloudPhoto)
                .put("metadata", JSONObject().put("source", JSONObject().put("type", "CONTACT")))))
        })
        api.remote[withPhoto.resource] = withPhoto
        sync() // Metadata records _photoRemote, photo pass never runs.
        // Google deletes the cloud photo before PhotosSync ever installed it; next metadata pull clears _photoRemote.
        api.remote[withPhoto.resource] = person(etag = "e2")
        sync()
        val keeper = store.contacts().single().id
        assertFalse(store.contacts().single().hasPhoto)

        val copied = nativeImported(null, ContentValues().apply {
            put(Data.MIMETYPE, ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE)
            put(ContactsContract.CommonDataKinds.Photo.PHOTO, byteArrayOf(1, 2, 3))
        })
        val report = sync()
        assertEquals(1, report.unverifiedImports)
        assertEquals(listOf(keeper, copied), provider.rawIds)
        assertFalse(store.contacts().single().hasPhoto)
    }

    @Test fun staleListWithoutPhotoVerifiesDirectReadBeforeCopyingPhoto() = fixture {
        val remote = person(); api.remote[remote.resource] = remote
        sync()
        val keeper = store.contacts().single().id
        val copied = nativeImported(null, ContentValues().apply {
            put(Data.MIMETYPE, ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE)
            put(ContactsContract.CommonDataKinds.Photo.PHOTO, byteArrayOf(1, 2, 3))
        })
        // List snapshot still lags without a photo, while direct read already sees a cloud photo.
        val cloudPhoto = "fsa2-photo:17:${ContactPhotos.hash(byteArrayOf(9, 9, 9))}"
        val freshWithPhoto = Person.parse(JSONObject(person(etag = "e2").json.toString()).apply {
            put("photos", JSONArray().put(JSONObject().put("url", cloudPhoto)
                .put("metadata", JSONObject().put("source", JSONObject().put("type", "CONTACT")))))
        })
        api.directGet = { res -> if (res == remote.resource) freshWithPhoto else api.remote[res] }

        val report = sync()
        assertEquals(1, report.unverifiedImports)
        assertEquals(listOf(keeper, copied), provider.rawIds)
        assertNull(raw(copied, RawContacts.SYNC4))
        assertFalse(store.contacts().single().hasPhoto)
    }

    private val photoMime = ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE
    private fun photo(vararg bytes: Byte) = ContentValues().apply {
        put(Data.MIMETYPE, photoMime); put(ContactsContract.CommonDataKinds.Photo.PHOTO, bytes)
    }
    /** A clean Google contact whose photo Google now serves: a transfer's copy brought it, sync uploaded and acknowledged it. */
    private fun Fixture.keeperWithGooglePhoto(): Long {
        val remote = person(); api.remote[remote.resource] = remote
        sync()
        nativeImported(null, photo(10, 20, 30, 40)); sync()
        val photos = object : PhotosApi {
            var stored: ByteArray? = null
            override fun readPhoto(url: String): ByteArray = stored!!
            override fun writePhoto(resource: String, bytes: ByteArray?): Person {
                stored = bytes
                return Person.parse(JSONObject(api.remote.getValue(resource).json.toString()).put("photos", JSONArray().put(JSONObject()
                    .put("url", "fsa2-photo:17:${ContactPhotos.hash(bytes!!)}")
                    .put("metadata", JSONObject().put("source", JSONObject().put("type", "CONTACT")))))).also { api.remote[resource] = it }
            }
        }
        assertEquals(1, PhotosSync(api, photos, store) { prefs.mode }.sync().uploaded)
        return store.contacts().single().also { assertTrue(it.hasPhoto); assertFalse(it.dirty); assertNotNull(it.resource) }.id
    }

    @Test fun googlesPhotoWinsOverTheCopiedPhotoOfTheSameContact() = fixture {
        val keeper = keeperWithGooglePhoto()
        val keptPhoto = store.photoContacts().single().token
        // Google re-encodes and resizes uploads: a copy of this contact never has the bytes Google serves back.
        fun copy() = nativeImported(null, photo(99, 98, 97)).also {
            provider.update(RawContacts.CONTENT_URI, ContentValues().apply { put(RawContacts.STARRED, 1) }, "_id=?", arrayOf(it.toString()))
        }
        copy()
        assertEquals(0, sync().unverifiedImports)
        assertEquals(listOf(keeper), provider.rawIds)
        assertEquals(keptPhoto, store.photoContacts().single().token)
        assertEquals("1", raw(keeper, RawContacts.STARRED)) // The copy's favorite is kept.
        assertEquals(2, JSONObject(raw(keeper, RawContacts.SYNC2)!!).getJSONArray("_imports").length())
        // The same copy arriving again (another transfer) is recognized by its recorded signature.
        copy()
        assertEquals(0, sync().unverifiedImports)
        assertEquals(listOf(keeper), provider.rawIds); assertEquals(keptPhoto, store.photoContacts().single().token)
        assertEquals(0, api.creates)
    }
    @Test fun aCopiedPhotoStaysHeldWhileTheKeepersOwnPhotoEditIsUnsent() = fixture {
        val keeper = keeperWithGooglePhoto()
        provider.update(Data.CONTENT_URI, ContentValues().apply { put(ContactsContract.CommonDataKinds.Photo.PHOTO, byteArrayOf(5, 5, 5)) },
            "${Data.RAW_CONTACT_ID}=? AND ${Data.MIMETYPE}=?", arrayOf(keeper.toString(), photoMime))
        val copied = nativeImported(null, photo(99, 98, 97))
        assertEquals(1, sync().unverifiedImports)
        assertEquals(listOf(keeper, copied), provider.rawIds); assertNull(raw(copied, RawContacts.SYNC4))
        assertTrue(store.contacts().single().dirty)
    }
    @Test fun googlesPhotoDoesNotWinWhenRemotePhotoWasRemoved() = fixture {
        val keeper = keeperWithGooglePhoto()
        // Google removes the cloud photo before PhotosSync clears the keeper's stale local copy.
        api.remote["people/fsa_17"] = person(etag = "e2")
        val copied = nativeImported(null, photo(99, 98, 97))
        assertEquals(1, sync().unverifiedImports)
        assertEquals(listOf(keeper, copied), provider.rawIds)
        assertNull(raw(copied, RawContacts.SYNC4))
    }
    @Test fun googlesPhotoDoesNotWinWhenRemoteContactWasDeleted() {
        // Absent from the full snapshot (pull deletes keeper right after reconciliation).
        fixture {
            keeperWithGooglePhoto()
            api.remote.clear()
            val copied = nativeImported(null, photo(99, 98, 97))
            assertEquals(1, sync().unverifiedImports)
            assertEquals(listOf(copied), provider.rawIds)
            assertNull(raw(copied, RawContacts.SYNC4))
        }
        // Marked deleted via a tombstone.
        fixture {
            keeperWithGooglePhoto()
            val gone = Person.parse(JSONObject(api.remote.getValue("people/fsa_17").json.toString()).apply {
                getJSONObject("metadata").put("deleted", true)
            })
            api.remote.clear()
            api.tombstones.add(gone)
            val copied = nativeImported(null, photo(99, 98, 97))
            assertEquals(1, sync().unverifiedImports)
            assertEquals(listOf(copied), provider.rawIds)
            assertNull(raw(copied, RawContacts.SYNC4))
        }
    }
    @Test fun legacyBaselineWithEmptyOrganizationDoesNotClearUnmappedCloudFieldsOnUnrelatedEdit() = fixture {
        val remote = Person.parse(JSONObject(person().json.toString()).put("organizations", JSONArray()
            .put(JSONObject().put("location", "Floor 4").put("type", "other"))))
        api.remote[remote.resource] = remote
        sync()
        val keeper = store.contacts().single().id
        // Simulate a pre-fix SYNC2 baseline where the old mapper stored the content-empty organization item.
        val legacySync2 = JSONObject(raw(keeper, RawContacts.SYNC2)!!).put("organizations", JSONArray()
            .put(JSONObject().put("metadata", JSONObject().put("sourcePrimary", false)).put("type", "other")))
        syncWrite(RawContacts.CONTENT_URI, ContentValues().apply { put(RawContacts.SYNC2, legacySync2.toString()) }, "_id=?", keeper.toString())
        api.changes = emptyList()
        editPhone(keeper, "777")
        assertEquals(1, sync().uploaded)
        assertEquals(1, api.updates)
        val cloud = api.remote.getValue(remote.resource).json
        assertEquals("777", cloud.getJSONArray("phoneNumbers").getJSONObject(0).getString("value"))
        assertEquals("Floor 4", cloud.getJSONArray("organizations").getJSONObject(0).getString("location"))
    }
    @Test fun sourceLessNameOnlyContactWithDifferentPhotoStaysHeld() = fixture {
        val nameOnly = Person.parse(JSONObject().put("resourceName", "people/fsa_17")
            .put("metadata", JSONObject().put("sources", JSONArray()
                .put(JSONObject().put("type", "CONTACT").put("id", "17").put("etag", "e1"))))
            .put("names", JSONArray().put(JSONObject().put("givenName", "Synthetic"))))
        api.remote[nameOnly.resource] = nameOnly
        sync()
        val keeper = store.contacts().single().id
        val firstCopy = provider.addRaw(account, null).also { id ->
            provider.insert(Data.CONTENT_URI, ContentValues().apply {
                put(Data.RAW_CONTACT_ID, id); put(Data.MIMETYPE, StructuredName.CONTENT_ITEM_TYPE)
                put(StructuredName.GIVEN_NAME, "Synthetic"); put(StructuredName.DISPLAY_NAME, "Synthetic")
            })
            provider.insert(Data.CONTENT_URI, ContentValues(photo(10, 20, 30, 40)).apply { put(Data.RAW_CONTACT_ID, id) })
        }
        sync()
        assertEquals(listOf(keeper), provider.rawIds)
        val photos = object : PhotosApi {
            var stored: ByteArray? = null
            override fun readPhoto(url: String): ByteArray = stored!!
            override fun writePhoto(resource: String, bytes: ByteArray?): Person {
                stored = bytes
                return Person.parse(JSONObject(api.remote.getValue(resource).json.toString()).put("photos", JSONArray().put(JSONObject()
                    .put("url", "fsa2-photo:17:${ContactPhotos.hash(bytes!!)}")
                    .put("metadata", JSONObject().put("source", JSONObject().put("type", "CONTACT")))))).also { api.remote[resource] = it }
            }
        }
        assertEquals(1, PhotosSync(api, photos, store) { prefs.mode }.sync().uploaded)

        // A second source-less name-only contact with a different photo could be a distinct person: hold it for review.
        val distinct = provider.addRaw(account, null).also { id ->
            provider.insert(Data.CONTENT_URI, ContentValues().apply {
                put(Data.RAW_CONTACT_ID, id); put(Data.MIMETYPE, StructuredName.CONTENT_ITEM_TYPE)
                put(StructuredName.GIVEN_NAME, "Synthetic"); put(StructuredName.DISPLAY_NAME, "Synthetic")
            })
            provider.insert(Data.CONTENT_URI, ContentValues(photo(99, 98, 97)).apply { put(Data.RAW_CONTACT_ID, id) })
        }
        assertEquals(1, sync().unverifiedImports)
        assertEquals(listOf(keeper, distinct), provider.rawIds)
        assertNull(raw(distinct, RawContacts.SYNC4))
    }
    @Test fun legacyDeleteJournalWithEmptyOrganizationRecoversCleanly() = fixture {
        val remote = person(); api.remote[remote.resource] = remote
        sync()
        val keeper = store.contacts().single()
        // Simulate a pre-upgrade delete that already succeeded on Google, with a SYNC3.local snapshot holding an empty org item.
        val legacyLocal = ContactsSync.fieldsJson(keeper.fields, PeopleApi.EDITABLE_FIELDS).put("organizations", JSONArray()
            .put(JSONObject().put("metadata", JSONObject().put("sourcePrimary", false)).put("type", "other")))
        val pendingDelete = JSONObject().put("kind", "delete").put("resource", remote.resource).put("local", legacyLocal)
        syncWrite(RawContacts.CONTENT_URI, ContentValues().apply {
            put(RawContacts.DELETED, 1); put(RawContacts.DIRTY, 1); put(RawContacts.SYNC3, pendingDelete.toString())
        }, "_id=?", keeper.id.toString())
        api.remote.remove(remote.resource)
        api.changes = emptyList()
        val report = sync()
        assertEquals(1, report.uploaded)
        assertEquals(0, report.uncertain + report.conflicts)
        assertTrue(provider.rawIds.isEmpty())
    }
    @Test fun aCopyWithAnEmptyOrganizationMatchesItsGoogleContact() {
        // Phone transfers write an Organization row with only TYPE_OTHER for a contact without a company.
        val empty = ContentValues().apply { put(Data.MIMETYPE, Organization.CONTENT_ITEM_TYPE); put(Organization.TYPE, Organization.TYPE_OTHER) }
        for (source in listOf(null, "17")) fixture {
            val remote = person(); api.remote[remote.resource] = remote
            sync()
            val keeper = store.contacts().single().id
            nativeImported(source, empty)
            assertEquals(0, sync().unverifiedImports)
            assertEquals(listOf(keeper), provider.rawIds); assertEquals(0, api.creates + api.updates)
            assertEquals("[]", store.contacts().single().fields["organizations"])
        }
    }
    @Test fun providerV3ReviewCacheIsCheckedAgain() = fixture {
        val remote = person(); api.remote[remote.resource] = remote
        sync()
        val keeper = store.contacts().single().id
        val copied = nativeImported(null, ContentValues().apply {
            put(Data.MIMETYPE, Organization.CONTENT_ITEM_TYPE); put(Organization.TYPE, Organization.TYPE_OTHER)
        })
        // Held by an earlier version (as on phones that showed "import_review").
        val v3Key = "${account.type}:${account.name}:importChecks:provider-v3:${SyncMode.TWO_WAY.name}:${PrivatePeopleApi.OWNER}"
        RuntimeEnvironment.getApplication().getSharedPreferences("contacts-sync", 0).edit()
            .putString(v3Key, JSONObject().put(copied.toString(), raw(copied, RawContacts.VERSION)!!.toLong()).toString()).commit()
        store.checkpoint("old-cursor")
        api.listTokens.clear()
        assertEquals(0, sync().unverifiedImports)
        assertEquals(listOf<String?>(null), api.listTokens); assertEquals(listOf(keeper), provider.rawIds)
    }

    @Test fun fullSnapshotLeavesUnchangedContactsAndTheirRowsUntouched() = fixture {
        val people = people(3)
        sync()
        val ids = store.contacts().map { it.id }
        // The owner's default number: a data-row flag that the projected fields don't carry.
        syncWrite(Data.CONTENT_URI, ContentValues().apply { put(Data.IS_SUPER_PRIMARY, 1) },
            "${Data.RAW_CONTACT_ID}=? AND ${Data.MIMETYPE}=?", ids[0].toString(), Phone.CONTENT_ITEM_TYPE)
        fun stored() = ids.associateWith { listOf(raw(it, RawContacts.VERSION), raw(it, RawContacts.SYNC2), dataIds(it).toString()) }
        val before = stored()
        // A new contact without a Google ID makes the next pass read the full snapshot.
        imported(data = person("9", name = "New copy", phone = "999"))
        api.listTokens.clear()
        val report = sync()
        assertEquals(listOf<String?>(null), api.listTokens); assertEquals(1, api.creates); assertEquals(0, report.downloaded)
        assertEquals(before, stored())
        assertEquals("1", data(ids[0], Phone.CONTENT_ITEM_TYPE, Data.IS_SUPER_PRIMARY))
        // A real change on Google is still downloaded.
        api.remote[people[1].resource] = person("2", name = "Changed on Google", phone = "302", etag = "e2")
        assertEquals(1, sync().downloaded)
        assertEquals("Changed on Google", data(ids[1], StructuredName.CONTENT_ITEM_TYPE, StructuredName.GIVEN_NAME))
        assertEquals(before[ids[0]], stored()[ids[0]])
    }
    @Test fun anOutdatedBaselineIsRewrittenEvenWithTheSameEtagAndFields() = fixture {
        people(1); sync()
        val id = store.contacts().single().id
        val legacy = JSONObject(raw(id, RawContacts.SYNC2)!!).apply { remove("_photoRevision") }
        syncWrite(RawContacts.CONTENT_URI, ContentValues().apply { put(RawContacts.SYNC2, legacy.toString()) }, "_id=?", id.toString())
        sync()
        assertTrue(JSONObject(raw(id, RawContacts.SYNC2)!!).has("_photoRevision"))
    }
    @Test fun switchingToTwoWayStillClearsReadOnlyWithoutARemoteChange() = fixture(SyncMode.DOWNLOAD) {
        people(1); sync()
        val id = store.contacts().single().id
        assertEquals("1", raw(id, RawContacts.RAW_CONTACT_IS_READ_ONLY))
        prefs.configure(SyncMode.TWO_WAY, 0, requestImmediate = false)
        // ContactSyncService runs store.configureMode() before ContactsSync.sync(); Android 17 rejects querying
        // RAW_CONTACT_IS_READ_ONLY in RawContacts projections, so configureMode() owns mode transitions.
        store.configureMode()
        sync()
        assertEquals("0", raw(id, RawContacts.RAW_CONTACT_IS_READ_ONLY))
    }
    @Test fun idlePassReadsOnlyTheHeldCopyNeverEveryContact() = fixture {
        people(5); sync()
        val held = imported("foreign-id")
        assertEquals(1, sync().unverifiedImports)
        val versions = store.contacts().associate { it.id to it.version }
        api.changes = emptyList()
        provider.queries.clear()
        assertEquals(1, sync().unverifiedImports)
        val noPhotoCalls = object : PhotosApi {
            override fun readPhoto(url: String): ByteArray = throw AssertionError(url)
            override fun writePhoto(resource: String, bytes: ByteArray?): Person = throw AssertionError(resource)
        }
        assertEquals(SyncReport(0, 0, 0, 0), PhotosSync(api, noPhotoCalls, store) { prefs.mode }.sync())
        // Only the held copy is read (to see whether it changed); no owned contact's rows are.
        assertEquals(setOf(held), provider.contactDataReads.toSet())
        assertEquals(versions, store.contacts().associate { it.id to it.version })
    }
    @Test fun uploadingOneEditReadsOnlyThatContact() = fixture {
        people(5); sync()
        val target = store.contacts()[2].id
        api.changes = emptyList()
        editPhone(target, "777")
        provider.queries.clear()
        assertEquals(1, sync().uploaded)
        assertEquals(setOf(target), provider.contactDataReads.toSet()); assertEquals(1, api.updates)
        assertEquals("777", JSONArray(store.contacts().single { it.id == target }.fields.getValue("phoneNumbers")).getJSONObject(0).getString("value"))
    }
    @Test fun heldCopiesAreListedByNameForReview() = fixture {
        val remote = organizationPerson(); api.remote[remote.resource] = remote
        sync()
        val unmatched = imported("foreign-id", data = person("23", name = "Unmatched copy"))
        val lossy = nativeImported("17", nativeOrganization("Floor 4"))
        for ((id, name) in listOf(unmatched to "Unmatched copy", lossy to "Office copy"))
            syncWrite(RawContacts.CONTENT_URI, ContentValues().apply { put(RawContacts.DISPLAY_NAME_PRIMARY, name) }, "_id=?", id.toString())
        assertEquals(2, sync().unverifiedImports)
        assertEquals(listOf(AndroidContactStore.UnlinkedImport(lossy, null, "Office copy", unsupported = true),
            AndroidContactStore.UnlinkedImport(unmatched, null, "Unmatched copy", unsupported = false)), store.unlinkedImports())
        // A copy the owner deleted is no longer offered.
        provider.delete(RawContacts.CONTENT_URI, "_id=?", arrayOf(lossy.toString()))
        assertEquals(listOf(unmatched), store.unlinkedImports().map { it.id })
    }
    @Test fun incompleteFieldPullPreservesExistingRowsAndBaseline() = fixture {
        val initial = Person.parse(JSONObject(person("17", name = "Ada", etag = "e1").json.toString()).put("phoneNumbers", JSONArray()
            .put(JSONObject().put("value", "555-0100").put("type", "mobile"))
            .put(JSONObject().put("value", "555-0199").put("type", "work"))))
        api.remote[initial.resource] = initial
        sync()
        val before = store.contacts().single()
        val beforeNumbers = JSONArray(before.fields.getValue("phoneNumbers"))
        assertEquals(2, beforeNumbers.length())
        // Next pull has a new name (complete) plus a degraded phoneNumbers field missing one number.
        val degraded = Person.parse(JSONObject(person("17", name = "Ada Lovelace", etag = "e2").json.toString())
            .put("phoneNumbers", JSONArray().put(JSONObject().put("value", "555-0100").put("type", "mobile")))
            .put("_privateIncomplete", JSONArray().put("phoneNumbers"))
            .put("_privateUnsupported", JSONArray().put("phoneNumbers")))
        api.remote[degraded.resource] = degraded
        api.changes = listOf(degraded)
        val report = sync()
        assertEquals(0, report.skipped)
        val after = store.contacts().single()
        assertEquals(before.fields["phoneNumbers"], after.fields["phoneNumbers"])
        assertEquals(before.baseline["phoneNumbers"], after.baseline["phoneNumbers"])
        assertTrue(after.fields.getValue("names").contains("Lovelace"))
    }
    @Test fun timestampMillisAnniversaryProjectsIntoContactsProvider() = fixture {
        val anniversaryMs = java.util.GregorianCalendar(java.util.TimeZone.getTimeZone("UTC"), java.util.Locale.ROOT).apply {
            gregorianChange = java.util.Date(Long.MIN_VALUE); clear(); set(2015, 5, 18, 0, 0, 0)
        }.timeInMillis
        val raw = JSONObject().put("personId", "c23")
            .put("metadata", JSONObject().put("contactId", JSONArray().put("23"))
                .put("identityInfo", JSONObject().put("sourceIds", JSONArray().put(JSONObject()
                    .put("containerType", "CONTACT").put("id", "17").put("sourceEtag", "e1")))))
            .put("name", JSONArray().put(JSONObject().put("givenName", "Ann").put("metadata", JSONObject()
                .put("containerType", "CONTACT").put("encodedContainerId", "17"))))
            .put("event", JSONArray().put(JSONObject().put("timestampMillis", anniversaryMs.toString()).put("type", "anniversary")
                .put("metadata", JSONObject().put("containerType", "CONTACT").put("encodedContainerId", "17"))))
        val normalized = PrivatePeopleApi.normalize(raw).single()
        api.remote[normalized.resource] = normalized
        val report = sync()
        assertEquals(0, report.skipped)
        val saved = store.contacts().single()
        val events = JSONArray(saved.fields.getValue("events"))
        assertEquals(1, events.length())
        assertEquals("anniversary", events.getJSONObject(0).getString("type"))
        assertEquals("2015-06-18", ContactDates.format(events.getJSONObject(0).getJSONObject("date")))
    }
}
