/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.cast.framework.internal

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.ComponentName
import android.content.Intent
import com.google.android.gms.cast.framework.media.CastMediaOptions
import com.google.android.gms.cast.framework.media.IMediaNotificationService
import com.google.android.gms.cast.framework.media.NotificationOptions
import com.google.android.gms.common.internal.safeparcel.SafeParcelWriter
import com.google.android.gms.dynamic.ObjectWrapper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.cast.framework.readFields
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class MediaNotificationServiceImplTest {
    private val application = RuntimeEnvironment.getApplication()
    private val service = Robolectric.buildService(TestService::class.java).get()
    private val notificationManager = application.getSystemService(NotificationManager::class.java)
    private val targetActivity = ComponentName(application.packageName, "com.example.PlayerActivity")

    private fun options(activity: String? = targetActivity.className) = readFields(CastMediaOptions.CREATOR) { parcel ->
        val notificationOptions = readFields(NotificationOptions.CREATOR) { SafeParcelWriter.write(it, 5, activity, false) }
        SafeParcelWriter.write(parcel, 5, notificationOptions, 0, false)
    }

    private fun newService(options: CastMediaOptions? = options(), client: CastClient = CastClient()): IMediaNotificationService =
        client.module.newMediaNotificationServiceImpl(ObjectWrapper.wrap(service), client.castContext.wrappedThis, ObjectWrapper.wrap(service.resources), options)

    private fun receivers() = shadowOf(application).registeredReceivers.filter { it.intentFilter.hasAction(targetActivity.flattenToString()) }

    @Test
    fun channel() {
        newService().onCreate()
        val channel = notificationManager.getNotificationChannel("cast_media_notification")
        assertEquals("Cast", channel.name)
        assertEquals(NotificationManager.IMPORTANCE_LOW, channel.importance)
        assertFalse(channel.canShowBadge())
    }

    @Test
    fun notificationIsRemovedOnDestroy() {
        val mediaNotificationService = newService().apply { onCreate() }
        for (id in 1..2) notificationManager.notify(id, Notification.Builder(application, "cast_media_notification").build())
        mediaNotificationService.onDestroy()
        assertNull(shadowOf(notificationManager).getNotification(1))
        assertNotNull(shadowOf(notificationManager).getNotification(2))
    }

    @Test
    fun startCommand() {
        val mediaNotificationService = newService().apply { onCreate() }
        service.startForeground(1, Notification.Builder(application, "cast_media_notification").build())
        assertEquals(Service.START_STICKY, mediaNotificationService.onStartCommand(null, 0, 1))
        assertEquals(Service.START_STICKY, mediaNotificationService.onStartCommand(Intent("other"), 0, 2))
        assertFalse(shadowOf(service).isForegroundStopped)
        val update = Intent("com.google.android.gms.cast.framework.action.UPDATE_NOTIFICATION")
        assertEquals(Service.START_STICKY, mediaNotificationService.onStartCommand(update, 0, 3))
        assertTrue(shadowOf(service).isForegroundStopped)
    }

    @Test
    fun opensTargetActivity() {
        val mediaNotificationService = newService().apply { onCreate() }
        application.sendBroadcast(Intent(targetActivity.flattenToString()))
        idle()
        val started = shadowOf(application).nextStartedActivity
        assertEquals(targetActivity, started.component)
        assertEquals(Intent.FLAG_ACTIVITY_CLEAR_TOP, started.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP)

        mediaNotificationService.onDestroy()
        application.sendBroadcast(Intent(targetActivity.flattenToString()))
        idle()
        assertNull(shadowOf(application).nextStartedActivity)
        mediaNotificationService.onDestroy()
    }

    @Test
    fun noTargetActivity() {
        for (options in listOf(null, options(null), options(""), readFields(CastMediaOptions.CREATOR) {})) {
            val mediaNotificationService = newService(options)
            mediaNotificationService.onCreate()
            assertEquals(0, receivers().size)
            mediaNotificationService.onDestroy()
        }
    }

    @Test
    fun destroyedWithoutBeingCreated() = newService().onDestroy()

    @Test
    fun withoutCastContext() {
        val mediaNotificationService = CastDynamiteModuleImpl().newMediaNotificationServiceImpl(ObjectWrapper.wrap(service), null, null, options())
        mediaNotificationService.onCreate()
        assertEquals(1, receivers().size)
        mediaNotificationService.onDestroy()
        assertEquals(0, receivers().size)
    }

    @Test
    fun onBind() = assertNull(newService().onBind(Intent()))
}
