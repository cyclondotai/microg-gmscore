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
import org.microg.gms.droidguard.core.RemoteHandleImpl
import org.microg.gms.droidguard.core.SerialUnflaky
import org.microg.gms.droidguard.core.ServiceCallProxy
import org.microg.gms.serviceentitlement.ServiceEntitlementStatusCodes.INVALID_ES_URL
import org.microg.gms.serviceentitlement.ServiceEntitlementStatusCodes.INVALID_SUBSCRIPTION_ID
import org.microg.gms.serviceentitlement.ServiceEntitlementStatusCodes.MALFORMED_HTTP_RESPONSE
import org.microg.gms.serviceentitlement.ServiceEntitlementStatusCodes.SERVICE_NOT_AVAILABLE
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import org.json.JSONArray
import org.json.JSONObject

/** Explicit bind from Cyclon Messaging. The Google-compatible service 359 has a separate caller policy. */
class RcsEntitlementService : Service() {
    private val worker = Executors.newFixedThreadPool(4)
    private val busyBySub = ConcurrentHashMap<Int, AtomicBoolean>()
    private val activeBySub = ConcurrentHashMap<Int, HttpURLConnection>()
    private val otpSessionsBySub = ConcurrentHashMap<Int, PendingOtpSession>()
    private val droidGuardLock = ReentrantLock()
    @Volatile private var bound = false
    @Volatile internal var transportForTesting: Ts43Transport? = null

    private data class PendingOtpSession(
        val iccId: String,
        val config: JibeOtpFallback.OtpProvisioningConfig,
        val cookies: JibeOtpFallback.CookieJar,
        val dgPkg: String,
        val frameDg: Boolean,
        val dgB64: String,
        val createdAtMs: Long = System.currentTimeMillis(),
    )

    private fun saveOtpSession(sub: Int, session: PendingOtpSession) {
        otpSessionsBySub[sub] = session
        runCatching {
            val cookiesArr = JSONArray()
            for (c in session.cookies.activeCookies()) {
                cookiesArr.put(JSONObject().apply {
                    put("n", c.name)
                    put("v", c.value)
                    put("m", c.maxAgeSeconds)
                    put("t", c.createdAtMs)
                })
            }
            val j = JSONObject().apply {
                put("iccid", session.iccId)
                put("acs", session.config.acsBase.toString())
                put("sid", session.config.sessionId)
                put("msisdn", session.config.msisdn)
                put("sms_port", session.config.smsPort)
                put("prov_id", session.config.provisionId)
                put("inc_dg", session.config.includeDroidGuard)
                put("dg_pkg", session.dgPkg)
                put("frame_dg", session.frameDg)
                put("dg_b64", session.dgB64)
                put("created", session.createdAtMs)
                put("cookies", cookiesArr)
            }
            getSharedPreferences(OTP_PREFS_NAME, MODE_PRIVATE)
                .edit().putString("otp_$sub", j.toString()).apply()
        }
    }

    private fun loadOtpSession(sub: Int, expectedIccId: String): PendingOtpSession? {
        val now = System.currentTimeMillis()
        val cached = otpSessionsBySub[sub]
        if (cached != null && now - cached.createdAtMs <= OTP_SESSION_TTL_MS &&
            (expectedIccId.isEmpty() || cached.iccId.isEmpty() || cached.iccId == expectedIccId)
        ) {
            return cached
        }
        val raw = getSharedPreferences(OTP_PREFS_NAME, MODE_PRIVATE).getString("otp_$sub", null) ?: return null
        return runCatching {
            val j = JSONObject(raw)
            val created = j.optLong("created", 0L)
            val savedIccId = j.optString("iccid", "")
            if (now - created > OTP_SESSION_TTL_MS ||
                (expectedIccId.isNotEmpty() && savedIccId.isNotEmpty() && savedIccId != expectedIccId)
            ) {
                clearOtpSession(sub)
                return null
            }
            val arr = j.optJSONArray("cookies") ?: JSONArray()
            val entries = mutableListOf<JibeOtpFallback.CookieEntry>()
            for (i in 0 until arr.length()) {
                val c = arr.getJSONObject(i)
                entries.add(JibeOtpFallback.CookieEntry(c.getString("n"), c.getString("v"), c.optLong("m", -1L), c.optLong("t", created)))
            }
            val dgPkg = j.optString("dg_pkg", ServiceEntitlementPolicy.MESSAGES_PACKAGE)
            val cfg = JibeOtpFallback.OtpProvisioningConfig(
                acsBase = URI(j.getString("acs")),
                device = JibeProvisioning.DeviceParams(
                    simOperator = "", imsi = "", gid1 = "",
                    vendor = Build.MANUFACTURER, model = Build.MODEL, release = Build.VERSION.RELEASE,
                    dgPackage = dgPkg,
                ),
                msisdn = j.optString("msisdn", ""),
                smsPort = j.optInt("sms_port", 0),
                provisionId = j.optString("prov_id", ""),
                sessionId = j.optString("sid", ""),
                includeDroidGuard = j.optBoolean("inc_dg", true),
            )
            PendingOtpSession(
                iccId = savedIccId,
                config = cfg,
                cookies = JibeOtpFallback.CookieJar(entries),
                dgPkg = dgPkg,
                frameDg = j.optBoolean("frame_dg", true),
                dgB64 = j.optString("dg_b64", ""),
                createdAtMs = created,
            ).also { otpSessionsBySub[sub] = it }
        }.getOrNull()
    }

