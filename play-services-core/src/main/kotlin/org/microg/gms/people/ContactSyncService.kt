/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.people

import org.microg.gms.cyclon.DeviceAccount
import android.accounts.Account
import android.accounts.AccountManager
import android.accounts.AuthenticatorException
import android.app.Service
import android.content.AbstractThreadedSyncAdapter
import android.content.ContentProviderClient
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.SyncResult
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.microg.gms.people.sync.*
import java.io.IOException
import java.util.concurrent.TimeUnit

/** The existing microG account/provider adapter, now with opt-in synchronization. */
class ContactSyncService : Service() {
    private val adapter by lazy {
        object : AbstractThreadedSyncAdapter(this, true) {
            override fun onPerformSync(account: Account, extras: Bundle, authority: String,
                provider: ContentProviderClient, result: SyncResult) {
                // Cyclon's device account is only for registration: nothing is synced for it (CYC-927).
                if (DeviceAccount.isDevice(this@ContactSyncService, account)) return
                val prefs = ContactSyncPreferences(this@ContactSyncService, account)
                prefs.ensureDefaults()
                if (prefs.mode == SyncMode.OFF) return
                // Turning sync off removes synced contacts under the same lock; never write after that.
                val lock = ContactSyncLock.of(account)
                lock.lock()
                try {
                    if (prefs.mode == SyncMode.OFF) return
                    performLocked(account, extras, provider, result, prefs)
                } finally { lock.unlock() }
            }
            /** Android's LOCAL upload sync runs the pass only with local changes to send, at most once per cooldown (CYC-2304). */
            private fun localUploadDue(account: Account, provider: ContentProviderClient, result: SyncResult, prefs: ContactSyncPreferences): Boolean {
                val decision = LocalUploadSync(provider, account, prefs).decide(deviceContactsToMove = {
                    autoMove(account, prefs) && DeviceContacts(provider).list().any { it.supported }
                })
                if (decision.holdUntilMillis > 0L) {
                    result.delayUntil = maxOf(result.delayUntil, (decision.holdUntilMillis + 999) / 1000)
                }
                if (decision.syncWhenHoldEnds) result.fullSyncRequested = true
                if (decision.action != LocalUploadSync.Action.RUN) Log.i(TAG, "stage=local_upload action=${decision.action} later=${decision.syncWhenHoldEnds}")
                return decision.action == LocalUploadSync.Action.RUN
            }
            private fun performLocked(account: Account, extras: Bundle, provider: ContentProviderClient, result: SyncResult, prefs: ContactSyncPreferences) {
                if (prefs.blockedClientContext == privatePeopleContext.binding) { prefs.status = "needs_update"; return }
                val started = SystemClock.elapsedRealtime()
                var usedToken: String? = null
                var stage = "prepare"
                val diagnostics = SyncDiagnostics()
                try {
                    if (LocalUploadSync.isLocalUpload(extras) && !localUploadDue(account, provider, result, prefs)) return
                    val mode = prefs.mode
                    if (!AndroidContactStore(provider, account, prefs, backendOwner = PrivatePeopleApi.OWNER,
                            checkpointBinding = privatePeopleContext.binding).preparePrivateSync()) {
                        prefs.status = "needs_review"
                        return
                    }
                    val token = contactsToken(this@ContactSyncService, account, mode)
                    usedToken = token
                    val currentMode = { if (prefs.mode == mode) mode else SyncMode.OFF }
                    // Opted in to Google's "Automatically back up & sync device contacts": move this phone's device-only
                    // contacts into the account first, so this pass uploads them. Never while uploads are paused.
                    // Rechecked before every contact: turning sync or the opt-in off, or a transfer hold, stops it at once.
                    // A normal (not sync-adapter) write on purpose: the moved rows stay DIRTY until this pass uploads them.
                    val autoMove = { autoMove(account, prefs) }
                    if (mode == SyncMode.TWO_WAY && autoMove()) {
                        val device = DeviceContacts(provider)
                        val result = device.moveTo(account, device.list().filter { it.supported }.map { it.id }, autoMove)
                        if (result.moved > 0) Log.i("GmsContactSync", "stage=device_contacts moved=${result.moved}")
                    }
                    // Uploads pause after a phone transfer until the owner resumes them (Android Switch).
                    val api = privateContactsApi(token, canCreate = { prefs.uploadNewContacts }, diagnostics = diagnostics) {
                        currentMode() == SyncMode.TWO_WAY && !ContactMigrationPrivacy(this@ContactSyncService).held
                    }
                    // Establish private ownership floors before adopting any new
                    // editor-created rows. Existing public/unowned rows stay separate.
                    val contactFloor = provider.query(android.provider.ContactsContract.RawContacts.CONTENT_URI,
                        arrayOf(android.provider.ContactsContract.RawContacts._ID), null, null, "_id DESC")!!.use { if (it.moveToFirst()) it.getLong(0) else 0L }
                    val groupFloor = provider.query(android.provider.ContactsContract.Groups.CONTENT_URI,
                        arrayOf(android.provider.ContactsContract.Groups._ID), null, null, "_id DESC")!!.use { if (it.moveToFirst()) it.getLong(0) else 0L }
                    prefs.initializePrivateFloors(contactFloor, groupFloor)
                    stage = "groups"
                    val groupsStarted = SystemClock.elapsedRealtime()
                    val groups = AndroidGroupStore(provider, account, prefs, PrivatePeopleApi.OWNER, privatePeopleContext.binding, deferCheckpoint = true)
                    groups.initialize()
                    val groupReport = GroupsSync(api, groups, diagnostics, currentMode).sync()
                    stage = "contacts"
                    val contactsStarted = SystemClock.elapsedRealtime()
                    val store = AndroidContactStore(provider, account, prefs, groups, api, PrivatePeopleApi.OWNER, privatePeopleContext.binding, deferCheckpoint = true)
                    store.configureMode()
                    store.clearUnchangedDirty().takeIf { it > 0 }?.let { Log.i("GmsContactSync", "stage=clear_unchanged_dirty cleared=$it") }
                    val contactReport = ContactsSync(api, store, diagnostics, currentMode).sync()
                    stage = "photos"
                    val photosStarted = SystemClock.elapsedRealtime()
                    val photoReport = if (groupReport.skipped > 0 || contactReport.skipped > 0) SyncReport(0, 0, 0, 0)
                        else PhotosSync(api, api, store, diagnostics = diagnostics, mode = currentMode).sync()
                    val report = groupReport + contactReport + photoReport
                    val finished = SystemClock.elapsedRealtime()
                    // Counts and durations only, never contact data.
                    Log.i(TAG, "stage=timings prepareMs=${groupsStarted - started} groupsMs=${contactsStarted - groupsStarted} " +
                        "contactsMs=${photosStarted - contactsStarted} photosMs=${finished - photosStarted} totalMs=${finished - started} " +
                        "downloaded=${report.downloaded} uploaded=${report.uploaded} conflicts=${report.conflicts} " +
                        "uncertain=${report.uncertain} skipped=${report.skipped} unverifiedImports=${report.unverifiedImports}" +
                        if (report.partialFailure) " partialFailure=true" else "")
                    if (diagnostics.hasFindings()) Log.w(TAG, "stage=diagnostics ${diagnostics.format()}")
                    result.stats.numEntries += report.downloaded
                    result.stats.numUpdates += report.uploaded
                    result.stats.numParseExceptions += report.skipped
                    result.stats.numConflictDetectedExceptions += report.conflicts + report.uncertain
                    if (report.partialFailure && report.skipped == 0 && report.conflicts == 0 && report.uncertain == 0) {
                        result.stats.numIoExceptions++
                    }
                    prefs.status = when {
                        report.skipped > 0 || report.partialFailure -> "partial"
                        report.uncertain > 0 -> "uncertain"
                        report.conflicts > 0 -> "conflict"
                        report.unverifiedImports > 0 -> "import_review"
                        else -> "success"
                    }
                    if (report.skipped > 0 || report.partialFailure) prefs.diagnostic = diagnostics.summary("partial")
                    stage = "commit"
                    if (report.conflicts == 0 && report.uncertain == 0 && report.skipped == 0 && !report.partialFailure && currentMode() != SyncMode.OFF) {
                        // The metadata/group cursors must not pass pending photos
                        // or any write/reconciliation failure in this pass.
                        store.commitCheckpoint(); groups.commitCheckpoint()
                        prefs.lastSuccess = System.currentTimeMillis()
                        prefs.diagnostic = ""
                    }
                    // CYC-2304: Android drops a LOCAL upload request that arrives while this LOCAL pass is still
                    // active (SyncManager duplicate active-job deduplication). Re-check once before returning so an
                    // edit saved mid-pass still schedules a single follow-up when the cooldown ends instead of
                    // waiting for the hourly periodic sync.
                    if (LocalUploadSync.isLocalUpload(extras) && LocalUploadSync(provider, account, prefs).hasLocalChanges()) {
                        result.fullSyncRequested = true
                    }
                } catch (e: PeopleClientUpdateRequired) {
                    prefs.status = "needs_update"
                    prefs.blockedClientContext = privatePeopleContext.binding
                    Log.w(TAG, "stage=api failure=NEEDS_UPDATE")
                    // No I/O failure count: OS retries cannot hammer a rejected
                    // context. A new advertised version or user refresh unlocks it.
                } catch (e: ApiException) {
                    if (e.status == 401) {
                        org.microg.gms.auth.invalidateAccountAuthToken(this@ContactSyncService, account.type,
                            usedToken)
                    }
                    prefs.status = if (e.status == 401 || e.status == 403) "authorization" else "network"
                    if (e.status == 401 || e.status == 403) result.stats.numAuthExceptions++ else result.stats.numIoExceptions++
                    if (e.retryAfterSeconds > 0) result.delayUntil = maxOf(result.delayUntil, System.currentTimeMillis() / 1000 + e.retryAfterSeconds)
                    else if (e.status != 401 && e.status != 403) result.delayUntil = 0L
                    prefs.diagnostic = ContactsDiagnostics.activation(ActivationStage.API, e)
                    Log.w(TAG, "sync " + prefs.diagnostic)
                } catch (e: AuthenticatorException) {
                    prefs.status = "authorization"
                    result.stats.numAuthExceptions++
                } catch (e: IOException) {
                    result.delayUntil = 0L
                    prefs.status = "network"
                    result.stats.numIoExceptions++
                    Log.w(TAG, "Contacts transport interrupted")
                } catch (e: Exception) {
                    prefs.status = "local"
                    prefs.diagnostic = "stage=$stage failure=${e.javaClass.simpleName}"
                    result.stats.numParseExceptions++
                    Log.w(TAG, "Contacts sync stopped stage=$stage (${e.javaClass.simpleName})")
                }
            }
        }
    }
    override fun onBind(intent: Intent) = adapter.syncAdapterBinder

