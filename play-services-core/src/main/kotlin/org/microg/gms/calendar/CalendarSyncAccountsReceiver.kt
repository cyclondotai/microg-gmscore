/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.calendar

import org.microg.gms.cyclon.DeviceAccount
import android.accounts.Account
import android.accounts.AccountManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Calendar sync defaults on, download only, for every visible Google account without a saved choice, including accounts
 * that existed before this update; and who keeps the calendar in sync is decided again (CYC-2073). An app targeting
 * Android 8+ gets only the exempt package broadcasts in its manifest: PACKAGE_FULLY_REMOVED and PACKAGE_DATA_CLEARED (which
 * revokes the app's permissions). Install, enable, disable and permission changes reach ours otherwise: the Google Calendar
 * app requests a sync when it starts, which reaches ours while ours holds the slot, and [CalendarHandoverWorker] checks
 * hourly while Google's adapter holds it. The decision runs in [CalendarHandoverWorker], not within this broadcast: a
 * hand-over waits up to [CalendarHandover.settleMillis] for Android to give the slot away.
 */
class CalendarSyncAccountsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val accounts = intent.action in setOf(AccountManager.LOGIN_ACCOUNTS_CHANGED_ACTION, Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)
        val googleCalendar = intent.action in setOf(Intent.ACTION_PACKAGE_FULLY_REMOVED, Intent.ACTION_PACKAGE_DATA_CLEARED) &&
            intent.data?.schemeSpecificPart == CalendarHandover.GOOGLE_CALENDAR
        if (!accounts && !googleCalendar) return
        val pending = goAsync()
        worker.execute {
            try {
                if (accounts) runCatching { applyDefaults(context) }
                runCatching { CalendarHandoverWorker.enqueue(context) }
            } finally { pending.finish() }
        }
    }
    companion object {
        private val worker = Executors.newSingleThreadExecutor()
        /** The accounts the default applies to: never Cyclon's device account, even while a test phone shows it. */
        fun defaultAccounts(context: Context): List<Account> =
            AccountManager.get(context).getAccountsByType("com.google").filterNot { DeviceAccount.isDevice(context, it) }
        /** Records the default of each account ([CalendarSyncPreferences.ensureDefaults]). A two-way account whose calendars'
         * access levels were not written from Google's list since (an update from the download-only default stored them all
         * read-only) syncs now, following Android's sync switches, so they turn writable without waiting for the hourly sync. */
        fun applyDefaults(context: Context) {
            val aside = CalendarHandover.steppedAside(context)
            for (account in defaultAccounts(context)) {
                val prefs = CalendarSyncPreferences(context, account)
                prefs.ensureDefaults()
                if (!aside && prefs.enabled && prefs.twoWay && !prefs.accessFresh) prefs.refreshAfterTransfer()
            }
        }
    }
}

/** While Google Calendar's adapter holds the slot ours runs no sync, so this notices when it can no longer sync (hourly).
 * One-time runs decide again for a sync of ours, a broadcast, after boot or for an unclaimed retry. */
class CalendarHandoverWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    // Periodic work an earlier build enqueued carries no input: it is the hourly check.
    override fun doWork(): Result { evaluate(applicationContext, hourly = inputData.getBoolean(HOURLY, true)); return Result.success() }
    companion object {
        private const val NAME = "calendar-handover"
        private const val ONCE = "calendar-handover-once"
        private const val HOURLY = "hourly"
        /** [CalendarHandover.evaluate], with the hourly check scheduled while Google's adapter holds the slot: before ours
         * disables itself, so a process death in between still leaves a check that decides again. A later decision it asks
         * for (after boot, an unclaimed retry) is a one-time run. Never on a sync thread of ours. */
        fun evaluate(context: Context, hourly: Boolean = false): CalendarHandover.Owner {
            val work = WorkManager.getInstance(context)
            fun schedule() = work.enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<CalendarHandoverWorker>(1, TimeUnit.HOURS).build()).result.get()
            val owner = CalendarHandover.evaluate(context, hourly, { delay -> enqueue(context, delay) }) { schedule() }
            if (owner == CalendarHandover.Owner.GOOGLE) schedule() else work.cancelUniqueWork(NAME)
            return owner
        }
        /** A one-time [evaluate] after [delayMillis], replacing one already waiting; at once (expedited where Android has
         * expedited jobs) without a delay. */
        fun enqueue(context: Context, delayMillis: Long = 0) {
            val request = OneTimeWorkRequestBuilder<CalendarHandoverWorker>().setInputData(workDataOf(HOURLY to false))
            if (delayMillis > 0) request.setInitialDelay(delayMillis, TimeUnit.MILLISECONDS)
            // Below Android 12 an expedited Worker would need a foreground notification.
            else if (Build.VERSION.SDK_INT >= 31) request.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            WorkManager.getInstance(context).enqueueUniqueWork(ONCE, ExistingWorkPolicy.REPLACE, request.build())
        }
    }
}
