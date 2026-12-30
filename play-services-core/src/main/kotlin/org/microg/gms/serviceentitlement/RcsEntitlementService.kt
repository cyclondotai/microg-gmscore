/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.serviceentitlement

import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.provider.Telephony
import android.telephony.CarrierConfigManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.util.Log
import org.microg.gms.serviceentitlement.ServiceEntitlementStatusCodes.INVALID_ES_URL
import org.microg.gms.serviceentitlement.ServiceEntitlementStatusCodes.INVALID_SUBSCRIPTION_ID
import org.microg.gms.serviceentitlement.ServiceEntitlementStatusCodes.MALFORMED_HTTP_RESPONSE
import org.microg.gms.serviceentitlement.ServiceEntitlementStatusCodes.SERVICE_NOT_AVAILABLE
import java.io.IOException
import java.net.HttpURLConnection
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Explicit bind from Cyclon Messaging. The Google-compatible service 359 has a separate caller policy. */
class RcsEntitlementService : Service() {
    private val worker = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean()
    @Volatile private var bound = false
    @Volatile private var active: HttpURLConnection? = null

    override fun onBind(intent: Intent) = Messenger(Handler(Looper.getMainLooper()) { request ->
        if (request.what == ACQUIRE && bound) handle(request)
        true
    }).binder.also { bound = true }

    override fun onUnbind(intent: Intent): Boolean {
        bound = false
        active?.let { connection -> Thread { connection.disconnect() }.start() }
        return false
    }

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun allowed(uid: Int): Boolean = try {
        // MATCH_SYSTEM_ONLY also accepts a package-manager-verified update of the image package.
        packageManager.getPackageUid(RcsEntitlement.PACKAGE, PackageManager.MATCH_SYSTEM_ONLY) == uid &&
                Telephony.Sms.getDefaultSmsPackage(this) == RcsEntitlement.PACKAGE
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    private fun handle(request: Message) {
        val reply = request.replyTo ?: return
        val uid = request.sendingUid
        if (!allowed(uid)) return
        val sub = request.arg1
        val network = request.data.getParcelable("network", Network::class.java) ?: return
        if (!busy.compareAndSet(false, true)) return reply.result(SERVICE_NOT_AVAILABLE)
        worker.execute {
            try {
                verify(uid, sub, network, reply)
            } catch (failure: RcsEntitlement.Failure) {
                Log.w(TAG, "TS.43 failed: stage=${failure.stage} status=${failure.statusCode} http=${failure.httpStatus} method=${failure.method} retryAfter=${failure.retryAfterSeconds}")
                reply.result(failure.statusCode, failure.httpStatus, failure.stage, failure = failure)
            } catch (e: Exception) {
                Log.w(TAG, "TS.43 failed unexpectedly: ${e.javaClass.simpleName}")
                reply.result(SERVICE_NOT_AVAILABLE)
            } finally {
                active = null
                busy.set(false)
            }
        }
    }

    private fun ownVersionName(): String = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionName
    }.getOrNull().orEmpty()

    @Suppress("DEPRECATION") // The keyed overload of getConfigForSubId requires API 34.
    private fun verify(uid: Int, sub: Int, network: Network, reply: Messenger) {
        val subscriptions = getSystemService(SubscriptionManager::class.java)!!
        val connectivity = getSystemService(ConnectivityManager::class.java)!!
        fun activeInfo() = try {
            subscriptions.getActiveSubscriptionInfo(sub)
        } catch (_: SecurityException) {
            null
        }
        fun current(): Boolean {
            if (!bound || !allowed(uid) || sub != SubscriptionManager.getDefaultSmsSubscriptionId()) return false
            if (activeInfo() == null) return false
            val caps = connectivity.getNetworkCapabilities(network) ?: return false
            return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                            sub == SubscriptionManager.getActiveDataSubscriptionId())
        }

        val info = activeInfo()
        if (!current() || info == null) return reply.result(INVALID_SUBSCRIPTION_ID)
        val phone = getSystemService(TelephonyManager::class.java)!!.createForSubscriptionId(sub)
        val config = try {
            getSystemService(CarrierConfigManager::class.java)!!.getConfigForSubId(sub)
        } catch (_: SecurityException) {
            return reply.result(SERVICE_NOT_AVAILABLE)
        }
        if (!CarrierConfigManager.isConfigForIdentifiedCarrier(config)) return reply.result(INVALID_ES_URL)
        val url = config?.getString(CarrierConfigManager.ImsServiceEntitlement.KEY_ENTITLEMENT_SERVER_URL_STRING)
        val server = RcsEntitlement.server(phone.simOperator, url) ?: return reply.result(INVALID_ES_URL)
        val transport = UrlConnectionTransport { target ->
            val connection = network.openConnection(target) as HttpURLConnection
            active = connection
            if (!current()) throw IOException("Line changed")
            connection
        }
        val token = RcsEntitlement.acquire(
            TelephonyTs43Sim(phone), server, transport,
            Build.MANUFACTURER, Build.MODEL, Build.VERSION.RELEASE,
            userAgentAppVersion = ownVersionName(),
            iccid = info.iccId.orEmpty(),
        )
        if (!current()) return reply.result(INVALID_SUBSCRIPTION_ID)
        if (token == null) return reply.result(MALFORMED_HTTP_RESPONSE, stage = TemporaryTokenFlow.STAGE_TEMPORARY_TOKEN)
        Log.d(TAG, "TS.43 temporary token acquired")
        reply.result(0, token = token)
    }

    private fun Messenger.result(
        status: Int, http: Int = -1, stage: Int = 0, token: String? = null, failure: RcsEntitlement.Failure? = null,
    ) {
        try {
            send(Message.obtain(null, ACQUIRE, status, http).apply {
                data.putInt("stage", stage)
                failure?.method?.let { data.putString("method", it) }
                failure?.retryAfterSeconds?.let { data.putLong("retryAfterSeconds", it) }
                if (token != null) data.putString("proof", token)
            })
        } catch (_: RemoteException) {
            // The requesting line closed.
        }
    }

    private companion object {
        const val TAG = "GmsRcsEntitlement"
        const val ACQUIRE = 1
    }
}
