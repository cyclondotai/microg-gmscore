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
import com.google.android.gms.droidguard.internal.DroidGuardResultsRequest
import kotlinx.coroutines.runBlocking
import org.microg.gms.constellation.ConstellationIidTokens
import org.microg.gms.droidguard.DroidGuardClientTrace
import org.microg.gms.droidguard.DroidGuardResponseFrame
import org.microg.gms.droidguard.GuardCallback
import org.microg.gms.droidguard.Utils as DroidGuardUtils
import org.microg.gms.droidguard.core.DroidGuardPreferences
import org.microg.gms.droidguard.core.HardwareAttestationBlockingProvider
import org.microg.gms.droidguard.core.NetworkHandleProxyFactory
import org.microg.gms.droidguard.core.SerialUnflaky
import org.microg.gms.droidguard.core.ServiceCallProxy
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
        if ((request.what == ACQUIRE || request.what == PROVISION_JIBE) && bound) handle(request)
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
        val what = request.what
        val sub = request.arg1
        val opts = request.data
        val network = opts.getParcelable("network", Network::class.java) ?: return
        if (!busy.compareAndSet(false, true)) return reply.result(SERVICE_NOT_AVAILABLE, what = what)
        worker.execute {
            try {
                if (what == PROVISION_JIBE) {
                    provisionJibe(uid, sub, network, opts, reply)
                } else {
                    verify(uid, sub, network, reply)
                }
            } catch (failure: RcsEntitlement.Failure) {
                Log.w(TAG, "TS.43 failed: stage=${failure.stage} status=${failure.statusCode} http=${failure.httpStatus} method=${failure.method} retryAfter=${failure.retryAfterSeconds}")
                reply.result(failure.statusCode, failure.httpStatus, failure.stage, failure = failure, what = what)
            } catch (e: Exception) {
                Log.w(TAG, "RCS provisioning failed: ${e.javaClass.simpleName}: ${e.message}")
                reply.result(SERVICE_NOT_AVAILABLE, what = what, summary = "${e.javaClass.simpleName}: ${e.message}")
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

    @Suppress("DEPRECATION") // The keyed overload of getConfigForSubId requires API 34.
    private fun provisionJibe(uid: Int, sub: Int, network: Network, opts: android.os.Bundle, reply: Messenger) {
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
        if (!current() || info == null) return reply.result(INVALID_SUBSCRIPTION_ID, what = PROVISION_JIBE)
        val phone = getSystemService(TelephonyManager::class.java)!!.createForSubscriptionId(sub)
        val sim = TelephonyTs43Sim(phone)
        val operator = sim.simOperator().orEmpty()
        val acsOverride = opts.getString("acs_url")?.takeIf { it.isNotBlank() }
        val acsBase = if (acsOverride != null) {
            JibeProvisioning.overrideAcsUrl(acsOverride) ?: return reply.result(INVALID_ES_URL, what = PROVISION_JIBE)
        } else {
            JibeProvisioning.acsUrl(operator) ?: return reply.result(INVALID_ES_URL, what = PROVISION_JIBE)
        }
        val config = try {
            getSystemService(CarrierConfigManager::class.java)!!.getConfigForSubId(sub)
        } catch (_: SecurityException) {
            return reply.result(SERVICE_NOT_AVAILABLE, what = PROVISION_JIBE)
        }
        if (!CarrierConfigManager.isConfigForIdentifiedCarrier(config)) return reply.result(INVALID_ES_URL, what = PROVISION_JIBE)
        val esUrl = config?.getString(CarrierConfigManager.ImsServiceEntitlement.KEY_ENTITLEMENT_SERVER_URL_STRING)
        val ts43Server = RcsEntitlement.server(operator, esUrl) ?: return reply.result(INVALID_ES_URL, what = PROVISION_JIBE)

        val transport = UrlConnectionTransport { target ->
            val connection = network.openConnection(target) as HttpURLConnection
            active = connection
            if (!current()) throw IOException("Line changed")
            connection
        }

        val includeIidS1 = opts.getBoolean("iid_s1", false)
        val includeIidS2 = opts.getBoolean("iid_s2", false)
        val iidToken = if (includeIidS1 || includeIidS2) {
            try {
                runBlocking { ConstellationIidTokens.get(this@RcsEntitlementService).token(JIBE_IID_PROJECT).token }
            } catch (e: Exception) {
                Log.w(TAG, "Constellation IID token unavailable: ${e.javaClass.simpleName}: ${e.message}")
                ""
            }
        } else ""
        val instanceIdToken = if (opts.getBoolean("include_instance_id", true)) {
            try {
                runBlocking { ConstellationIidTokens.get(this@RcsEntitlementService).token(JIBE_GCM_SENDER).token }
            } catch (e: Exception) {
                Log.w(TAG, "GCM instance_id_token unavailable: ${e.javaClass.simpleName}: ${e.message}")
                ""
            }
        } else ""
        val includeImei = opts.getBoolean("include_imei", false)
        val fullImsi = opts.getBoolean("full_imsi", false)
        val dgPkg = opts.getString("dg_pkg")?.takeIf { it.isNotBlank() } ?: ServiceEntitlementPolicy.MESSAGES_PACKAGE
        val gid1 = opts.getString("gid1") ?: sim.groupIdLevel1().orEmpty()
        val imei = if (includeImei) runCatching { sim.imei().orEmpty() }.getOrDefault("") else ""
        val device = JibeProvisioning.DeviceParams(
            simOperator = operator,
            imsi = sim.subscriberId().orEmpty(),
            gid1 = gid1,
            vendor = Build.MANUFACTURER,
            model = Build.MODEL,
            release = Build.VERSION.RELEASE,
            imei = imei,
            instanceIdToken = instanceIdToken,
            fullImsi = fullImsi,
            imsiMode = opts.getString("imsi_mode").orEmpty(),
            smsPort = opts.getString("sms_port")?.takeIf { it.isNotBlank() } ?: "0",
            rcsProfile = opts.getString("rcs_profile")?.takeIf { it.isNotBlank() } ?: "UP_T",
            rcsVersion = opts.getString("rcs_version")?.takeIf { it.isNotBlank() } ?: "5.1B",
            consentVersion = opts.getString("consent_version").orEmpty(),
            supportedProvisioningTypes = opts.getString("supported_provisioning_types").orEmpty(),
            dgPackage = dgPkg,
        )
        val iccid = info.iccId.orEmpty()
        val gmsVersion = ownVersionName()
        val frameDg = opts.getBoolean("frame_dg", true)
        val dgB64 = opts.getString("dg_b64").orEmpty()

        val result = JibeProvisioning.provision(
            acsBase = acsBase,
            device = device,
            iidToken = iidToken,
            transport = transport,
            acquireTempToken = {
                RcsEntitlement.acquire(
                    sim, ts43Server, transport,
                    Build.MANUFACTURER, Build.MODEL, Build.VERSION.RELEASE,
                    userAgentAppVersion = gmsVersion,
                    iccid = iccid,
                ) ?: throw IOException("Empty TS.43 temporary token")
            },
            runDroidGuard = { bindingMap ->
                runDroidGuardRcsProvisioning(dgPkg, bindingMap, frameDg, dgB64)
            },
            includeIidOnStep1 = includeIidS1,
            includeIidOnStep2 = includeIidS2,
        )
        val fullSummary = "step1=${result.step1Http} step2=${result.step2Http} challenge=${result.hasChallenge}\ndiag: ${result.diag} frameDg=$frameDg dgB64=$dgB64\n${result.summary}"
        Log.i(TAG, "Jibe result: $fullSummary")
        reply.result(
            status = if (result.step2Http == 200) 0 else SERVICE_NOT_AVAILABLE,
            http = if (result.step2Http != -1) result.step2Http else result.step1Http,
            what = PROVISION_JIBE,
            summary = fullSummary,
        )
    }

    private fun runDroidGuardRcsProvisioning(
        pkg: String,
        bindingMap: Map<String, String>,
        frameDg: Boolean,
        dgB64: String,
    ): String {
        HardwareAttestationBlockingProvider.ensureEnabled(DroidGuardPreferences.isHardwareAttestationBlocked(this))
        SerialUnflaky.fetch()
        ServiceCallProxy.maySetBlockDumpForService(this, "SurfaceFlinger")
        ServiceCallProxy.maySetBlockDumpForService(this, "thermalservice")
        ServiceCallProxy.maySetBlockDumpForService(this, "activity")
        val trace = DroidGuardClientTrace.start()
        val request = DroidGuardResultsRequest().setOpenHandles(1)
        val factory = NetworkHandleProxyFactory(this)
        val handle = factory.createHandle(pkg, "rcs_provisioning", GuardCallback(this, pkg), request)
        try {
            if (!handle.init()) throw IOException("DroidGuard init failed for rcs_provisioning")
            val rb = runCatching { handle.handle.javaClass.getDeclaredMethod("rb").invoke(handle.handle) }.getOrNull()
            trace.record(DroidGuardClientTrace.INIT_END)
            trace.record(DroidGuardClientTrace.SNAPSHOT_START)
            val rawBytes = handle.handle::class.java
                .getDeclaredMethod("ss", Map::class.java)
                .invoke(handle.handle, bindingMap) as ByteArray
            trace.record(DroidGuardClientTrace.SNAPSHOT_END)
            val bytes = if (frameDg && DroidGuardResponseFrame.shouldFrame(rawBytes)) {
                DroidGuardResponseFrame.frame(rawBytes, trace, DroidGuardResponseFrame.clientUuid(this))
            } else rawBytes
            val token = when (dgB64.lowercase()) {
                "std" -> android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
                "url_pad" -> android.util.Base64.encodeToString(bytes, android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP)
                else -> DroidGuardUtils.toBase64(bytes)
            }
            Log.i(TAG, "DroidGuard rcs_provisioning ok: keys=${bindingMap.keys} rb=${rb != null} raw=${rawBytes.size} framed=$frameDg len=${token.length}")
            return token
        } finally {
            runCatching { handle.close() }
        }
    }

    private fun Messenger.result(
        status: Int,
        http: Int = -1,
        stage: Int = 0,
        token: String? = null,
        failure: RcsEntitlement.Failure? = null,
        what: Int = ACQUIRE,
        summary: String? = null,
    ) {
        try {
            send(Message.obtain(null, what, status, http).apply {
                data.putInt("stage", stage)
                failure?.method?.let { data.putString("method", it) }
                failure?.retryAfterSeconds?.let { data.putLong("retryAfterSeconds", it) }
                if (token != null) data.putString("proof", token)
                if (summary != null) data.putString("summary", summary)
            })
        } catch (_: RemoteException) {
            // The requesting line closed.
        }
    }

    private companion object {
        const val TAG = "GmsRcsEntitlement"
        const val ACQUIRE = 1
        const val PROVISION_JIBE = 2
        const val JIBE_IID_PROJECT = 466216207879L
        const val JIBE_GCM_SENDER = 496232013492L
    }
}
