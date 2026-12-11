/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.mirroring

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle

/** Asks the user whether the screen may be captured. It shows nothing but the system's question. */
internal class CastMirroringConsentActivity : Activity(), MirroringController.Observer {
    private val controller by lazy { MirroringController.get(this) }
    private var mirroring: Mirroring? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Gone if something else was started meanwhile, or the process died.
        mirroring = controller.current?.takeIf { it.id == intent.getIntExtra(EXTRA_MIRRORING, 0) }
        if (mirroring == null) return finish()
        controller.observe(this)
        if (savedInstanceState == null) ask()
    }

    @Suppress("DEPRECATION")
    private fun ask() {
        val manager = getSystemService(MediaProjectionManager::class.java)
        val captureIntent = if (Build.VERSION.SDK_INT >= 34) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        startActivityForResult(captureIntent, REQUEST_CAPTURE)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val mirroring = mirroring
        if (requestCode == REQUEST_CAPTURE && mirroring != null && mirroring.end == null) {
            if (resultCode == RESULT_OK && data != null) CastMirroringForegroundService.start(this, mirroring, data)
            else controller.end(mirroring, MirroringEnd.DENIED)
            finish()
        }
    }

    override fun onMirroringChanged(mirroring: Mirroring) {
        if (mirroring == this.mirroring && mirroring.end != null) {
            @Suppress("DEPRECATION")
            finishActivity(REQUEST_CAPTURE)
            finish()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        controller.unobserve(this)
    }

    companion object {
        private const val REQUEST_CAPTURE = 1
        private const val EXTRA_MIRRORING = "mirroring"

        internal fun start(context: Context, mirroring: Mirroring) = context.startActivity(
            Intent(context, CastMirroringConsentActivity::class.java).putExtra(EXTRA_MIRRORING, mirroring.id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}