    private fun autoMove(account: Account, prefs: ContactSyncPreferences) = prefs.mode == SyncMode.TWO_WAY &&
        DeviceContacts.autoAccount(this) == account.name && !ContactMigrationPrivacy(this).held

    companion object {
        private const val TAG = "GmsContactSync"
        val privatePeopleContext: PrivatePeopleContext get() = PrivatePeopleContext.fromGmsVersionCode(org.microg.gms.common.Constants.GMS_VERSION_CODE)
        fun scope(mode: SyncMode): String {
            require(mode != SyncMode.OFF)
            return if (mode == SyncMode.TWO_WAY) PrivatePeopleScope.READWRITE.scope else PrivatePeopleScope.READONLY.scope
        }
        fun contactsToken(context: Context, account: Account, mode: SyncMode): String {
            check(mode != SyncMode.OFF)
            Log.i(TAG, "stage=authorization oauth2:" + scope(mode))
            val result = AccountManager.get(context).getAuthToken(account, "oauth2:" + scope(mode), null, false, null, null).result
            return result.getString(AccountManager.KEY_AUTHTOKEN)?.takeIf { it.isNotBlank() }
                ?: throw AuthenticatorException("Contacts authorization required")
        }
        private fun http() = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()
        private fun transport(http: OkHttpClient, token: String, origin: String) = HttpTransport { method, url, body ->
            require(url.startsWith(origin))
            val request = Request.Builder().url(url).header("Authorization", "Bearer $token")
                .method(method, body?.toRequestBody("application/json; charset=utf-8".toMediaType())).build()
            http.newCall(request).execute().use { response ->
                val result = java.io.ByteArrayOutputStream()
                response.body?.byteStream()?.use { input ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = input.read(buffer); if (count < 0) break
                        if (result.size() + count > 16 * 1024 * 1024) throw IOException("Contacts response too large")
                        result.write(buffer, 0, count)
                    }
                }
                HttpReply(response.code, result.toString("UTF-8"), response.header("Retry-After")?.toLongOrNull()?.coerceAtLeast(0) ?: 0)
            }
        }
        private fun photos(http: OkHttpClient) = PhotoTransport { url ->
            require(ContactPhotos.safeUrl(url))
            // Separate request, with no account bearer credentials on image hosts.
            val photoUrl = url.toHttpUrl().newBuilder().setQueryParameter("sz", "1024").build()
            http.newCall(Request.Builder().url(photoUrl).get().build()).execute().use { response ->
                if (response.code in listOf(403, 404)) throw UnreadableContact()
                if (!response.isSuccessful) throw ApiException(response.code)
                val body = response.body ?: throw UnreadableContact()
                if (body.contentLength() > ContactPhotos.MAX_BYTES) throw UnreadableContact()
                body.byteStream().use { input ->
                    val out = java.io.ByteArrayOutputStream(); val buffer = ByteArray(8192)
                    while (true) {
                        val count = input.read(buffer); if (count < 0) break
                        if (out.size() + count > ContactPhotos.MAX_BYTES) throw UnreadableContact()
                        out.write(buffer, 0, count)
                    }
                    out.toByteArray()
                }
            }
        }
        fun privateContactsApi(token: String, canCreate: () -> Boolean = { true },
            diagnostics: SyncDiagnostics? = null, canUpload: () -> Boolean = { false }): PrivatePeopleApi = http().let {
            val base = transport(it, token, PrivatePeopleApi.ORIGIN)
            // New/imported contacts upload only with the account's upload choice (developer fixture control).
            val gated = HttpTransport { method, url, body ->
                if (method == "POST" && url.substringBefore('?').endsWith("people/bulkInsertContacts") && !canCreate()) throw UploadDisabled()
                base.request(method, url, body)
            }
            PrivatePeopleApi(gated, privatePeopleContext, canUpload, "${android.os.Build.MANUFACTURER} - ${android.os.Build.MODEL}", diagnostics)
        }
        // Retained for an eventual separately registered public OAuth client.
        // Production account sync and activation never call this factory.
        fun contactsApi(token: String, canUpload: () -> Boolean): PeopleApi = http().let {
            PeopleApi(transport(it, token, PeopleApi.ORIGIN), canUpload, photos(it))
        }
    }
}
