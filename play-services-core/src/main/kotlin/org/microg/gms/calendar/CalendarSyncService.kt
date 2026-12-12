/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.calendar

import org.microg.gms.cyclon.DeviceAccount
import android.accounts.*
import android.app.Service
import android.content.*
import android.os.Bundle
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.microg.gms.calendar.sync.*
import org.microg.gms.people.sync.*
import java.io.IOException
import java.util.concurrent.TimeUnit

class CalendarSyncService : Service() {
    private val adapter by lazy { object : AbstractThreadedSyncAdapter(this, true) {
        override fun onPerformSync(account: Account, extras: Bundle, authority: String,
            provider: ContentProviderClient, result: SyncResult) {
            val prefs = prepare(this@CalendarSyncService, account, extras) ?: return
            val twoWay = prefs.twoWay
            // Stepping aside for Google Calendar's adapter also stops a sync already running before our rows leave (CYC-2073):
            // the flag is set before the removal starts, and every store write refuses while it is set.
            fun active() = prefs.mayWrite && prefs.twoWay == twoWay && !Thread.currentThread().isInterrupted &&
                !CalendarHandover.steppedAside(this@CalendarSyncService)
            var token: String? = null
            try {
                token = calendarToken(this@CalendarSyncService, account, twoWay)
                val http = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
                    .callTimeout(45, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false).build()
                val api = GoogleCalendarApi(CalendarTransport { method, url, body, headers ->
                    if (!active()) throw SyncStopped()
                    require(method in setOf("GET", "POST", "PATCH", "DELETE"))
                    if (method != "GET" && !(twoWay && prefs.uploadsAllowed)) throw SyncStopped()
                    val builder = Request.Builder().url(url).header("Authorization", "Bearer $token")
                    headers.forEach { (key, value) ->
                        require(key.equals("If-Match", ignoreCase = true))
                        builder.header(key, value)
                    }
                    val request = builder.method(method, body?.toRequestBody("application/json; charset=utf-8".toMediaType())).build()
                    http.newCall(request).execute().use {
                        // Bound response memory before parsing. No raw response or token is logged.
                        val source = requireNotNull(it.body).source()
                        val buffer = okio.Buffer()
                        var total = 0L
                        while (true) {
                            val read = source.read(buffer, 8192)
                            if (read < 0) break
                            total += read
                            check(total <= 16 * 1024 * 1024)
                            if (!active()) throw SyncStopped()
                        }
                        HttpReply(it.code, buffer.readUtf8(), it.header("Retry-After")?.toLongOrNull()?.coerceAtLeast(0) ?: 0)
                    }
                })
                // The first sync after a hand-back also removes Google's adapter's copies once the calendar list is in (CYC-2073).
                val report = CalendarSync(api, AndroidCalendarStore(provider, account, prefs), ::active,
                    { active() && twoWay && prefs.uploadsAllowed }).sync()
                result.stats.numUpdates += report.events + report.uploaded
                result.stats.numConflictDetectedExceptions += report.conflicts + report.uncertain
                val refused = calendarRefused(report.failure)
                result.stats.numSkippedEntries += report.skipped + report.failedUploads + if (refused) report.failedCalendars else 0
                prefs.status = statusOf(report)
                if (report.skipped > 0) Log.w(TAG, "Calendar sync skipped ${report.skipped} unreadable events")
                if (report.failedUploads > 0) Log.w(TAG, "Calendar sync could not upload ${report.failedUploads} events")
                if (refused) Log.w(TAG, "Calendar sync skipped ${report.failedCalendars} calendars Google refused to list")
                if (report.conflicts == 0 && report.uncertain == 0 && (report.failure == null || refused)) prefs.lastSuccess = System.currentTimeMillis()
                // A calendar that failed otherwise: the others' counts above stand, and its error sets the status.
                if (!refused) report.failure?.let { throw it }
            } catch (e: CalendarRequestException) {
                if (e.status == 401) org.microg.gms.auth.invalidateAccountAuthToken(this@CalendarSyncService, account.type, token)
                val authorization = authorizationFailure(e)
                prefs.status = if (authorization) "authorization" else "network"
                if (authorization) result.stats.numAuthExceptions++ else result.stats.numIoExceptions++
                if (e.retryAfterSeconds > 0) result.delayUntil = System.currentTimeMillis()/1000 + e.retryAfterSeconds
            } catch (_: AuthenticatorException) {
                prefs.status = "authorization"; result.stats.numAuthExceptions++
            } catch (_: OperationCanceledException) {
                if (prefs.enabled) { prefs.status = "authorization"; result.stats.numAuthExceptions++ }
            } catch (_: IOException) {
                prefs.status = "network"; result.stats.numIoExceptions++
            } catch (_: SecurityException) {
                if (prefs.enabled) { prefs.status = "permission"; result.stats.numAuthExceptions++ }
            } catch (e: Exception) {
                // The kind only: no event content, account or token is logged.
                if (prefs.enabled && !Thread.currentThread().isInterrupted) {
                    Log.w(TAG, "Calendar sync could not apply a calendar: ${e.javaClass.simpleName}")
                    prefs.status = "local"; result.stats.numParseExceptions++
                }
            }
            // Changes Google Calendar's adapter left unsent at a hand-back stay on the phone; Calendar sync counts them (CYC-2073).
            runCatching { prefs.strandedChanges = AndroidCalendarStore(provider, account, prefs).strandedChanges() }
        }
    } }
    override fun onBind(intent: Intent) = adapter.syncAdapterBinder
    companion object {
        private const val TAG = "CyclonCalendarSync"
        /** Replaced by host tests, which have no WorkManager or Google Calendar app. */
        internal var handOver: (Context) -> Unit = { CalendarHandoverWorker.enqueue(it) }
        internal var wouldHandOver: (Context) -> Boolean = { CalendarHandover.wouldHandOver(it) }
        /**
         * What a sync of ours does before any network request: the preferences of an account to sync, or null when this sync
         * has nothing to do.
         *
         * A calendar permission grant sends no broadcast, but the Google Calendar app requests a sync when it starts and the
         * request reaches whichever adapter holds the slot: here ours notices Google's adapter can take over (CYC-2073). The
         * hand-over itself runs in [CalendarHandoverWorker], never on this sync thread: stepping aside cancels ours' syncs,
         * which interrupts this thread, and this sync must not schedule ours again afterwards.
         *
         * As the Google Calendar app's adapter does (CalendarSyncAdapterApiary): an initialization sync only marks the account
         * syncable, and Android then requests the real sync; an upload-only sync (a change on the phone) has nothing to send in
         * download only.
         */
        internal fun prepare(context: Context, account: Account, extras: Bundle): CalendarSyncPreferences? {
            if (runCatching { wouldHandOver(context) }.getOrDefault(false) &&
                runCatching { handOver(context) }.isSuccess) return null
            // Cyclon's device account is only for registration: nothing is synced for it (CYC-927).
            if (DeviceAccount.isDevice(context, account)) return null
            val prefs = CalendarSyncPreferences(context, account)
            // Stepping aside or aside: Google Calendar's adapter has, or is about to have, the slot.
            if (prefs.steppingAside || CalendarHandover.steppedAside(context)) return null
            prefs.ensureDefaults()
            if (extras.getBoolean(ContentResolver.SYNC_EXTRAS_INITIALIZE)) { prefs.initializeSyncable(); return null }
            if (!prefs.enabled) return null
            prefs.schedulePeriodic()
            if (extras.getBoolean(ContentResolver.SYNC_EXTRAS_UPLOAD) && !extras.getBoolean(ContentResolver.SYNC_EXTRAS_MANUAL) &&
                !prefs.twoWay) return null
            return prefs
        }
        /**
         * Google refused one calendar's events (events.list 403/404/410: a free/busy calendar the owner turned on, one
         * unshared meanwhile), while the calendar list and the other calendars synced: that calendar is skipped, sign-in is
         * fine. Only the account's authorization (a 401, a 403 for the token's scope or sign-in, which the engine throws) or
         * a 403 on the calendar list itself (thrown before any calendar) means authorization; rate limits are thrown too.
         */
        internal fun calendarRefused(failure: Exception?) = failure is CalendarRequestException && failure.status in 400..499 &&
            !failure.unauthorized && failure.status != 429 && !failure.rateLimited
        /** A thrown request error that reports "authorization" (and counts as an auth exception): the account's
         * authorization ([CalendarRequestException.unauthorized]) or a 403 of the calendar list that is no rate limit. */
        internal fun authorizationFailure(e: CalendarRequestException) = e.unauthorized || e.status == 403 && !e.rateLimited
        internal fun statusOf(report: CalendarReport): String = when {
            report.conflicts > 0 || report.uncertain > 0 -> "conflict"
            report.skipped > 0 || report.failedUploads > 0 || calendarRefused(report.failure) -> "partial"
            else -> "success"
        }
        const val SCOPE = "https://www.googleapis.com/auth/calendar.readonly"
        const val WRITE_SCOPE = "https://www.googleapis.com/auth/calendar"
        fun scope(twoWay: Boolean) = if (twoWay) WRITE_SCOPE else SCOPE
        fun calendarToken(context: Context, account: Account, twoWay: Boolean = false): String {
            val future = AccountManager.get(context).getAuthToken(account, "oauth2:${scope(twoWay)}", null, false, null, null)
            try {
                return future.getResult(45, TimeUnit.SECONDS).getString(AccountManager.KEY_AUTHTOKEN)?.takeIf { it.isNotBlank() }
                    ?: throw AuthenticatorException("Calendar authorization required")
            } finally { if (!future.isDone) future.cancel(true) }
        }
    }
}
