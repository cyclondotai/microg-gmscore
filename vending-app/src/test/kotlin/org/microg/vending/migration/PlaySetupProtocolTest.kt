/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.vending.migration

import android.content.Context
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.Parcelable
import android.os.ResultReceiver
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implements
import java.util.Collections

/** Uses Switch chc.java transaction numbers and presence-tagged Parcelable layouts. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [WireResultReceiverShadow::class])
class PlaySetupProtocolTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val calls = Collections.synchronizedList(mutableListOf<Pair<Int, String>>())
    private val controls = Collections.synchronizedList(mutableListOf<Pair<Int, Bundle>>())
    private val receipts = mutableMapOf<String, Bundle>()
    private val catalog = mutableMapOf<String, Bundle>()
    /** Answers to give, in order, before falling back to [catalog]. */
    private val lookups = mutableMapOf<String, ArrayDeque<Bundle>>()
    private val slow = mutableSetOf<String>()
    private var pauseSucceeds = true
    private var ready = true
    private var supportsHold = true
    /** Aurora's answer to op 9 (Play's backup of the other phone, CYC-3889). */
    private var backupAnswer: (Bundle) -> Bundle = { Bundle().apply { putBoolean("success", true) } }
    private lateinit var queue: MigrationInstallQueue
    private lateinit var protocol: PlaySetupProtocol

    @Before fun setUp() {
        MigrationSetupReceivers.clearForTests()
        context.getSharedPreferences("migration-installs", 0).edit().clear().commit()
        queue = MigrationInstallQueue(context, storeCall = { operation, name ->
            calls += operation to name
            if (operation == 1 && name in slow) Thread.sleep(3_000)
            when (operation) {
                1 -> Bundle(lookups[name]?.removeFirstOrNull() ?: catalog[name] ?: document(name))
                2 -> receipt(name, "queued")
                else -> Bundle(receipts[name] ?: receipt(name, "none"))
            }
        }, controlCall = { operation, options ->
            controls += operation to Bundle(options)
            if (operation == 9) return@MigrationInstallQueue backupAnswer(options)
            Bundle().apply {
                putBoolean("automatic_update_hold", supportsHold)
                putBoolean("owner_approved_retry", true)
                putBoolean("success", pauseSucceeds)
                putBoolean("ready", ready)
                if (!ready || !pauseSucceeds) putString("error", "store_unavailable")
            }
        })
        protocol = PlaySetupProtocol(queue, { true }, { it() })
    }

    @After fun tearDown() {
        protocol.close()
        MigrationSetupReceivers.clearForTests()
    }

    private fun document(name: String = APP) = Bundle().apply {
        putString("package_name", name)
        putString("title", "Example app")
        putString("icon_url", "https://example.org/icon.png")
        putString("developer_name", "Example developer")
        putInt("availability", 1)
        putLong("version_code", 12)
    }

    private fun receipt(name: String = APP, status: String, installed: Boolean = false) = Bundle().apply {
        putString("package_name", name)
        putString("status", status)
        putLong("version_code", 12)
        putBoolean("installed", installed)
        if (installed) putLong("installed_version_code", 12)
    }

    private class Receiver : ResultReceiver(null) {
        val results = mutableListOf<Pair<Int, Bundle>>()
        override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
            results += resultCode to Bundle(resultData ?: Bundle())
        }
    }

    private fun Parcel.parcelable(value: Parcelable?) {
        writeInt(if (value == null) 0 else 1)
        value?.writeToParcel(this, 0)
    }

    private fun transact(code: Int, binder: IBinder = protocol, fields: Parcel.() -> Unit = {}): Parcel {
        val request = Parcel.obtain()
        val response = Parcel.obtain()
        try {
            request.writeInterfaceToken(PlaySetupService.DESCRIPTOR)
            request.fields()
            assertTrue("transaction $code was not handled", binder.transact(code, request, response, 0))
            response.readException()
            return response
        } catch (failure: Throwable) {
            response.recycle()
            throw failure
        } finally { request.recycle() }
    }

    private fun bundle(code: Int, fields: Parcel.() -> Unit = {}): Bundle {
        val reply = transact(code, fields = fields)
        return try {
            assertEquals(1, reply.readInt())
            Bundle.CREATOR.createFromParcel(reply).also { assertEquals(0, reply.dataAvail()) }
        } finally { reply.recycle() }
    }

    private fun void(code: Int, fields: Parcel.() -> Unit = {}) {
        transact(code, fields = fields).let { reply ->
            try { assertEquals(0, reply.dataAvail()) } finally { reply.recycle() }
        }
    }

    private fun select(name: String = APP, options: Bundle = Bundle()): Bundle = bundle(12) {
        parcelable(Bundle(options).apply { putParcelableArray("documents", arrayOf(document(name))) })
    }

    private fun resultDocuments(result: Bundle, key: String): List<Bundle> =
        result.getParcelableArray(key).orEmpty().flatMap { (it as Bundle).getParcelableArray("documents").orEmpty().toList() }
            .map { it as Bundle }

    private fun assertRejected(action: () -> Unit) {
        try { action(); fail("Malformed or unauthorized call was accepted") }
        catch (failure: Exception) { assertNotNull(failure.message) }
    }

    @Test fun descriptorCanBeQueriedWithoutTrustOrInterfaceToken() {
        val request = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            val untrusted = PlaySetupProtocol(queue, { false }, { it() })
            assertTrue(untrusted.transact(IBinder.INTERFACE_TRANSACTION, request, reply, 0))
            assertEquals(PlaySetupService.DESCRIPTOR, reply.readString())
            assertEquals(0, reply.dataAvail())
        } finally { request.recycle(); reply.recycle() }
    }

    @Test fun earlyUpdateTransactionsHaveNoWorkToRun() {
        val receiver = Receiver()
        void(1) { parcelable(receiver) }
        assertEquals(listOf(1), receiver.results.map { it.first })
        void(2)
        val reply = transact(3)
        try { assertEquals(0, reply.readInt()); assertEquals(0, reply.dataAvail()) }
        finally { reply.recycle() }
        assertTrue(calls.isEmpty())
    }

    @Test fun optionalGoogleCatalogTransactionsReturnEmptyGroups() {
        for (code in listOf(4, 5, 21)) {
            val result = bundle(code) {
                if (code != 21) writeString("owner-account-is-never-forwarded")
            }
            assertNotNull(result.getParcelableArray("document_groups"))
            assertTrue(resultDocuments(result, "document_groups").isEmpty())
        }
        assertTrue(calls.isEmpty())
        assertTrue(controls.isEmpty())
    }

    @Test fun compatibleAndFilteredCatalogTransactionsPrepareAnonymousLookupAndRetainMetadata() {
        catalog[MISSING] = MigrationInstallQueue.unavailable(MISSING, "not_found")
        for (code in listOf(7, 22)) {
            calls.clear(); controls.clear()
            val result = bundle(code) {
                writeString("private-owner-account")
                writeStringArray(arrayOf(APP, MISSING, APP))
            }
            assertEquals(listOf(6), controls.map { it.first })
            assertEquals(setOf(1 to APP, 1 to MISSING), calls.toSet())
            assertEquals(2, calls.size)
            val app = resultDocuments(result, "document_groups").single()
            assertEquals(APP, app.getString("package_name"))
            assertEquals("https://example.org/icon.png", app.getString("icon_url"))
            assertEquals("Example developer", app.getString("developer_name"))
            assertEquals(MISSING, resultDocuments(result, "unrestorable_document_groups").single().getString("package_name"))
        }
    }

    @Test fun anonymousPreparationFailurePersistsRecoverableExcludedApps() {
        ready = false
        catalog[MISSING] = MigrationInstallQueue.unavailable(MISSING, "anonymous_sign_in_required")
        val result = bundle(7) { writeString(null); writeStringArray(arrayOf(MISSING)) }
        val missing = resultDocuments(result, "unrestorable_document_groups").single()
        assertTrue(missing.getBoolean("recoverable"))
        assertEquals("store_unavailable", missing.getString("error"))
        assertNotNull(result.getBundle("error"))
        val state = bundle(19) { parcelable(Bundle()) }
        val persisted = state.getParcelableArray("cyclon_app_results")!!.single() as Bundle
        assertEquals(MISSING, persisted.getString("package_name"))
        assertEquals("store_unavailable", persisted.getString("error"))
        assertTrue(persisted.getBoolean("excluded"))
    }

    /** Run 6: one app's passing failure made Switch drop the whole batch of 50 (lqm.k after three retries). */
    @Test fun oneAppTheStoreCannotCheckYetDoesNotSinkItsBatch() {
        catalog[MISSING] = MigrationInstallQueue.unavailable(MISSING, "google_approval_needed").apply { putBoolean("recoverable", true) }
        val result = bundle(7) { writeString(null); writeStringArray(arrayOf(APP, MISSING)) }
        assertNull(result.getBundle("error"))
        assertEquals(APP, resultDocuments(result, "document_groups").single().getString("package_name"))
        val missing = resultDocuments(result, "unrestorable_document_groups").single()
        assertEquals(MISSING, missing.getString("package_name"))
        assertTrue(missing.getBoolean("recoverable"))
        assertEquals(2, calls.count { it == 1 to MISSING }) // asked once more before leaving it out
        assertEquals(1, calls.count { it == 1 to APP })
    }

    /** customer-96 (10-29): about 20 of a batch of 50 were still being checked when the batch ran out of time. */
    @Test fun anAppTheStoreHasNotCheckedInTimeIsStillListedForTheOwnerToChoose() {
        slow += MISSING
        val previous = PlaySetupProtocol.catalogSeconds
        PlaySetupProtocol.catalogSeconds = 1
        try {
            val result = bundle(7) { writeString(null); writeStringArray(arrayOf(APP, MISSING)) }
            assertNull(result.getBundle("error"))
            val listed = resultDocuments(result, "document_groups").associateBy { it.getString("package_name") }
            assertEquals(setOf(APP, MISSING), listed.keys)
            assertEquals(MISSING, listed.getValue(MISSING).getString("title"))
            assertTrue(resultDocuments(result, "unrestorable_document_groups").isEmpty())
            assertTrue(MISSING !in queue.retryDocuments(queue.currentSessionId()!!).map { it.getString("package_name") })
        } finally { PlaySetupProtocol.catalogSeconds = previous }
    }

    /** A store that answers none of the batch in time still fails it, so Switch retries instead of listing guesses. */
    @Test fun aStoreThatAnswersNothingInTimeStillFailsTheBatch() {
        slow += listOf(APP, MISSING)
        val previous = PlaySetupProtocol.catalogSeconds
        PlaySetupProtocol.catalogSeconds = 1
        try {
            val result = bundle(7) { writeString(null); writeStringArray(arrayOf(APP, MISSING)) }
            assertEquals("StoreUnavailableException", result.getBundle("error")?.getString("exception_type"))
            assertTrue(resultDocuments(result, "document_groups").isEmpty())
        } finally { PlaySetupProtocol.catalogSeconds = previous }
    }

    @Test fun theOwnerCanStillAddAnAppSwitchLeftOutForAPassingFailure() {
        catalog[MISSING] = MigrationInstallQueue.unavailable(MISSING, "rate_limited").apply { putBoolean("recoverable", true) }
        bundle(7) { writeString(null); writeStringArray(arrayOf(APP, MISSING)) }
        select()
        val id = queue.currentSessionId()!!
        assertEquals(listOf(MISSING), queue.retryDocuments(id).map { it.getString("package_name") })
        queue.retry(id, MISSING)
        assertTrue(MISSING in queue.selected(id)); assertTrue(MISSING in queue.pending(id))
    }

    @Test fun anAppThatIsNotOnPlayCannotBeAddedLater() {
        catalog[MISSING] = MigrationInstallQueue.unavailable(MISSING, "not_found")
        bundle(7) { writeString(null); writeStringArray(arrayOf(APP, MISSING)) }
        select()
        assertTrue(queue.retryDocuments(queue.currentSessionId()!!).isEmpty())
    }

    @Test fun anAppPlayRefusedForAMomentIsListedAfterItsSecondLookup() {
        lookups[MISSING] = ArrayDeque(listOf(MigrationInstallQueue.unavailable(MISSING, "rate_limited").apply { putBoolean("recoverable", true) }))
        val result = bundle(7) { writeString(null); writeStringArray(arrayOf(APP, MISSING)) }
        assertNull(result.getBundle("error"))
        assertEquals(setOf(APP, MISSING), resultDocuments(result, "document_groups").map { it.getString("package_name") }.toSet())
    }

    @Test fun anAppTheAnonymousSessionWasNotReadyForIsAskedAgainInAMixedBatch() {
        ready = false
        lookups[MISSING] = ArrayDeque(listOf(MigrationInstallQueue.unavailable(MISSING, "anonymous_sign_in_required")))
        val result = bundle(7) { writeString(null); writeStringArray(arrayOf(APP, MISSING)) }
        assertNull(result.getBundle("error"))
        assertEquals(2, calls.count { it == 1 to MISSING })
        assertEquals(setOf(APP, MISSING), resultDocuments(result, "document_groups").map { it.getString("package_name") }.toSet())
    }

    @Test fun anAppThatIsNotOnPlayIsNotAskedAgain() {
        catalog[MISSING] = MigrationInstallQueue.unavailable(MISSING, "not_found")
        val result = bundle(7) { writeString(null); writeStringArray(arrayOf(APP, MISSING)) }
        assertNull(result.getBundle("error"))
        assertEquals(1, calls.count { it == 1 to MISSING })
    }

    @Test fun aStoreOutageStillFailsTheBatchSoSwitchRetries() {
        for (name in listOf(APP, MISSING)) catalog[name] = MigrationInstallQueue.unavailable(name, "store_unavailable").apply { putBoolean("recoverable", true) }
        val result = bundle(7) { writeString(null); writeStringArray(arrayOf(APP, MISSING)) }
        assertEquals("StoreUnavailableException", result.getBundle("error")!!.getString("exception_type"))
    }

    @Test fun legacySetupTransactionAcceptsTypedBundleArrayWithoutBundleReply() {
        void(8) { writeTypedArray(arrayOf(document()), 0) }
        assertEquals(setOf(APP), queue.selected())
        assertEquals(setOf(APP), queue.pending())
    }

    @Test fun setupDocumentsAcceptsMatchedAppTypeAndPreservesTransferOptionsAcrossBatches() {
        // hmg.java:550 supplies app-details type 3; ejj.java:105 copies it to documents_type.
        val options = Bundle().apply {
            putInt("documents_type", 3)
            putInt("restore_source", 7)
            putBoolean("disable_pre_archiving", true)
        }
        assertTrue(select(options = options).getBoolean("accepted"))
        val firstSession = queue.currentSessionId()
        assertTrue(select(MISSING, options).getBoolean("accepted"))
        assertEquals(firstSession, queue.currentSessionId())
        assertEquals(setOf(APP, MISSING), queue.selected())
        val state = bundle(19) { parcelable(Bundle()) }
        val retained = state.getBundle("setup_options")!!
        assertEquals(3, retained.getInt("documents_type"))
        assertEquals(7, retained.getInt("restore_source"))
        assertTrue(retained.getBoolean("disable_pre_archiving"))
    }

    private fun backupDocument(name: String, title: String, available: Boolean = true, error: String? = null) = Bundle().apply {
        putString("package_name", name); putString("title", title); putString("icon_url", "https://example.org/$name.png")
        putLong("version_code", 9); putLong("install_size", 4_000_000); putBoolean("is_paid", false)
        putInt("availability", if (available) 1 else 2)
        if (error != null) { putString("error", error); putString("status", "unavailable"); putBoolean("recoverable", false) }
    }

    private fun backupAnswer(documents: List<Bundle>, unrestorable: List<Bundle> = emptyList()) = Bundle().apply {
        putBoolean("success", true)
        putParcelableArrayList("documents", ArrayList(documents)); putParcelableArrayList("unrestorable", ArrayList(unrestorable))
    }

    private fun backupDocuments(account: String? = OWNER, androidId: Long = SOURCE) = bundle(6) {
        writeString(account); writeLong(androidId)
    }

    /** CYC-3889: Switch's fetchAppData asks this for each Google account right after the other phone's summary. */
    @Test fun backupDocumentsListThePlayBackupOfTheOtherPhoneInThePlayStoresShape() {
        backupAnswer = {
            backupAnswer(listOf(backupDocument(APP, "Example app").apply { putInt("backup_priority", 5); putBoolean("install_before_setup", true) },
                backupDocument("org.example.later", "Later app").apply { putInt("backup_priority", 400) }),
                listOf(backupDocument(MISSING, "Elsewhere", available = false, error = "app_not_supported")))
        }
        val result = backupDocuments()
        assertNull(result.getBundle("error"))
        val (request) = controls.filter { it.first == 9 }.map { it.second }
        assertEquals(OWNER, request.getString("account")); assertEquals(SOURCE, request.getLong("android_id"))
        val listed = resultDocuments(result, "document_groups").associateBy { it.getString("package_name") }
        assertEquals(setOf(APP, "org.example.later"), listed.keys)
        val app = listed.getValue(APP)
        assertEquals("Example app", app.getString("title")); assertEquals(4_000_000L, app.getLong("install_size"))
        assertEquals(2, app.getInt("doc_type")); assertEquals(OWNER, app.getString("authAccount"))
        assertTrue(app.getBoolean("is_default")); assertFalse(app.getBoolean("is_required")); assertTrue(app.getBoolean("is_visible"))
        assertEquals(1, app.getInt("priority")); assertEquals(1, app.getInt("network_type"))
        assertTrue(app.getBoolean("install_before_setup_complete"))
        val later = listed.getValue("org.example.later")
        assertEquals(3, later.getInt("priority")); assertEquals(0, later.getInt("network_type"))
        assertFalse(later.getBoolean("install_before_setup_complete"))
        val missing = resultDocuments(result, "unrestorable_document_groups").single()
        assertEquals(MISSING, missing.getString("package_name")); assertEquals(2, missing.getInt("availability"))
        // The copy's session knows each app's name and icon, and the one Play cannot restore.
        val id = queue.currentSessionId()!!
        val prefs = context.getSharedPreferences("migration-installs", 0)
        assertEquals("Example app", prefs.getString("$id:$APP:title", null))
        assertEquals(9L, prefs.getLong("$id:$APP:expectedVersion", 0))
        assertEquals(setOf(MISSING), prefs.getStringSet("$id:excluded", null))
        // Switch hands the chosen backup documents back with documents_type 2 (eko.c): they are installed.
        val chosen = Bundle(app)
        val accepted = bundle(12) {
            parcelable(Bundle().apply { putParcelableArray("documents", arrayOf(chosen)); putInt("documents_type", 2); putInt("restore_source", 1) })
        }
        assertTrue(accepted.getBoolean("accepted"))
        assertEquals(setOf(APP), queue.selected()); assertEquals(setOf(APP), queue.pending())
        assertTrue(queue.isAndroidD2dTransfer())
    }

    @Test fun aPassingFailureIsPlaysErrorAloneSoSwitchAsksAgain() {
        backupAnswer = { Bundle().apply { putBoolean("success", false); putBoolean("recoverable", true); putString("error", "unavailable") } }
        val result = backupDocuments()
        assertEquals("unavailable", result.getBundle("error")!!.getString("reason"))
        assertNotNull(result.getBundle("error")!!.getString("exception_type"))
        assertNull(result.getParcelableArray("document_groups"))
        // Aurora unreachable: the queue's control call answers store_unavailable, also asked again.
        backupAnswer = { throw IllegalStateException("Aurora migration bridge timed out") }
        assertEquals("store_unavailable", backupDocuments().getBundle("error")!!.getString("reason"))
    }

    @Test fun anAuroraTooSlowToAnswerIsAskedAgainBySwitch() {
        val previous = PlaySetupProtocol.backupSeconds
        PlaySetupProtocol.backupSeconds = 1
        try {
            backupAnswer = { Thread.sleep(3_000); backupAnswer(listOf(backupDocument(APP, "Example app"))) }
            val result = backupDocuments()
            assertEquals("network_failure", result.getBundle("error")!!.getString("reason"))
            assertNull(result.getParcelableArray("document_groups"))
        } finally { PlaySetupProtocol.backupSeconds = previous }
    }

    @Test fun noBackupNoAccountOrAnOlderAuroraAnswerNoAppsWithoutAnError() {
        for (answer in listOf(
            Bundle().apply { putBoolean("success", false); putBoolean("recoverable", false); putString("error", "not_found") },
            Bundle().apply { putBoolean("success", false); putBoolean("recoverable", false); putString("error", "no_google_account") },
            Bundle().apply { putBoolean("success", false); putBoolean("unsupported", true); putBoolean("recoverable", true); putString("error", "bridge_update_required") },
            backupAnswer(emptyList()),
        )) {
            backupAnswer = { answer }
            val result = backupDocuments()
            assertNull(result.getBundle("error"))
            assertNotNull(result.getParcelableArray("document_groups"))
            assertTrue(resultDocuments(result, "document_groups").isEmpty())
        }
    }

    @Test fun aRequestNamingNoAccountOrPhoneDoesNotReachAurora() {
        assertTrue(resultDocuments(backupDocuments(account = null), "document_groups").isEmpty())
        assertTrue(resultDocuments(backupDocuments(androidId = 0L), "document_groups").isEmpty())
        assertTrue(controls.none { it.first == 9 })
    }

    @Test fun anAppAnEarlierAccountRestoresIsNotLeftOutBecauseALaterOneCannot() {
        backupAnswer = { request ->
            if (request.getString("account") == OWNER) backupAnswer(listOf(backupDocument(APP, "Example app")))
            else backupAnswer(emptyList(), listOf(backupDocument(APP, "Example app", available = false, error = "app_not_supported"),
                backupDocument(MISSING, "Elsewhere", available = false, error = "app_not_supported")))
        }
        assertEquals(listOf(APP), resultDocuments(backupDocuments(), "document_groups").map { it.getString("package_name") })
        val second = backupDocuments(account = "second@example.com")
        assertEquals(listOf(MISSING), resultDocuments(second, "unrestorable_document_groups").map { it.getString("package_name") })
        val id = queue.currentSessionId()!!
        assertEquals(setOf(MISSING), context.getSharedPreferences("migration-installs", 0).getStringSet("$id:excluded", null))
    }

    @Test fun backupDocumentsWaitForAnAppStoreThatCanHoldUpdates() {
        bundle(13) { parcelable(null); parcelable(Bundle()) } // Switch's pause records that the copy needs Aurora's hold
        supportsHold = false
        val result = backupDocuments()
        assertEquals("StoreUpdateRequiredException", result.getBundle("error")!!.getString("exception_type"))
        assertTrue(controls.none { it.first == 9 })
    }

    @Test fun androidSwitchSelfUpdateIsExcludedFromBackupAndSelect() {
        backupAnswer = {
            backupAnswer(
                listOf(backupDocument(APP, "Example app"), backupDocument(PlaySetupService.SWITCH, "Android Switch")),
                listOf(backupDocument(PlaySetupService.SWITCH, "Android Switch", available = false, error = "provided_by_os"))
            )
        }
        val result = backupDocuments()
        assertNull(result.getBundle("error"))
        assertEquals(listOf(APP), resultDocuments(result, "document_groups").map { it.getString("package_name") })
        assertTrue(resultDocuments(result, "unrestorable_document_groups").isEmpty())

        val accepted = bundle(12) {
            parcelable(Bundle().apply {
                putParcelableArray("documents", arrayOf(document(APP), document(PlaySetupService.SWITCH)))
                putInt("documents_type", 2)
                putInt("restore_source", 1)
            })
        }
        assertTrue(accepted.getBoolean("accepted"))
        assertEquals(setOf(APP), queue.selected())
        assertEquals(setOf(APP), queue.pending())
    }

    @Test fun unsupportedDocumentTypeIsNotEnqueued() {
        val reply = select(options = Bundle().apply { putInt("documents_type", 99) })
        assertFalse(reply.getBoolean("accepted"))
        assertTrue(queue.selected().isEmpty())
        assertTrue(queue.pending().isEmpty())
    }

    @Test fun pauseTransactionReportsZeroOnlyAfterAuroraConfirmsHold() {
        val receiver = Receiver()
        bundle(13) { parcelable(receiver); parcelable(Bundle().apply { putString("caller_id", "com.google.android.apps.restore") }) }
        assertEquals(listOf(0), receiver.results.map { it.first })
        assertEquals(listOf(7, 4), controls.map { it.first })
        assertEquals(queue.currentSessionId(), controls.last().second.getString("session_id"))
        assertTrue(receiver.results.single().second.getBoolean("success"))
    }

    @Test fun failedPauseDoesNotSendSuccessCallback() {
        pauseSucceeds = false
        val receiver = Receiver()
        val reply = bundle(13) { parcelable(receiver); parcelable(Bundle()) }
        assertTrue(receiver.results.isEmpty())
        assertEquals("store_unavailable", reply.getBundle("error")!!.getString("error"))
    }

    @Test fun unsupportedPauseReturnsTypedErrorAndGatesIgnoredErrorsBeforeSetup() {
        supportsHold = false
        val receiver = Receiver()
        val paused = bundle(13) { parcelable(receiver); parcelable(Bundle()) }
        assertEquals("store_update_required", paused.getBundle("error")!!.getString("error"))
        assertTrue(receiver.results.isEmpty())
        assertNull(queue.currentSessionId())
        assertEquals(listOf(7), controls.map { it.first })
        val catalog = bundle(7) { writeString(null); writeStringArray(arrayOf(APP)) }
        assertNotNull(catalog.getBundle("error"))
        assertTrue(calls.isEmpty())
        val setup = select()
        assertFalse(setup.getBoolean("accepted"))
        assertNotNull(setup.getBundle("error"))
        assertTrue(queue.selected().isEmpty())
        assertTrue(queue.pending().isEmpty())
    }

    @Test fun resumeDoesNotCloseASelectionThatCanStillReceiveChunks() {
        select()
        bundle(14) { parcelable(Bundle()) }
        assertFalse(queue.summary().getBoolean("selection_closed"))
        select(MISSING)
        assertEquals(setOf(APP, MISSING), queue.selected())
    }

    @Test fun resumeTransactionReleasesTheSameSession() {
        bundle(13) { parcelable(null); parcelable(Bundle()) }
        val id = queue.currentSessionId()
        val result = bundle(14) { parcelable(Bundle().apply { putString("caller_id", "com.google.android.apps.restore") }) }
        assertTrue(result.getBoolean("success"))
        assertEquals(listOf(7, 4, 5), controls.map { it.first })
        assertEquals(id, controls.last().second.getString("session_id"))
    }

    @Test fun registerAndUnregisterMatchReceiverBinderAcrossSeparateParcelObjects() {
        select()
        receipts[APP] = receipt(status = "downloading")
        val receiver = Receiver()
        bundle(15) { parcelable(receiver); parcelable(Bundle()) }
        assertEquals(listOf(2), receiver.results.map { it.first })
        assertEquals(queue.currentSessionId(), receiver.results.single().second.getString("session_id"))
        protocol.publish()
        assertEquals(listOf(2, 2), receiver.results.map { it.first })
        bundle(16) { parcelable(receiver); parcelable(Bundle()) }
        protocol.publish()
        assertEquals(2, receiver.results.size)
    }

    @Test fun receiverSurvivesTheOriginalBoundProtocolBeingDestroyed() {
        select()
        queue.finishSelection(queue.currentSessionId()!!)
        queue.dispatch(APP)
        receipts[APP] = receipt(status = "downloading")
        val progress = Receiver()
        val completion = Receiver()
        bundle(15) { parcelable(progress); parcelable(Bundle()) }
        void(9) { parcelable(completion) }
        protocol.close()
        val rebound = PlaySetupProtocol(queue, { true }, { it() })
        try {
            receipts[APP] = receipt(status = "installed", installed = true)
            rebound.publish()
            assertEquals(1, progress.results.last().first)
            assertEquals(listOf(1), completion.results.map { it.first })
        } finally { rebound.close() }
    }

    @Test fun setupStateTransactionIncludesCurrentSessionAndPerAppReceipt() {
        select()
        receipts[APP] = receipt(status = "downloading")
        val state = bundle(19) { parcelable(Bundle()) }
        assertEquals(queue.currentSessionId(), state.getString("session_id"))
        assertFalse(state.getBoolean("complete"))
        val app = state.getParcelableArray("cyclon_app_results")!!.single() as Bundle
        assertEquals(APP, app.getString("package_name"))
        assertEquals("downloading", app.getString("status"))
        assertFalse(app.getBoolean("terminal"))
    }

    @Test fun finalHoldCompletesWhenOwnerSelectedNoApps() {
        val receiver = Receiver()
        void(9) { parcelable(receiver) }
        assertEquals(listOf(1), receiver.results.map { it.first })
        assertTrue(receiver.results.single().second.getBoolean("complete"))
        assertTrue(queue.selected().isEmpty())
    }

    @Test fun finalHoldWaitsForTerminalInstallAndCompletesExactlyOnce() {
        select()
        queue.dispatch(APP)
        receipts[APP] = receipt(status = "downloading")
        val receiver = Receiver()
        void(9) { parcelable(receiver) }
        protocol.publish()
        assertTrue(receiver.results.isEmpty())
        receipts[APP] = receipt(status = "installed", installed = true)
        protocol.publish()
        protocol.publish()
        assertEquals(listOf(1), receiver.results.map { it.first })
        assertTrue(receiver.results.single().second.getBoolean("complete"))
        assertTrue(receiver.results.single().second.getBoolean("all_installed"))
    }

    @Test fun finalHoldCompletesFailedReceiptsWithoutClaimingSuccessfulInstall() {
        select()
        queue.dispatch(APP)
        receipts[APP] = receipt(status = "failed").apply { putString("error", "download_failed") }
        val receiver = Receiver()
        void(9) { parcelable(receiver) }
        assertEquals(listOf(1), receiver.results.map { it.first })
        assertTrue(receiver.results.single().second.getBoolean("complete"))
        assertFalse(receiver.results.single().second.getBoolean("all_installed"))
    }

    @Test fun finalHoldDoesNotFinishWhenAuroraStatusIsUnavailable() {
        select()
        queue.dispatch(APP)
        receipts[APP] = MigrationInstallQueue.unavailable(APP, "store_unavailable")
        val receiver = Receiver()
        void(9) { parcelable(receiver) }
        protocol.publish()
        assertTrue(receiver.results.isEmpty())
    }

    @Test fun optionalPreferencesAndPreinstallTransactionsRetainOptionsWithoutInstalling() {
        for (code in listOf(17, 18)) {
            bundle(code) { parcelable(Bundle().apply { putInt("restore_source", code) }) }
            assertEquals(code, queue.options(queue.currentSessionId()!!).getInt("restore_source"))
        }
        assertTrue(queue.selected().isEmpty())
        assertTrue(calls.isEmpty())
    }

    @Test fun nullReceiverPresenceTagsAreAcceptedWithoutCallbacks() {
        void(1) { parcelable(null) }
        void(9) { parcelable(null) }
        for (code in listOf(15, 16)) bundle(code) { parcelable(null); parcelable(null) }
    }

    @Test fun unknownTransactionIsUnhandled() {
        val request = Parcel.obtain()
        val response = Parcel.obtain()
        try {
            request.writeInterfaceToken(PlaySetupService.DESCRIPTOR)
            assertFalse(protocol.transact(999, request, response, 0))
            assertTrue(calls.isEmpty())
        } finally { request.recycle(); response.recycle() }
    }

    @Test fun untrustedCallerIsRejectedBeforeCatalogWork() {
        val untrusted = PlaySetupProtocol(queue, { false }, { it() })
        assertRejected { transact(7, untrusted) { writeString(null); writeStringArray(arrayOf(APP)) }.recycle() }
        assertTrue(calls.isEmpty())
        assertTrue(controls.isEmpty())
    }

    @Test fun wrongInterfaceTokenIsRejected() {
        val request = Parcel.obtain()
        val response = Parcel.obtain()
        try {
            request.writeInterfaceToken("org.example.other")
            assertRejected { protocol.transact(3, request, response, 0); response.readException() }
        } finally { request.recycle(); response.recycle() }
    }

    @Test fun trailingFieldsAreRejectedForEveryImplementedTransaction() {
        for (code in listOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 12, 13, 14, 15, 16, 17, 18, 19, 21, 22)) {
            assertRejected {
                transact(code) {
                    when (code) {
                        1, 9 -> parcelable(null)
                        4, 5 -> writeString(null)
                        6 -> { writeString(null); writeLong(0) }
                        7, 22 -> { writeString(null); writeStringArray(emptyArray()) }
                        8 -> writeTypedArray(emptyArray<Bundle>(), 0)
                        13, 15, 16 -> { parcelable(null); parcelable(null) }
                        12, 14, 17, 18, 19 -> parcelable(null)
                    }
                    writeInt(123)
                }.recycle()
            }
        }
        assertTrue(calls.isEmpty())
        assertTrue(controls.isEmpty())
        assertNull(queue.currentSessionId())
    }

    @Test fun malformedPackageNamesAreRejectedBeforeLookupOrSelection() {
        assertRejected { bundle(7) { writeString(null); writeStringArray(arrayOf("../outside")) } }
        assertRejected { void(8) { writeTypedArray(arrayOf(document("bad/package")), 0) } }
        assertTrue(calls.isEmpty())
        assertTrue(queue.selected().isEmpty())
    }

    companion object {
        private const val APP = "org.example.app"
        private const val MISSING = "org.example.missing"
        private const val OWNER = "owner@example.com"
        /** The other phone's Android ID as Switch sends it: 64 bits, so a Long that may be negative. */
        private const val SOURCE = -0x3a5b0c0d0e0f1011L
    }
}

/**
 * Robolectric's default shadow sends directly to the parcel-created proxy's empty callback.
 * Keep the framework implementation, which forwards through the receiver binder to the original owner.
 */
@Implements(value = ResultReceiver::class, callThroughByDefault = true)
class WireResultReceiverShadow
