/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.serviceentitlement

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.telephony.SubscriptionManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowBinder
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowTelephony.ShadowSms
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class RcsEntitlementServiceTest {
    @Test fun messengerRequiresTheImageSmsUidAndDefaultRoleBeforeCheckingTheLine() {
        val uid = 13579
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            packageName = RcsEntitlement.PACKAGE
            applicationInfo = ApplicationInfo().apply {
                packageName = RcsEntitlement.PACKAGE
                this.uid = uid
                flags = ApplicationInfo.FLAG_SYSTEM
            }
        })
        val controller = Robolectric.buildService(RcsEntitlementService::class.java).create()
        val service = controller.get()
        val channel = Messenger(service.onBind(Intent()))
        val replies = LinkedBlockingQueue<Int>()
        val callback = Messenger(Handler(Looper.getMainLooper()) { message ->
            assertEquals(1, message.what)
            assertTrue(message.data.getString("proof") == null)
            replies.offer(message.arg1)
        })
        fun request(caller: Int, default: String) {
            ShadowBinder.setCallingUid(caller)
            ShadowSms.setDefaultSmsPackage(default)
            channel.send(Message.obtain(null, 1, SubscriptionManager.INVALID_SUBSCRIPTION_ID, 0).apply {
                data.putParcelable("network", ShadowNetwork.newInstance(4))
                replyTo = callback
            })
            shadowOf(Looper.getMainLooper()).idle()
        }
        try {
            request(uid + 1, RcsEntitlement.PACKAGE)
            request(uid, "another.sms.app")
            request(uid, RcsEntitlement.PACKAGE)
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (replies.isEmpty() && System.nanoTime() < end) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            assertEquals(listOf(ServiceEntitlementStatusCodes.INVALID_SUBSCRIPTION_ID), replies.toList())
        } finally {
            service.onUnbind(Intent())
            controller.destroy()
        }
    }
}
