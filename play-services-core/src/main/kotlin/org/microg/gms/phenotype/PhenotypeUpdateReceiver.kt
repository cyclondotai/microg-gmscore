/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.phenotype

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log

private const val TAG = "PhenotypeUpdateReceiver"

/**
 * Prompts cached Phenotype clients (Gboard, Google Home, Android Auto / Gearhead, and Google App /
 * GSA) to refresh their snapshots after a zero-reboot microG update (`MY_PACKAGE_REPLACED`) or
 * post-unlock boot (`BOOT_COMPLETED`, covering direct-boot-aware Gboard and ensuring Google Home /
 * Gearhead / GSA refresh cached snapshots after an OTA).
 *
 * `com.google.android.gms` declares `com.google.android.gms.permission.PHENOTYPE_UPDATE_BROADCAST`
 * (matching stock GMS) so Gearhead's static `PhenotypeUpdateBackgroundBroadcastReceiver` accepts
 * the broadcast and re-fetches its full snapshot (clearing stale cached flags on existing devices).
 *
 * On `MY_PACKAGE_REPLACED`, sends one immediate broadcast per target plus a single best-effort
 * follow-up after [FOLLOW_UP_DELAY_MS] via `goAsync()` to recover if a target was already running
 * a fetch against the prior APK and coalesced the immediate trigger. On `BOOT_COMPLETED`, sends
 * only the immediate broadcasts with no `goAsync()` hold so Android's ordered boot broadcast is
 * not delayed for downstream receivers.
 */
class PhenotypeUpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action !in TRIGGER_ACTIONS) return
        val appContext = context.applicationContext ?: context
        sendUpdates(appContext, action)
        if (action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            scheduleFollowUp(appContext, action)
        }
    }

    private fun scheduleFollowUp(context: Context, action: String) {
        val pendingResult = goAsync()
        val posted = Handler(Looper.getMainLooper()).postDelayed({
            try {
                sendUpdates(context, "$action/follow-up")
            } finally {
                pendingResult?.finish()
            }
        }, FOLLOW_UP_DELAY_MS)
        if (!posted) {
            pendingResult?.finish()
        }
    }

    private fun sendUpdates(context: Context, reason: String) {
        for ((targetPackage, phenotypeNamespace) in TARGETS) {
            sendUpdate(context, targetPackage, phenotypeNamespace, reason)
        }
    }

    private fun sendUpdate(context: Context, targetPackage: String, phenotypeNamespace: String, reason: String) {
        val update = Intent(ACTION_PHENOTYPE_UPDATE).apply {
            setPackage(targetPackage)
            putExtra(EXTRA_PACKAGE_NAME, phenotypeNamespace)
            putExtra(EXTRA_URGENT, true)
        }
        Log.d(TAG, "Notifying $targetPackage ($phenotypeNamespace) of Phenotype update ($reason)")
        try {
            context.sendBroadcast(update)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Failed to notify $targetPackage of Phenotype update ($reason)", e)
        }
    }

    companion object {
        const val ACTION_PHENOTYPE_UPDATE = "com.google.android.gms.phenotype.UPDATE"
        const val EXTRA_PACKAGE_NAME = "com.google.android.gms.phenotype.PACKAGE_NAME"
        const val EXTRA_URGENT = "com.google.android.gms.phenotype.URGENT"
        internal const val FOLLOW_UP_DELAY_MS = 1_500L
        private val TARGETS = listOf(
            GBOARD_PACKAGE to GBOARD_PHENOTYPE_PACKAGE,
            GOOGLE_HOME_PACKAGE to GOOGLE_HOME_PHENOTYPE_PACKAGE,
            GEARHEAD_PACKAGE to GEARHEAD_PACKAGE,
            GSA_PACKAGE to GSA_AUTO_LIBRARIES_DEVICE_PHENOTYPE_PACKAGE,
            GSA_PACKAGE to GSA_ASSISTANT_DEVICE_PHENOTYPE_PACKAGE,
        )
        private val TRIGGER_ACTIONS = setOf(
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_BOOT_COMPLETED,
        )
    }
}
