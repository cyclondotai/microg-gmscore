/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.constellation

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.microg.gms.auth.AuthPrefs
import org.microg.gms.common.Constants
import org.microg.gms.gcm.ACTION_GCM_REGISTER_ALL_ACCOUNTS
import org.microg.gms.gcm.GcmConstants

private const val TAG = "ConstellationIid"

/** The command of an Instance ID message (`RST`, `RST_FULL`, `SYNC`). */
internal const val EXTRA_IID_COMMAND = "CMD"

/**
 * Instance ID messages for Play services' own registration (`from=google.com/iid` with `CMD`, and
 * `from=gcm.googleapis.com/refresh`), which McsService delivers to the receivers of microG's own package. They reset
 * or drop the tokens [ConstellationIidTokens] hands to Google Messages, so Messages gets a working token on its next
 * request instead of one Google's servers already invalidated.
 *
 * Not exported: only McsService (same uid) delivers to it. Runs in `:persistent`, the process that holds
 * [ConstellationIidTokens] for Constellation and Asterism.
 */
class ConstellationIidEventReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != GcmConstants.ACTION_C2DM_RECEIVE) return
        val event = IidEvent.of(intent.getStringExtra(GcmConstants.EXTRA_FROM), intent.getStringExtra(EXTRA_IID_COMMAND)) ?: return
        Log.d(TAG, "Instance ID message: $event")
        val pending = goAsync()
        scope.launch {
            try {
                ConstellationIidTokens.get(context).onInstanceIdEvent(event)
                if (AuthPrefs.shouldReceiveTwoStepVerification(context) || AuthPrefs.allowedFindDevices(context)) {
                    // Refresh GmsCore's own 745476177629 registration, Chime, and CryptAuth immediately.
                    context.sendBroadcast(Intent(ACTION_GCM_REGISTER_ALL_ACCOUNTS).setPackage(Constants.GMS_PACKAGE_NAME))
                }
            } catch (e: Exception) {
                Log.w(TAG, "Instance ID message $event not applied", e)
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