    private fun clearOtpSession(sub: Int) {
        otpSessionsBySub.remove(sub)
        runCatching {
            getSharedPreferences(OTP_PREFS_NAME, MODE_PRIVATE).edit().remove("otp_$sub").apply()
        }
    }

    override fun onBind(intent: Intent) = Messenger(Handler(Looper.getMainLooper()) { request ->
        if (request.what in setOf(ACQUIRE, PROVISION_JIBE, DROIDGUARD_SNAPSHOT, GCM_TOKEN, PROVISION_JIBE_OTP_START, PROVISION_JIBE_OTP_VERIFY) && bound) {
            handle(request)
        }
        true
    }).binder.also { bound = true }

    override fun onUnbind(intent: Intent): Boolean {
        bound = false
        val connections = activeBySub.values.toList()
        activeBySub.clear()
        if (connections.isNotEmpty()) {
            Thread { connections.forEach { runCatching { it.disconnect() } } }.start()
        }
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
        val network = opts.getParcelable("network", Network::class.java)
        val needsNetwork = what in setOf(ACQUIRE, PROVISION_JIBE, PROVISION_JIBE_OTP_START, PROVISION_JIBE_OTP_VERIFY)
        if (needsNetwork && network == null) return
        val isPerSub = what != DROIDGUARD_SNAPSHOT && what != GCM_TOKEN
        val busy = if (isPerSub) busyBySub.computeIfAbsent(sub) { AtomicBoolean(false) } else null
        if (busy != null && !busy.compareAndSet(false, true)) return reply.result(SERVICE_NOT_AVAILABLE, what = what)
        worker.execute {
            try {
                when (what) {
                    PROVISION_JIBE -> provisionJibe(uid, sub, network!!, opts, reply)
                    PROVISION_JIBE_OTP_START -> provisionJibeOtpStart(uid, sub, network!!, opts, reply)
                    PROVISION_JIBE_OTP_VERIFY -> provisionJibeOtpVerify(uid, sub, network!!, opts, reply)
                    DROIDGUARD_SNAPSHOT -> droidGuardSnapshot(uid, opts, reply)
                    GCM_TOKEN -> gcmToken(uid, opts, reply)
                    else -> verify(uid, sub, network!!, opts, reply)
                }
            } catch (failure: RcsEntitlement.Failure) {
                Log.w(TAG, "TS.43 failed: stage=${failure.stage} status=${failure.statusCode} http=${failure.httpStatus} method=${failure.method} retryAfter=${failure.retryAfterSeconds}")
                reply.result(failure.statusCode, failure.httpStatus, failure.stage, failure = failure, what = what)
            } catch (e: Exception) {
                Log.w(TAG, "RCS provisioning failed: ${e.javaClass.simpleName}: ${e.message}")
                reply.result(SERVICE_NOT_AVAILABLE, what = what, summary = "${e.javaClass.simpleName}: ${e.message}")
            } finally {
                if (isPerSub) activeBySub.remove(sub)
                busy?.set(false)
            }
        }
    }

