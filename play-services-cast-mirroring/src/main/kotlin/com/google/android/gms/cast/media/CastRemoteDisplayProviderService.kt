/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.cast.media

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.util.Log
import org.microg.gms.cast.mirroring.CastRemoteDisplayProvider
import org.microg.gms.cast.mirroring.MirroringController

/** The system binds this to list the devices that can be mirrored to. */
@Suppress("ClassName")
class CastRemoteDisplayProviderService_Persistent : Service() {
    private var provider: CastRemoteDisplayProvider? = null

    override fun onBind(intent: Intent): IBinder? {
        if (intent.action != "com.android.media.remotedisplay.RemoteDisplayProvider") return null
        return try {
            val provider = provider ?: CastRemoteDisplayProvider(this, MirroringController.get(this)).also { provider = it }
            provider.binder
        } catch (e: NoClassDefFoundError) {
            Log.w("CastMirroring", "No com.android.media.remotedisplay library", e)
            null
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        provider?.close()
        provider = null
    }
}
