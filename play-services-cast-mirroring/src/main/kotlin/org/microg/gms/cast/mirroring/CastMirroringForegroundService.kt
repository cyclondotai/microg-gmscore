/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.mirroring

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "CastMirroring"

/** Runs mirroring. The system only lets a foreground service capture the screen. */
class CastMirroringForegroundService : Service() {
    private val controller by lazy { MirroringController.get(this) }
    private val scope = MainScope()
    private var lastStartId = 0
    private var sessions = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (intent?.action == ACTION_STOP) {
            controller.stop()
        } else {
            val mirroring = controller.current?.takeIf { it.id == intent?.getIntExtra(EXTRA_MIRRORING, 0) }
            startForeground(NOTIFICATION_ID, notification(controller.current), FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            @Suppress("DEPRECATION")
            val permission = intent?.getParcelableExtra<Intent>(EXTRA_PERMISSION)
            if (mirroring != null && permission != null) {
                sessions++
                scope.launch { mirror(mirroring, permission) }.invokeOnCompletion {
                    sessions--
                    stopIfIdle()
                }
            }
        }
        stopIfIdle()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    private fun stopIfIdle() {
        if (sessions > 0) return
        stopForeground(STOP_FOREGROUND_REMOVE)
        // Does not stop it when it is about to be started again.
        stopSelf(lastStartId)
    }

    private suspend fun mirror(mirroring: Mirroring, permission: Intent) {
        if (mirroring.end != null) return
        var projection: MediaProjection? = null
        val job = currentCoroutineContext().job
        val observer = MirroringController.Observer {
            if (it == mirroring && it.end != null) {
                // Right away, even if the session takes a moment to end.
                projection?.stop()
                job.cancel()
            }
        }
        controller.observe(observer)
        try {
            projection = getSystemService(MediaProjectionManager::class.java).getMediaProjection(Activity.RESULT_OK, permission)
            projection.registerCallback(object : MediaProjection.Callback() {
                // The user stopped it, or the screen was locked.
                override fun onStop() = controller.end(mirroring, MirroringEnd.STOPPED)
            }, Handler(Looper.getMainLooper()))
            MirroringSession(mirroring.device, ScreenMedia(projection), PooledCastV2Channel.Factory(this)).run { displayId ->
                withContext(Dispatchers.Main) { controller.connected(mirroring, displayId) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Mirroring failed", e)
            controller.end(mirroring, MirroringEnd.FAILED)
        } finally {
            controller.unobserve(observer)
            projection?.stop()
            controller.end(mirroring, MirroringEnd.STOPPED)
            showEnd(mirroring)
        }
    }

    private fun showEnd(mirroring: Mirroring) {
        val text = when {
            mirroring.isConnected -> R.string.cast_mirroring_disconnected
            mirroring.end == MirroringEnd.FAILED -> R.string.cast_mirroring_failed
            else -> return
        }
        Toast.makeText(this, getString(text, mirroring.device.friendlyName), Toast.LENGTH_LONG).show()
    }

    private fun notification(mirroring: Mirroring?): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.cast_mirroring_channel), NotificationManager.IMPORTANCE_LOW)
        )
        val contentIntent = mirroring?.contentIntent
            ?: PendingIntent.getActivity(this, 0, Intent(Settings.ACTION_CAST_SETTINGS), PendingIntent.FLAG_IMMUTABLE)
        val stopIntent = PendingIntent.getService(this, 0, Intent(this, javaClass).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cast_mirroring)
            .setContentTitle(getString(R.string.cast_mirroring_title))
            .setContentText(mirroring?.device?.friendlyName)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(R.drawable.ic_cast_mirroring, getString(R.string.cast_mirroring_stop), stopIntent)
            .build()
    }

    companion object {
        private const val ACTION_STOP = "org.microg.gms.cast.mirroring.STOP"
        private const val EXTRA_MIRRORING = "mirroring"
        private const val EXTRA_PERMISSION = "permission"
        private const val CHANNEL_ID = "cast_mirroring"
        private const val NOTIFICATION_ID = 27

        /** @param permission to capture the screen, from the user */
        internal fun start(context: Context, mirroring: Mirroring, permission: Intent) {
            context.startForegroundService(
                Intent(context, CastMirroringForegroundService::class.java).putExtra(EXTRA_MIRRORING, mirroring.id).putExtra(EXTRA_PERMISSION, permission)
            )
        }
    }
}
