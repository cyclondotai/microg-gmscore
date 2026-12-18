/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.serviceentitlement

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.PersistableBundle
import android.telephony.CarrierConfigManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import org.junit.After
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
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowSubscriptionManager.SubscriptionInfoBuilder
import org.robolectric.shadows.ShadowTelephony.ShadowSms
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class RcsEntitlementServiceTest {
    @After fun tearDown() {
        ShadowBinder.reset()
    }

    private fun challengeForIdentity(identity: String): String {
        val icc = EapAka.parseIccResponse(AkaVectors.ICC_SUCCESS) as EapAka.IccResult.Success
        val keys = EapAka.deriveKeys(identity, icc.ik, icc.ck)
        val raw = Base64.getDecoder().decode(AkaVectors.CHALLENGE)
        val parsed = EapAka.parseChallenge(raw)
        val signed = raw.copyOf().apply {
            fill(0, parsed.macOffset, parsed.macOffset + 16)
            val mac = Mac.getInstance("HmacSHA1").run {
                init(SecretKeySpec(keys.kAut, "HmacSHA1"))
                doFinal(this@apply)
            }
            mac.copyInto(this, parsed.macOffset, 0, 16)
        }
        return Base64.getEncoder().encodeToString(signed)
    }

    private fun setupMessagingCaller(uid: Int) {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app.packageManager).installPackage(PackageInfo().apply {
            packageName = RcsEntitlement.PACKAGE
            applicationInfo = ApplicationInfo().apply {
                packageName = RcsEntitlement.PACKAGE
                this.uid = uid
                flags = ApplicationInfo.FLAG_SYSTEM
            }
        })
        ShadowBinder.setCallingUid(uid)
        ShadowSms.setDefaultSmsPackage(RcsEntitlement.PACKAGE)
    }

    private fun setupSimAndWifi(subId: Int, operator: String, imsi: String, carrierConfigUrl: String?) {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app.getSystemService(SubscriptionManager::class.java)).setActiveSubscriptionInfos(
            SubscriptionInfoBuilder.newBuilder()
                .setId(subId)
                .setIccId("8914800000000000001")
                .buildSubscriptionInfo()
        )
        val telephony = app.getSystemService(TelephonyManager::class.java)
        shadowOf(telephony).apply {
            setReadPhoneStatePermission(true)
            setSubscriberId(imsi)
            setSimOperator(operator)
            setIccAuthentication(AkaVectors.ICC_SUCCESS)
            setTelephonyManagerForSubscriptionId(subId, telephony)
        }
        val carrierBundle = PersistableBundle().apply {
            if (carrierConfigUrl != null) {
                putBoolean(CarrierConfigManager.KEY_CARRIER_CONFIG_APPLIED_BOOL, true)
                putString(CarrierConfigManager.ImsServiceEntitlement.KEY_ENTITLEMENT_SERVER_URL_STRING, carrierConfigUrl)
            }
        }
        shadowOf(app.getSystemService(CarrierConfigManager::class.java)).setConfigForSubId(subId, carrierBundle)
        val network = ShadowNetwork.newInstance(4)
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(app.getSystemService(ConnectivityManager::class.java)).setNetworkCapabilities(network, caps)
    }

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

    @Test fun perLineTs43BundleExtrasReachServiceRequestAndOverrideCarrierConfig() {
        val uid = 13580
        val subId = 1
        val operator = "311480"
        val imsi = "311480123456789"
        val ecs = "https://test-ecs.example.invalid/ts43"
        val realm = "test-realm.example.invalid"
        val version = "9.0"
        val expectedIdentity = "0$imsi@$realm.mnc480.mcc311.3gppnetwork.org"

        setupMessagingCaller(uid)
        setupSimAndWifi(subId, operator, imsi, carrierConfigUrl = "https://carrier-config.example.test/ignored")

        val transport = FakeTransport(
            eapRelay(challengeForIdentity(expectedIdentity)),
            xmlConfiguration("svc-auth-token"),
            Ts43HttpResponse(
                200,
                CONTENT_TYPE_JSON,
                """{"ap2014":{"TemporaryToken":"svc-temp-tok","OperationResult":1,"OperationTargets":"GetSubscriberInfo"}}""",
            ),
        )
        val controller = Robolectric.buildService(RcsEntitlementService::class.java).create()
        val service = controller.get()
        service.transportForTesting = transport
        val channel = Messenger(service.onBind(Intent()))
        val replies = LinkedBlockingQueue<Pair<Int, String?>>()
        val callback = Messenger(Handler(Looper.getMainLooper()) { message ->
            replies.offer(message.arg1 to message.data.getString("proof"))
        })
        try {
            channel.send(Message.obtain(null, 1, subId, 0).apply {
                data.putParcelable("network", ShadowNetwork.newInstance(4))
                data.putString(RcsEntitlementService.EXTRA_TS43_ECS_URL, ecs)
                data.putString(RcsEntitlementService.EXTRA_TS43_EAP_AKA_REALM, realm)
                data.putString(RcsEntitlementService.EXTRA_TS43_ENTITLEMENT_VERSION, version)
                replyTo = callback
            })
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (replies.isEmpty() && System.nanoTime() < end) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            assertEquals(listOf(0 to "svc-temp-tok"), replies.toList())
            assertEquals(3, transport.requests.size)
            assertTrue(transport.requests[0].url.startsWith("$ecs?"))
            val q0 = queryOf(transport.requests[0].url).toMap()
            assertEquals(expectedIdentity, q0["EAP_ID"])
            assertEquals(version, q0["entitlement_version"])
            assertEquals(ecs, transport.requests[1].url)
            assertTrue(transport.requests[2].url.startsWith("$ecs?"))
            assertEquals(version, queryOf(transport.requests[2].url).toMap()["entitlement_version"])
        } finally {
            service.onUnbind(Intent())
            controller.destroy()
        }
    }

    @Test fun untrustedTs43BundleExtraFailsClosedAndNoFixedCarrierAssumptions() {
        val uid = 13581
        val subId = 2
        val operator = "311480"
        val imsi = "311480123456789"

        setupMessagingCaller(uid)
        setupSimAndWifi(subId, operator, imsi, carrierConfigUrl = "https://carrier-config.example.test/valid")

        val transport = FakeTransport()
        val controller = Robolectric.buildService(RcsEntitlementService::class.java).create()
        val service = controller.get()
        service.transportForTesting = transport
        val channel = Messenger(service.onBind(Intent()))
        val replies = LinkedBlockingQueue<Pair<Int, Int>>()
        val callback = Messenger(Handler(Looper.getMainLooper()) { message ->
            replies.offer(message.what to message.arg1)
        })
        fun sendAndAwait(what: Int, fill: android.os.Bundle.() -> Unit): Pair<Int, Int> {
            channel.send(Message.obtain(null, what, subId, 0).apply {
                data.putParcelable("network", ShadowNetwork.newInstance(4))
                data.fill()
                replyTo = callback
            })
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (replies.isEmpty() && System.nanoTime() < end) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            return replies.poll() ?: error("Timed out waiting for reply to what=$what")
        }
        try {
            // 1. Untrusted MobileConfig ts43_ecs_url fails closed with INVALID_ES_URL (no fallback to CarrierConfig)
            assertEquals(
                1 to ServiceEntitlementStatusCodes.INVALID_ES_URL,
                sendAndAwait(1) {
                    putString(RcsEntitlementService.EXTRA_TS43_ECS_URL, "http://evil.example.invalid/ts43")
                },
            )
            // 2. Loopback IP in PROVISION_JIBE (allow_otp_fallback=false) fails closed with INVALID_ES_URL
            assertEquals(
                2 to ServiceEntitlementStatusCodes.INVALID_ES_URL,
                sendAndAwait(2) {
                    putBoolean("allow_otp_fallback", false)
                    putString(RcsEntitlementService.EXTRA_TS43_ECS_URL, "https://127.0.0.1/ts43")
                },
            )
            // 3. No CarrierConfig URL and no MobileConfig URL for Verizon 311480 -> INVALID_ES_URL (no fixed carrier assumptions)
            setupSimAndWifi(subId, operator, imsi, carrierConfigUrl = null)
            assertEquals(
                2 to ServiceEntitlementStatusCodes.INVALID_ES_URL,
                sendAndAwait(2) {
                    putBoolean("allow_otp_fallback", false)
                },
            )
            assertTrue("No network request may be sent on rejected/missing TS.43 endpoints", transport.requests.isEmpty())
        } finally {
            service.onUnbind(Intent())
            controller.destroy()
        }
    }
}
