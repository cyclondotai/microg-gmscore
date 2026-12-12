/**
 * SPDX-FileCopyrightText: 2025 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.common

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.work.Data
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import org.microg.gms.contactkeys.ContactKeyStore
import java.util.concurrent.Executors

class PersistentTrustedReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "TrustedReceiver"
        private val cleanupExecutor by lazy {
            Executors.newSingleThreadExecutor { task -> Thread(task, "ContactKeysCleanup").apply { isDaemon = true } }
        }

        internal fun isPackageWipeBroadcast(intent: Intent?): Boolean {
            val action = intent?.action ?: return false
            return (action == Intent.ACTION_PACKAGE_REMOVED
                && intent.getBooleanExtra(Intent.EXTRA_DATA_REMOVED, false)
                && !intent.getBooleanExtra(Intent.EXTRA_REPLACING, false))
                || action == Intent.ACTION_PACKAGE_FULLY_REMOVED
                || action == Intent.ACTION_PACKAGE_DATA_CLEARED
        }
    }

    override fun onReceive(context: Context, intent: Intent?) {
        Log.d(TAG, "Package changed: $intent")
        val pkg = intent?.data?.schemeSpecificPart ?: return

        if (isPackageWipeBroadcast(intent)) {
            Log.d(TAG, "Package removed or data cleared: $pkg")
            val eventTimeMs = System.currentTimeMillis()
            val appContext = context.applicationContext
            val pendingResult = goAsync()
            cleanupExecutor.execute {
                try {
                    ContactKeyStore.clearForPackage(appContext, pkg, eventTimeMs)
                } catch (e: Exception) {
                    Log.w(TAG, "Immediate ContactKeys cleanup failed for $pkg", e)
                } finally {
                    pendingResult?.finish()
                }
            }
            val data = Data.Builder()
                .putString(PackageIntentOpWorker.PACKAGE_NAME, pkg)
                .putLong(PackageIntentOpWorker.EVENT_TIME_MS, eventTimeMs)
                .build()
            val request = OneTimeWorkRequestBuilder<PackageIntentOpWorker>()
                .setInputData(data)
                .build()
            WorkManager.getInstance(context).enqueue(request)
        }
    }

}