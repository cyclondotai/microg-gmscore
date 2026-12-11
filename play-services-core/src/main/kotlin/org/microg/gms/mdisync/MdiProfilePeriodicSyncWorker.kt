/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.mdisync

import android.accounts.AccountManager
import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.microg.gms.auth.AuthConstants
import org.microg.gms.cyclon.DeviceAccount
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "MdiPeriodicSync"

/**
 * Daily periodic refresh for Google account MDI profiles (matches stock GMS `jhan` daily cadence)
 * so remote profile/photo changes propagate even without an app force-sync or check-in.
 */
class MdiProfilePeriodicSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : Worker(appContext, params) {

    override fun doWork(): Result {
        val accounts = runCatching {
            DeviceAccount.visible(
                applicationContext,
                AccountManager.get(applicationContext).getAccountsByType(AuthConstants.DEFAULT_ACCOUNT_TYPE)
            )
        }.getOrNull().orEmpty()
        var anyFailed = false
        for (account in accounts) {
            try {
                MdiProfileSyncManager.syncAccount(
                    context = applicationContext,
                    account = account,
                    refreshRemote = true
                )
            } catch (t: Throwable) {
                anyFailed = true
                Log.w(TAG, "Periodic MDI profile sync failed for an account", t)
            }
        }
        return if (anyFailed && runAttemptCount < 2) Result.retry() else Result.success()
    }

    companion object {
        internal const val UNIQUE_WORK_NAME = "microg-mdi-profile-periodic-sync"
        private const val REFRESH_INTERVAL_HOURS = 24L
        private val scheduledOnce = AtomicBoolean(false)

        @JvmStatic
        fun schedule(context: Context) {
            if (!scheduledOnce.compareAndSet(false, true)) return
            val appContext = context.applicationContext ?: context
            runCatching {
                val constraints = Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
                val request = PeriodicWorkRequestBuilder<MdiProfilePeriodicSyncWorker>(
                    REFRESH_INTERVAL_HOURS,
                    TimeUnit.HOURS
                )
                    .setConstraints(constraints)
                    .build()
                WorkManager.getInstance(appContext).enqueueUniquePeriodicWork(
                    UNIQUE_WORK_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    request
                )
            }.onFailure {
                scheduledOnce.set(false)
                // Host unit tests may not initialize WorkManager; keep non-fatal.
                Log.d(TAG, "Unable to schedule periodic MDI profile sync: ${it.message}")
            }
        }
    }
}