    private fun ownVersionName(): String = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionName
    }.getOrNull().orEmpty()

    @Suppress("DEPRECATION") // The keyed overload of getConfigForSubId requires API 34.
    private fun verify(uid: Int, sub: Int, network: Network, opts: android.os.Bundle, reply: Messenger) {
        val subscriptions = getSystemService(SubscriptionManager::class.java)!!
        val connectivity = getSystemService(ConnectivityManager::class.java)!!
        fun activeInfo() = try {
            subscriptions.getActiveSubscriptionInfo(sub)
        } catch (_: SecurityException) {
            null
        }
        fun current(): Boolean {
            if (!bound || !allowed(uid)) return false
            if (activeInfo() == null) return false
            val caps = connectivity.getNetworkCapabilities(network) ?: return false
            return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                            sub == SubscriptionManager.getActiveDataSubscriptionId())
        }

        val info = activeInfo()
        if (!current() || info == null) return reply.result(INVALID_SUBSCRIPTION_ID)
        val phone = getSystemService(TelephonyManager::class.java)!!.createForSubscriptionId(sub)
        val sim = TelephonyTs43Sim(phone)
        val config = try {
            getSystemService(CarrierConfigManager::class.java)!!.getConfigForSubId(sub)
        } catch (_: SecurityException) {
            return reply.result(SERVICE_NOT_AVAILABLE)
        }
        val ts43UrlOverride = opts.getString(EXTRA_TS43_ECS_URL)
        val ts43RealmOverride = opts.getString(EXTRA_TS43_EAP_AKA_REALM)
        val ts43VersionOverride = opts.getString(EXTRA_TS43_ENTITLEMENT_VERSION)
        val identifiedCarrier = CarrierConfigManager.isConfigForIdentifiedCarrier(config)
        if (!identifiedCarrier && ts43UrlOverride.isNullOrBlank()) return reply.result(INVALID_ES_URL)
        val url = if (identifiedCarrier) {
            config?.getString(CarrierConfigManager.ImsServiceEntitlement.KEY_ENTITLEMENT_SERVER_URL_STRING)
        } else null
        val ts43Config = RcsEntitlement.resolveConfig(
            operator = phone.simOperator,
            carrierUrl = url,
            mobileConfigUrl = ts43UrlOverride,
            mobileConfigRealm = ts43RealmOverride,
            mobileConfigVersion = ts43VersionOverride,
        ) ?: return reply.result(INVALID_ES_URL)
        val transport = transportForTesting ?: UrlConnectionTransport { target ->
            val connection = network.openConnection(target) as HttpURLConnection
            activeBySub[sub] = connection
            if (!current()) throw IOException("Line changed")
            connection
        }
        val gid1 = opts.getString("gid1") ?: runCatching { sim.groupIdLevel1().orEmpty() }.getOrDefault("")
        val token = RcsEntitlement.acquire(
            sim, ts43Config.server, transport,
            Build.MANUFACTURER, Build.MODEL, Build.VERSION.RELEASE,
            userAgentAppVersion = ownVersionName(),
            iccid = info.iccId.orEmpty(),
            eapAkaRealm = ts43Config.eapAkaRealm,
            entitlementVersion = ts43Config.entitlementVersion,
            gid1 = gid1,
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
            if (!bound || !allowed(uid)) return false
            if (activeInfo() == null) return false
            val caps = connectivity.getNetworkCapabilities(network) ?: return false
            return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        }

        val info = activeInfo()
        if (!current() || info == null) return reply.result(INVALID_SUBSCRIPTION_ID, what = PROVISION_JIBE)
        val phone = getSystemService(TelephonyManager::class.java)!!.createForSubscriptionId(sub)
        val sim = TelephonyTs43Sim(phone)
        val operator = sim.simOperator().orEmpty()
        val acsOverride = opts.getString("acs_url")?.takeIf { it.isNotBlank() }
        val acsBase = if (acsOverride != null) {
            JibeProvisioning.overrideAcsUrl(acsOverride, operator) ?: return reply.result(INVALID_ES_URL, what = PROVISION_JIBE)
        } else {
            JibeProvisioning.acsUrl(operator) ?: return reply.result(INVALID_ES_URL, what = PROVISION_JIBE)
        }
        val allowOtpFallback = opts.getBoolean("allow_otp_fallback", false)
        val config = try {
            getSystemService(CarrierConfigManager::class.java)!!.getConfigForSubId(sub)
        } catch (_: SecurityException) {
            return reply.result(SERVICE_NOT_AVAILABLE, what = PROVISION_JIBE)
        }
        val esUrl = if (CarrierConfigManager.isConfigForIdentifiedCarrier(config)) {
            config?.getString(CarrierConfigManager.ImsServiceEntitlement.KEY_ENTITLEMENT_SERVER_URL_STRING)
        } else null
        val ts43UrlOverride = opts.getString(EXTRA_TS43_ECS_URL)
        val ts43RealmOverride = opts.getString(EXTRA_TS43_EAP_AKA_REALM)
        val ts43VersionOverride = opts.getString(EXTRA_TS43_ENTITLEMENT_VERSION)
        val ts43Config = RcsEntitlement.resolveConfig(
            operator = operator,
            carrierUrl = esUrl,
            mobileConfigUrl = ts43UrlOverride,
            mobileConfigRealm = ts43RealmOverride,
            mobileConfigVersion = ts43VersionOverride,
        )
        if (ts43Config == null) {
            if (allowOtpFallback) {
                Log.i(TAG, "sub=$sub has no TS.43 server; falling back to Jibe OTP provisioning")
                provisionJibeOtpStart(uid, sub, network, opts, reply, responseWhat = PROVISION_JIBE)
                return
            }
            return reply.result(INVALID_ES_URL, what = PROVISION_JIBE)
        }

        val transport = transportForTesting ?: UrlConnectionTransport { target ->
            val connection = network.openConnection(target) as HttpURLConnection
            activeBySub[sub] = connection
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
            imsiMode = opts.getString("imsi_mode")?.takeIf { it.isNotBlank() } ?: "full",
            smsPort = opts.getString("sms_port")?.takeIf { it.isNotBlank() } ?: "0",
            rcsProfile = opts.getString("rcs_profile")?.takeIf { it.isNotBlank() } ?: "UP_T",
            rcsVersion = opts.getString("rcs_version")?.takeIf { it.isNotBlank() } ?: "5.1B",
            consentVersion = opts.getString("consent_version").orEmpty(),
            supportedProvisioningTypes = opts.getString("supported_provisioning_types").orEmpty(),
            dgPackage = dgPkg,
            currentVersion = opts.getInt("current_version", 0),
            provisioningToken = opts.getString("provisioning_token").orEmpty(),
        )
        val iccid = info.iccId.orEmpty()
        val gmsVersion = ownVersionName()
        val frameDg = opts.getBoolean("frame_dg", true)
        val dgB64 = opts.getString("dg_b64").orEmpty()
        val mlsKey = extractMlsParticipantKey(opts)

        val result = try {
            try {
                JibeProvisioning.provision(
                    acsBase = acsBase,
                    device = device,
                    iidToken = iidToken,
                    transport = transport,
                    acquireTempToken = {
                        RcsEntitlement.acquire(
                            sim, ts43Config.server, transport,
                            Build.MANUFACTURER, Build.MODEL, Build.VERSION.RELEASE,
                            userAgentAppVersion = gmsVersion,
                            iccid = iccid,
                            eapAkaRealm = ts43Config.eapAkaRealm,
                            entitlementVersion = ts43Config.entitlementVersion,
                            gid1 = gid1,
                        ) ?: throw IOException("Empty TS.43 temporary token")
                    },
                    runDroidGuard = { bindingMap ->
                        runDroidGuardRcsProvisioning(dgPkg, bindingMap, frameDg, dgB64)
                    },
                    includeIidOnStep1 = includeIidS1,
                    includeIidOnStep2 = includeIidS2,
                    mlsParticipantKey = mlsKey,
                )
            } finally {
                mlsKey?.clearPrivate()
            }
        } catch (e: Exception) {
            if (allowOtpFallback) {
                Log.w(TAG, "sub=$sub TS.43 Jibe provisioning failed (${e.javaClass.simpleName}: ${e.message}); falling back to OTP")
                provisionJibeOtpStart(uid, sub, network, opts, reply, responseWhat = PROVISION_JIBE)
                return
            }
            throw e
        }
        if (allowOtpFallback && result.step2Http in setOf(403, 511)) {
            Log.w(TAG, "sub=$sub TS.43 Jibe step2 HTTP ${result.step2Http}; falling back to OTP")
            provisionJibeOtpStart(uid, sub, network, opts, reply, responseWhat = PROVISION_JIBE)
            return
        }
        val fullSummary = "step1=${result.step1Http} step2=${result.step2Http} challenge=${result.hasChallenge}\ndiag: ${result.diag} frameDg=$frameDg dgB64=$dgB64\n${result.summary}"
        Log.i(TAG, "Jibe result: $fullSummary")
        if (!current()) {
            return reply.result(INVALID_SUBSCRIPTION_ID, what = PROVISION_JIBE, summary = "subscription changed during provisioning")
        }
        reply.result(
            status = if (result.step2Http == 200) 0 else SERVICE_NOT_AVAILABLE,
            http = if (result.step2Http != -1) result.step2Http else result.step1Http,
            what = PROVISION_JIBE,
            summary = fullSummary,
            xml = result.rawXml.takeIf { result.step2Http == 200 && it.isNotEmpty() },
        )
    }

    @Suppress("DEPRECATION")
    private fun provisionJibeOtpStart(
        uid: Int,
        sub: Int,
        network: Network,
        opts: android.os.Bundle,
        reply: Messenger,
        responseWhat: Int = PROVISION_JIBE_OTP_START,
    ) {
        val subscriptions = getSystemService(SubscriptionManager::class.java)!!
        val connectivity = getSystemService(ConnectivityManager::class.java)!!
        fun activeInfo() = try {
            subscriptions.getActiveSubscriptionInfo(sub)
        } catch (_: SecurityException) {
            null
        }
        fun current(): Boolean {
            if (!bound || !allowed(uid)) return false
            if (activeInfo() == null) return false
            val caps = connectivity.getNetworkCapabilities(network) ?: return false
            return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        }

        val info = activeInfo()
        if (!current() || info == null) return reply.result(INVALID_SUBSCRIPTION_ID, what = responseWhat)
        val phone = getSystemService(TelephonyManager::class.java)!!.createForSubscriptionId(sub)
        val sim = TelephonyTs43Sim(phone)
        val operator = sim.simOperator().orEmpty()
        val acsOverride = opts.getString("acs_url")?.takeIf { it.isNotBlank() }
        val acsBase = if (acsOverride != null) {
            JibeProvisioning.overrideAcsUrl(acsOverride, operator) ?: return reply.result(INVALID_ES_URL, what = responseWhat)
        } else {
            JibeProvisioning.acsUrl(operator) ?: return reply.result(INVALID_ES_URL, what = responseWhat)
        }

        val transport = transportForTesting ?: UrlConnectionTransport { target ->
            val connection = network.openConnection(target) as HttpURLConnection
            activeBySub[sub] = connection
            if (!current()) throw IOException("Line changed")
            connection
        }

        val instanceIdToken = if (opts.getBoolean("include_instance_id", true)) {
            runCatching {
                runBlocking { ConstellationIidTokens.get(this@RcsEntitlementService).token(JIBE_GCM_SENDER).token }
            }.getOrDefault("")
        } else ""
        val iidToken = runCatching {
            runBlocking { ConstellationIidTokens.get(this@RcsEntitlementService).token(JIBE_IID_PROJECT).token }
        }.getOrDefault("")
        val includeImei = opts.getBoolean("include_imei", false)
        val dgPkg = opts.getString("dg_pkg")?.takeIf { it.isNotBlank() } ?: ServiceEntitlementPolicy.MESSAGES_PACKAGE
        val frameDg = opts.getBoolean("frame_dg", true)
        val dgB64 = opts.getString("dg_b64").orEmpty()
        val imei = if (includeImei) runCatching { sim.imei().orEmpty() }.getOrDefault("") else ""
        val gid1 = opts.getString("gid1") ?: sim.groupIdLevel1().orEmpty()
        val smsPortStr = opts.getString("sms_port")?.takeIf { it.isNotBlank() } ?: "0"
        val device = JibeProvisioning.DeviceParams(
            simOperator = operator,
            imsi = sim.subscriberId().orEmpty(),
            gid1 = gid1,
            vendor = Build.MANUFACTURER,
            model = Build.MODEL,
            release = Build.VERSION.RELEASE,
            imei = imei,
            instanceIdToken = instanceIdToken,
            fullImsi = opts.getBoolean("full_imsi", false),
            imsiMode = opts.getString("imsi_mode")?.takeIf { it.isNotBlank() } ?: "full",
            smsPort = smsPortStr,
            rcsProfile = opts.getString("rcs_profile")?.takeIf { it.isNotBlank() } ?: "UP_T",
            rcsVersion = opts.getString("rcs_version")?.takeIf { it.isNotBlank() } ?: "5.1B",
            consentVersion = opts.getString("consent_version").orEmpty(),
            supportedProvisioningTypes = opts.getString("supported_provisioning_types").orEmpty(),
            dgPackage = dgPkg,
            currentVersion = opts.getInt("current_version", 0),
            provisioningToken = opts.getString("provisioning_token").orEmpty(),
        )
        val providedMsisdn = opts.getString("msisdn")?.trim().orEmpty()
        val simNumber = if (providedMsisdn.isEmpty() && !opts.getBoolean("skip_sim_msisdn", false)) {
            readSimPhoneNumber(subscriptions, phone, sub)
        } else ""
        val resolvedMsisdn = providedMsisdn.ifEmpty { simNumber }
        val resolvedSource = when {
            providedMsisdn.isNotEmpty() -> JibeOtpFallback.MsisdnSource.MANUAL_ENTRY
            simNumber.isNotEmpty() -> JibeOtpFallback.MsisdnSource.SIM
            else -> JibeOtpFallback.MsisdnSource.UNKNOWN
        }
        val includeDg = opts.getBoolean("include_dg", true)
        val otpConfig = JibeOtpFallback.OtpProvisioningConfig(
            acsBase = acsBase,
            device = device,
            msisdn = resolvedMsisdn,
            msisdnSource = resolvedSource,
            existingToken = device.provisioningToken,
            existingVersion = device.currentVersion,
            smsPort = smsPortStr.toIntOrNull() ?: 0,
            iidToken = iidToken,
            includeDroidGuard = includeDg,
        )
        val dgCallback: ((Map<String, String>) -> String)? = if (includeDg) {
            { binding -> runDroidGuardRcsProvisioning(dgPkg, binding, frameDg, dgB64) }
        } else null

        val forceMsisdn = opts.getBoolean("start_with_msisdn", false) && resolvedMsisdn.isNotEmpty()
        var outcome = JibeOtpFallback.requestChallengeOrConfig(
            config = otpConfig,
            transport = transport,
            includeMsisdn = forceMsisdn,
            runDroidGuard = dgCallback,
        )
        if (outcome is JibeOtpFallback.Step1Outcome.NeedMsisdn && resolvedMsisdn.isNotEmpty()) {
            outcome = JibeOtpFallback.requestChallengeOrConfig(
                config = otpConfig,
                transport = transport,
                includeMsisdn = true,
                initialCookies = outcome.cookies,
                runDroidGuard = dgCallback,
            )
        }
        if (!current()) {
            return reply.result(INVALID_SUBSCRIPTION_ID, what = responseWhat, summary = "subscription changed during OTP start")
        }
        when (outcome) {
            is JibeOtpFallback.Step1Outcome.Configured -> {
                clearOtpSession(sub)
                reply.result(status = 0, http = 200, what = responseWhat, summary = outcome.summary, xml = outcome.rawXml)
            }
            is JibeOtpFallback.Step1Outcome.WaitingForOtp -> {
                saveOtpSession(sub, PendingOtpSession(info.iccId.orEmpty(), otpConfig, outcome.cookies, dgPkg, frameDg, dgB64))
                reply.result(
                    status = 0,
                    http = 200,
                    what = responseWhat,
                    summary = "waiting_for_otp smsPort=${outcome.smsPort}",
                    otpRequired = true,
                    smsPort = outcome.smsPort,
                    sessionId = outcome.sessionId,
                )
            }
            is JibeOtpFallback.Step1Outcome.RetryLater -> {
                reply.result(
                    status = SERVICE_NOT_AVAILABLE,
                    http = outcome.httpCode,
                    what = responseWhat,
                    summary = "otp_start retryAfter=${outcome.retryAfterSeconds}",
                    retryAfterSeconds = outcome.retryAfterSeconds,
                )
            }
            is JibeOtpFallback.Step1Outcome.AuthRequired511 -> {
                clearOtpSession(sub)
                reply.result(status = SERVICE_NOT_AVAILABLE, http = 511, what = responseWhat, summary = "otp_start HTTP 511")
            }
            is JibeOtpFallback.Step1Outcome.Unauthorized401 -> {
                reply.result(status = SERVICE_NOT_AVAILABLE, http = 401, what = responseWhat, summary = "otp_start HTTP 401")
            }
            is JibeOtpFallback.Step1Outcome.NeedMsisdn -> {
                reply.result(
                    status = SERVICE_NOT_AVAILABLE,
                    http = outcome.httpCode,
                    what = responseWhat,
                    summary = "otp_start need_msisdn",
                    msisdnRequired = true,
                )
            }
            is JibeOtpFallback.Step1Outcome.Rejected -> {
                clearOtpSession(sub)
                reply.result(status = SERVICE_NOT_AVAILABLE, http = outcome.httpCode, what = responseWhat, summary = outcome.reason)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun readSimPhoneNumber(
        subscriptions: SubscriptionManager,
        phone: TelephonyManager,
        sub: Int,
    ): String {
        val modern = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                subscriptions.getPhoneNumber(sub).trim()
            } catch (_: SecurityException) {
                ""
            } catch (_: RuntimeException) {
                ""
            }
        } else {
            ""
        }
        if (modern.isNotEmpty()) return modern
        return try {
            phone.line1Number.orEmpty().trim()
        } catch (_: SecurityException) {
            ""
        } catch (_: RuntimeException) {
            ""
        }
    }

    private fun provisionJibeOtpVerify(uid: Int, sub: Int, network: Network, opts: android.os.Bundle, reply: Messenger) {
        val subscriptions = getSystemService(SubscriptionManager::class.java)!!
        val connectivity = getSystemService(ConnectivityManager::class.java)!!
        fun activeInfo() = try {
            subscriptions.getActiveSubscriptionInfo(sub)
        } catch (_: SecurityException) {
            null
        }
        fun current(): Boolean {
            if (!bound || !allowed(uid)) return false
            if (activeInfo() == null) return false
            val caps = connectivity.getNetworkCapabilities(network) ?: return false
            return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        }

        val info = activeInfo()
        if (!current() || info == null) return reply.result(INVALID_SUBSCRIPTION_ID, what = PROVISION_JIBE_OTP_VERIFY)
        val otp = opts.getString("otp")?.trim().orEmpty()
        if (otp.isEmpty()) {
            return reply.result(SERVICE_NOT_AVAILABLE, what = PROVISION_JIBE_OTP_VERIFY, summary = "empty_otp")
        }
        val session = loadOtpSession(sub, info.iccId.orEmpty())
            ?: return reply.result(SERVICE_NOT_AVAILABLE, what = PROVISION_JIBE_OTP_VERIFY, summary = "no_pending_otp_session")

        val transport = transportForTesting ?: UrlConnectionTransport { target ->
            val connection = network.openConnection(target) as HttpURLConnection
            activeBySub[sub] = connection
            if (!current()) throw IOException("Line changed")
            connection
        }
        val dgCallback: ((Map<String, String>) -> String)? = if (session.config.includeDroidGuard) {
            { binding -> runDroidGuardRcsProvisioning(session.dgPkg, binding, session.frameDg, session.dgB64) }
        } else null

        val mlsKey = extractMlsParticipantKey(opts)
        val kdsParams = try {
            val jibeCookie = session.cookies.jibeAcsCookie()
            if (mlsKey != null && jibeCookie.isNotEmpty()) {
                runCatching { JibeProvisioning.buildMlsProofParams(mlsKey, jibeCookie, "signed_acs_data").toMap() }
                    .getOrDefault(emptyMap())
            } else emptyMap()
        } finally {
            mlsKey?.clearPrivate()
        }

        val outcome = JibeOtpFallback.submitOtp(
            config = session.config,
            otp = otp,
            cookies = session.cookies,
            transport = transport,
            runDroidGuard = dgCallback,
            kdsParams = kdsParams,
        )
        if (!current()) {
            return reply.result(INVALID_SUBSCRIPTION_ID, what = PROVISION_JIBE_OTP_VERIFY, summary = "subscription changed during OTP verify")
        }
        when (outcome) {
            is JibeOtpFallback.OtpVerifyOutcome.Configured -> {
                clearOtpSession(sub)
                reply.result(status = 0, http = 200, what = PROVISION_JIBE_OTP_VERIFY, summary = outcome.summary, xml = outcome.rawXml)
            }
            is JibeOtpFallback.OtpVerifyOutcome.AuthRequired511 -> {
                clearOtpSession(sub)
                reply.result(status = SERVICE_NOT_AVAILABLE, http = 511, what = PROVISION_JIBE_OTP_VERIFY, summary = "otp_verify HTTP 511")
            }
            is JibeOtpFallback.OtpVerifyOutcome.MissingCookies -> {
                clearOtpSession(sub)
                reply.result(status = SERVICE_NOT_AVAILABLE, what = PROVISION_JIBE_OTP_VERIFY, summary = outcome.reason)
            }
            is JibeOtpFallback.OtpVerifyOutcome.InvalidOtp -> {
                reply.result(status = SERVICE_NOT_AVAILABLE, http = outcome.httpCode, what = PROVISION_JIBE_OTP_VERIFY, summary = "invalid_otp")
            }
            is JibeOtpFallback.OtpVerifyOutcome.Unauthorized401 -> {
                reply.result(status = SERVICE_NOT_AVAILABLE, http = 401, what = PROVISION_JIBE_OTP_VERIFY, summary = "otp_verify HTTP 401")
            }
            is JibeOtpFallback.OtpVerifyOutcome.RetryLater -> {
                reply.result(
                    status = SERVICE_NOT_AVAILABLE,
                    http = outcome.httpCode,
                    what = PROVISION_JIBE_OTP_VERIFY,
                    summary = "otp_verify retryAfter=${outcome.retryAfterSeconds}",
                    retryAfterSeconds = outcome.retryAfterSeconds,
                )
            }
            is JibeOtpFallback.OtpVerifyOutcome.Failed -> {
                reply.result(status = SERVICE_NOT_AVAILABLE, http = outcome.httpCode, what = PROVISION_JIBE_OTP_VERIFY, summary = outcome.reason)
            }
        }
    }

    private fun extractMlsParticipantKey(opts: android.os.Bundle): JibeProvisioning.MlsParticipantKey? {
        val pub = opts.getByteArray("mls_participant_pub_spki")?.takeIf { it.isNotEmpty() } ?: return null
        val priv = opts.getByteArray("mls_participant_priv_pkcs8")?.takeIf { it.isNotEmpty() } ?: return null
        val homeKds = opts.getLong("mls_home_kds", JibeProvisioning.DEFAULT_MLS_HOME_KDS)
        val version = opts.getString("mls_version")?.takeIf { it.isNotBlank() } ?: JibeProvisioning.DEFAULT_MLS_VERSION
        return JibeProvisioning.MlsParticipantKey(pub.copyOf(), priv.copyOf(), homeKds, version)
    }

    private fun droidGuardSnapshot(uid: Int, opts: android.os.Bundle, reply: Messenger) {
        if (!bound || !allowed(uid)) return reply.result(SERVICE_NOT_AVAILABLE, what = DROIDGUARD_SNAPSHOT)
        val flow = opts.getString("flow")?.takeIf { it.isNotBlank() } ?: return reply.result(SERVICE_NOT_AVAILABLE, what = DROIDGUARD_SNAPSHOT)
        val dgPkg = opts.getString("dg_pkg")?.takeIf { it.isNotBlank() } ?: ServiceEntitlementPolicy.MESSAGES_PACKAGE
        val frameDg = opts.getBoolean("frame_dg", true)
        val dgB64 = opts.getString("dg_b64").orEmpty()
        val keys = opts.getStringArrayList("binding_keys").orEmpty()
        val vals = opts.getStringArrayList("binding_vals").orEmpty()
        val binding = linkedMapOf<String, String>()
        for (i in 0 until minOf(keys.size, vals.size)) {
            binding[keys[i]] = vals[i]
        }
        val token = runDroidGuardFlow(dgPkg, flow, binding, frameDg, dgB64)
        reply.result(status = 0, what = DROIDGUARD_SNAPSHOT, token = token)
    }

    private fun gcmToken(uid: Int, opts: android.os.Bundle, reply: Messenger) {
        if (!bound || !allowed(uid)) return reply.result(SERVICE_NOT_AVAILABLE, what = GCM_TOKEN)
        val senderId = opts.getLong("sender_id", JIBE_GCM_SENDER)
        val token = runBlocking { ConstellationIidTokens.get(this@RcsEntitlementService).token(senderId).token }
        reply.result(status = 0, what = GCM_TOKEN, token = token)
    }

    private fun runDroidGuardRcsProvisioning(
        pkg: String,
        bindingMap: Map<String, String>,
        frameDg: Boolean,
        dgB64: String,
    ): String = runDroidGuardFlow(pkg, "rcs_provisioning", bindingMap, frameDg, dgB64)

    private fun runDroidGuardFlow(
        pkg: String,
        flow: String,
        bindingMap: Map<String, String>,
        frameDg: Boolean,
        dgB64: String,
    ): String {
        droidGuardLock.lock()
        try {
            return runDroidGuardFlowLocked(pkg, flow, bindingMap, frameDg, dgB64)
        } finally {
            droidGuardLock.unlock()
        }
    }

    private fun runDroidGuardFlowLocked(
        pkg: String,
        flow: String,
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
        val rawBytes: ByteArray
        val hasRb: Boolean
        when (DroidGuardPreferences.getMode(this)) {
            DroidGuardPreferences.Mode.Network -> {
                val remote = RemoteHandleImpl(this, pkg)
                try {
                    remote.initWithRequest(flow, request)
                    trace.record(DroidGuardClientTrace.INIT_END)
                    trace.record(DroidGuardClientTrace.SNAPSHOT_START)
                    rawBytes = remote.snapshot(HashMap<Any?, Any?>(bindingMap))
                        ?: throw IOException("Remote DroidGuard snapshot returned null for $flow")
                    trace.record(DroidGuardClientTrace.SNAPSHOT_END)
                    hasRb = false
                } finally {
                    runCatching { remote.close() }
                }
            }
            DroidGuardPreferences.Mode.Embedded -> {
                val factory = NetworkHandleProxyFactory(this)
                val handle = factory.createHandle(pkg, flow, GuardCallback(this, pkg), request)
                try {
                    if (!handle.init()) throw IOException("DroidGuard init failed for $flow")
                    val rb = runCatching { handle.handle.javaClass.getDeclaredMethod("rb").invoke(handle.handle) }.getOrNull()
                    hasRb = rb != null
                    trace.record(DroidGuardClientTrace.INIT_END)
                    trace.record(DroidGuardClientTrace.SNAPSHOT_START)
                    rawBytes = handle.handle::class.java
                        .getDeclaredMethod("ss", Map::class.java)
                        .invoke(handle.handle, bindingMap) as ByteArray
                    trace.record(DroidGuardClientTrace.SNAPSHOT_END)
                } finally {
                    runCatching { handle.close() }
                }
            }
        }
        val bytes = if (frameDg && DroidGuardResponseFrame.shouldFrame(rawBytes)) {
            DroidGuardResponseFrame.frame(rawBytes, trace, DroidGuardResponseFrame.clientUuid(this))
        } else rawBytes
        val token = when (dgB64.lowercase()) {
            "std" -> android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
            "url_pad" -> android.util.Base64.encodeToString(bytes, android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP)
            else -> DroidGuardUtils.toBase64(bytes)
        }
        Log.i(TAG, "DroidGuard $flow ok: keys=${bindingMap.keys} rb=$hasRb raw=${rawBytes.size} framed=$frameDg len=${token.length}")
        return token
    }

    private fun Messenger.result(
        status: Int,
        http: Int = -1,
        stage: Int = 0,
        token: String? = null,
        failure: RcsEntitlement.Failure? = null,
        what: Int = ACQUIRE,
        summary: String? = null,
        xml: String? = null,
        otpRequired: Boolean = false,
        msisdnRequired: Boolean = false,
        smsPort: Int = 0,
        sessionId: String? = null,
        retryAfterSeconds: Long? = null,
    ) {
        try {
            send(Message.obtain(null, what, status, http).apply {
                data.putInt("stage", stage)
                failure?.method?.let { data.putString("method", it) }
                (failure?.retryAfterSeconds ?: retryAfterSeconds)?.let { data.putLong("retryAfterSeconds", it) }
                if (token != null) data.putString("proof", token)
                if (summary != null) data.putString("summary", summary)
                if (xml != null) data.putString("xml", xml)
                if (otpRequired) {
                    data.putBoolean("otp_required", true)
                    data.putInt("sms_port", smsPort)
                    if (!sessionId.isNullOrEmpty()) data.putString("session_id", sessionId)
                }
                if (msisdnRequired) {
                    data.putBoolean("msisdn_required", true)
                }
            })
        } catch (_: RemoteException) {
            // The requesting line closed.
        }
    }

    companion object {
        private const val TAG = "GmsRcsEntitlement"
        private const val OTP_PREFS_NAME = "jibe_otp_sessions"
        private const val OTP_SESSION_TTL_MS = 10 * 60_000L
        private const val ACQUIRE = 1
        private const val PROVISION_JIBE = 2
        private const val DROIDGUARD_SNAPSHOT = 3
        private const val GCM_TOKEN = 4
        private const val PROVISION_JIBE_OTP_START = 5
        private const val PROVISION_JIBE_OTP_VERIFY = 6
        private const val JIBE_IID_PROJECT = 466216207879L
        private const val JIBE_GCM_SENDER = 496232013492L
        internal const val EXTRA_TS43_ECS_URL = "ts43_ecs_url"
        internal const val EXTRA_TS43_EAP_AKA_REALM = "ts43_eap_aka_realm"
        internal const val EXTRA_TS43_ENTITLEMENT_VERSION = "ts43_entitlement_version"
        const val TACHYON_PUSH_SENDER = "357317899610"
        const val JIBE_PUSH_SENDER = "496232013492"
        const val ACTION_RCS_TICKLE = "org.microg.gms.serviceentitlement.RCS_TICKLE"

        @JvmStatic
        fun isRcsPushSender(from: String?): Boolean =
            TACHYON_PUSH_SENDER == from || JIBE_PUSH_SENDER == from

        @JvmStatic
        @JvmOverloads
        fun forwardTickleIfDefaultSms(
            context: android.content.Context,
            messageId: String?,
            from: String? = null,
            appData: Map<String, String> = emptyMap(),
        ) {
            if (Telephony.Sms.getDefaultSmsPackage(context) != RcsEntitlement.PACKAGE) return
            try {
                context.packageManager.getPackageUid(RcsEntitlement.PACKAGE, PackageManager.MATCH_SYSTEM_ONLY)
            } catch (_: PackageManager.NameNotFoundException) {
                return
            }
            val intent = Intent(ACTION_RCS_TICKLE).apply {
                setPackage(RcsEntitlement.PACKAGE)
                addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES or Intent.FLAG_RECEIVER_FOREGROUND)
                if (!messageId.isNullOrEmpty()) putExtra("message_id", messageId)
                if (!from.isNullOrEmpty()) putExtra("from", from)
                for ((k, v) in appData) {
                    if (k.isNotEmpty()) putExtra("rcs_data_$k", v)
                }
            }
            Log.d(TAG, "Forwarding RCS push tickle (from=$from keys=${appData.keys}) to ${RcsEntitlement.PACKAGE}")
            context.sendBroadcast(intent)
        }
    }
}
