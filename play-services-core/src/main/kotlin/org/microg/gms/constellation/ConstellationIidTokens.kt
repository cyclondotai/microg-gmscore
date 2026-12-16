/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.constellation

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.util.Base64
import android.util.Log
import com.google.android.gms.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.microg.gms.checkin.LastCheckinInfo
import org.microg.gms.common.Constants
import org.microg.gms.gcm.GcmConstants
import org.microg.gms.gcm.RegisterRequest
import org.microg.gms.gcm.ensureCheckinIsUpToDate
import java.io.IOException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

private const val TAG = "ConstellationIid"

private const val PREFS_NAME = "constellation_iid"
private const val KEY_RSA_PRIVATE = "rsa_private"
private const val KEY_RSA_PUBLIC = "rsa_public"
private const val KEY_TOKEN_PREFIX = "token|"
internal const val DEFAULT_IID_SCOPE = "GCM"
/** Written by builds that reused GcmInGmsService's registration; dropped on first use. */
private const val KEY_INVALIDATED_GCM_TOKEN = "invalidated_gcm_token"

/** How long Play services keeps its own Instance ID tokens (7 days). */
internal const val IID_TOKEN_MAX_AGE_MILLIS = 7L * 24 * 60 * 60 * 1000

/**
 * The youngest cached token a forced refresh replaces. Google Messages asks for a refresh after every rejected
 * request (an ACS 401, a Tachyon `GMSCORE_IID_TOKEN_NOT_FOUND`); a token registered moments ago is handed out again
 * instead of registering in a loop.
 */
internal const val IID_FORCE_REFRESH_MIN_AGE_MILLIS = 30_000L

/** What register3 answers instead of a token when the server dropped the Instance ID (`RST` or `RST|…`). */
internal fun isResetAnswer(token: String) = token == "RST" || token.startsWith("RST|")

/** A token and the Instance ID it belongs to. */
internal data class IidToken(val token: String, val instanceId: String)

/**
 * What an Instance ID message (`from=google.com/iid` with `CMD`, or `from=gcm.googleapis.com/refresh`) asks of
 * Play services' own Instance ID.
 */
internal enum class IidEvent {
    /** `CMD=RST`: the server dropped this Instance ID. A new key pair is made and every token is dropped. */
    RESET,
    /** `CMD=RST_FULL`: like [RESET], but only when tokens were registered with the current Instance ID. */
    RESET_IF_REGISTERED,
    /** `CMD=SYNC`, another command, or a refresh message: the tokens are dropped and registered again on use. */
    DROP_TOKENS;

    companion object {
        /** The event of a push message, or null when it is not an Instance ID message. */
        fun of(from: String?, command: String?): IidEvent? = when (from) {
            GcmConstants.GCMID_INSTANCE_ID -> when (command) {
                "RST" -> RESET
                "RST_FULL" -> RESET_IF_REGISTERED
                else -> DROP_TOKENS
            }
            GcmConstants.GCMID_REFRESH -> DROP_TOKENS
            else -> null
        }
    }
}

/** Registers Play services for a sender with Google's c2dm register3 endpoint. */
internal interface IidRegistrar {
    /** The check-in Android ID the registration is made for, 0 when the phone has not checked in. */
    suspend fun androidId(): Long

    /** Registers and returns the token; [extras] are sent as `X-<name>` form fields. Throws [IOException] on failure. */
    suspend fun register(sender: String, extras: Map<String, String>): String
}

/**
 * Play services' own Instance ID tokens, as Constellation hands them out (`getIidToken`, Asterism consent responses
 * and the authentication of the verified-number read).
 *
 * Play services keeps one Instance ID (an RSA key pair; the ID is derived from its public key) and registers it per
 * sender through the same c2dm register3 endpoint apps use, as app `com.google.android.gms` with the check-in
 * credentials. No DroidGuard or attestation result is part of this registration. Tokens are cached for 7 days and
 * renewed when the Android ID or Play services' version changes, when a caller forces a refresh, and when Google's
 * Instance ID service resets or invalidates them ([onInstanceIdEvent], or an `RST` answer to a registration).
 *
 * Every token, including the one for [ConstellationProjects.READ_ONLY], is registered here with `appid` set to the
 * Instance ID, so all of them start with `<Instance ID>:`. The verification backend ties the device key a Sync
 * registers (with the [ConstellationProjects.DEFAULT] token) to that Instance ID and checks the read-only token's
 * signature against it. microG's GcmInGmsService also registers sender 745476177629, but without `appid`; handing out
 * that registration made GetVerifiedPhoneNumbers fail with "could not verify iid_token" (CYC-4248).
 */
internal class ConstellationIidTokens(
    private val prefs: SharedPreferences,
    private val registrar: IidRegistrar,
    private val versionCode: Int = BuildConfig.VERSION_CODE,
    private val versionName: String = BuildConfig.VERSION_NAME,
    private val sdkInt: Int = Build.VERSION.SDK_INT,
    private val now: () -> Long = System::currentTimeMillis,
    private val onIdentityReset: () -> Unit = {},
) {
    private val lock = Mutex()

    /** The Instance ID (11 characters, base64url) of Play services' key pair, made on first use. */
    fun instanceId(): String = instanceIdFor(keyPair().public.encoded)

    /**
     * The token for [sender] with the default `GCM` scope. [forceRefresh] registers again unless the cached token is
     * younger than [IID_FORCE_REFRESH_MIN_AGE_MILLIS]: Google Messages forces a refresh when Google's servers reject
     * the token it holds, and a cached token would be rejected again.
     */
    suspend fun token(sender: Long, forceRefresh: Boolean = false): IidToken =
        token(sender.toString(), DEFAULT_IID_SCOPE, forceRefresh)

    /**
     * The unified Play services Instance ID token for [sender] and [scope] (matching GMS `dbvc`).
     * Shared across `GcmInGmsService` (`745476177629`/`GCM`), Constellation (`745476177629`, `496232013492`, ...),
     * CryptAuth (`16502139086`/`GCM`), and AppCert (`745476177629`/`DeviceKeyRequest`) so every token carries the
     * same 11-character Instance ID and `745476177629` registrations never clobber each other on Google's server.
     */
    suspend fun token(sender: String, scope: String = DEFAULT_IID_SCOPE, forceRefresh: Boolean = false): IidToken =
        withContext(Dispatchers.IO) { lock.withLock { tokenLocked(sender, scope, forceRefresh) } }

    /**
     * Returns the valid cached token for [sender] and [scope] without contacting the network, or null if absent,
     * expired, mismatched against [currentAndroidId] (when supplied), or for an older Instance ID.
     */
    fun cachedToken(sender: String, scope: String = DEFAULT_IID_SCOPE, currentAndroidId: Long? = null): IidToken? {
        val cached = CachedToken.parse(prefs.getString(tokenKey(sender, scope), null)) ?: return null
        val targetAndroidId = currentAndroidId ?: cached.androidId
        if (!cached.isValid(now(), versionCode, targetAndroidId)) return null
        val iid = existingInstanceId() ?: return null
        return IidToken(cached.token, iid)
    }

    /** Drops a single cached token (e.g. when CryptAuth reports FAILED_PRECONDITION for an invalid IID token). */
    suspend fun dropToken(sender: String, scope: String = DEFAULT_IID_SCOPE) = withContext(Dispatchers.IO) {
        lock.withLock {
            val key = tokenKey(sender, scope)
            if (prefs.contains(key)) {
                Log.i(TAG, "Dropping cached Instance ID token for $sender/$scope")
                prefs.edit().remove(key).commit()
            }
        }
    }

    /** Applies an Instance ID message for Play services ([IidEvent.of]). */
    suspend fun onInstanceIdEvent(event: IidEvent) = withContext(Dispatchers.IO) {
        lock.withLock {
            when (event) {
                IidEvent.RESET -> resetIdentity("reset by the server")
                IidEvent.RESET_IF_REGISTERED -> if (tokenKeys().isNotEmpty()) resetIdentity("full reset by the server")
                IidEvent.DROP_TOKENS -> dropTokens()
            }
        }
    }

    private fun tokenKey(senderId: String, scope: String): String =
        if (scope == DEFAULT_IID_SCOPE) KEY_TOKEN_PREFIX + senderId else "$KEY_TOKEN_PREFIX$senderId|$scope"

    private fun existingInstanceId(): String? {
        val publicKey = prefs.getString(KEY_RSA_PUBLIC, null) ?: return null
        return runCatching { instanceIdFor(Base64.decode(publicKey, Base64.NO_WRAP)) }.getOrNull()
    }

    private suspend fun tokenLocked(senderId: String, scope: String, forceRefresh: Boolean): IidToken {
        val androidId = registrar.androidId()
        if (androidId == 0L) throw IOException("Phone has not checked in")
        if (prefs.contains(KEY_INVALIDATED_GCM_TOKEN)) prefs.edit().remove(KEY_INVALIDATED_GCM_TOKEN).apply()
        val key = tokenKey(senderId, scope)
        val cached = CachedToken.parse(prefs.getString(key, null))
        if (cached != null && cached.isValid(now(), versionCode, androidId)) {
            val refreshDue = forceRefresh && now() - cached.timeMillis >= IID_FORCE_REFRESH_MIN_AGE_MILLIS
            if (!refreshDue) return IidToken(cached.token, instanceId())
            Log.i(TAG, "Registering $senderId/$scope again on request")
        }
        var instanceId = instanceId()
        var token = register(senderId, scope, instanceId)
        if (isResetAnswer(token)) {
            // Play services resets and fails with SERVICE_NOT_AVAILABLE; registering the new Instance ID right away
            // spares the caller its retry backoff.
            resetIdentity("registration answered RST")
            instanceId = instanceId()
            token = register(senderId, scope, instanceId)
            if (isResetAnswer(token)) throw IOException("SERVICE_NOT_AVAILABLE")
        }
        if (!token.startsWith("$instanceId:")) {
            // Play services rejects such a token behind a server flag; it is still a valid registration.
            Log.w(TAG, "Token for $senderId/$scope does not start with the Instance ID")
        }
        prefs.edit().putString(key, CachedToken(token, now(), versionCode, androidId).serialize()).apply()
        return IidToken(token, instanceId)
    }

    private suspend fun register(senderId: String, scope: String, instanceId: String): String =
        registrar.register(senderId, registerExtras(senderId, instanceId, versionCode, versionName, sdkInt, scope))
            .ifEmpty { throw IOException("Empty registration token") }

    private fun tokenKeys() = prefs.all.keys.filter { it.startsWith(KEY_TOKEN_PREFIX) }

    private fun dropTokens() {
        val keys = tokenKeys()
        if (keys.isEmpty()) return
        Log.i(TAG, "Dropping ${keys.size} Instance ID token(s)")
        val editor = prefs.edit()
        keys.forEach { editor.remove(it) }
        editor.commit()
    }

    /** A new key pair is a new Instance ID; [newKeyPair] drops the old one's tokens with it. */
    private fun resetIdentity(reason: String) {
        Log.i(TAG, "Making a new Instance ID: $reason")
        newKeyPair()
        onIdentityReset()
    }

    private fun keyPair(): KeyPair {
        val privateKey = prefs.getString(KEY_RSA_PRIVATE, null)
        val publicKey = prefs.getString(KEY_RSA_PUBLIC, null)
        if (privateKey != null && publicKey != null) {
            runCatching {
                val factory = KeyFactory.getInstance("RSA")
                return KeyPair(
                    factory.generatePublic(X509EncodedKeySpec(Base64.decode(publicKey, Base64.NO_WRAP))),
                    factory.generatePrivate(PKCS8EncodedKeySpec(Base64.decode(privateKey, Base64.NO_WRAP))),
                )
            }.onFailure { Log.w(TAG, "Stored Instance ID key is unreadable, making a new one", it) }
        }
        return newKeyPair()
    }

    private fun newKeyPair(): KeyPair {
        val generated = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        // A new key pair is a new Instance ID: tokens of the old one are dropped with it.
        val editor = prefs.edit()
        tokenKeys().forEach { editor.remove(it) }
        editor.putString(KEY_RSA_PRIVATE, Base64.encodeToString(generated.private.encoded, Base64.NO_WRAP))
            .putString(KEY_RSA_PUBLIC, Base64.encodeToString(generated.public.encoded, Base64.NO_WRAP))
            .commit()
        return generated
    }

    internal data class CachedToken(val token: String, val timeMillis: Long, val versionCode: Int, val androidId: Long) {
        fun isValid(nowMillis: Long, currentVersionCode: Int, currentAndroidId: Long): Boolean =
            token.isNotEmpty() && !isResetAnswer(token) && versionCode == currentVersionCode && androidId == currentAndroidId &&
                    nowMillis >= timeMillis && nowMillis - timeMillis < IID_TOKEN_MAX_AGE_MILLIS

        fun serialize(): String = "$timeMillis|$versionCode|$androidId|$token"

        companion object {
            fun parse(value: String?): CachedToken? {
                val parts = value?.split('|', limit = 4) ?: return null
                if (parts.size != 4) return null
                return CachedToken(
                    token = parts[3],
                    timeMillis = parts[0].toLongOrNull() ?: return null,
                    versionCode = parts[1].toIntOrNull() ?: return null,
                    androidId = parts[2].toLongOrNull() ?: return null,
                )
            }
        }
    }

    companion object {
        /**
         * The Instance ID of a public key: the first 8 bytes of its SHA-1, with the first byte's high nibble set to
         * 0x7, in URL-safe base64 without padding (the ID format of Google's Instance ID library).
         */
        fun instanceIdFor(publicKey: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA1").digest(publicKey)
            val id = digest.copyOf(8)
            id[0] = (0x70 + (id[0].toInt() and 0x0F)).toByte()
            return Base64.encodeToString(id, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        }

        /** The registration extras of Play services' own Instance ID tokens, before the `X-` prefix register3 adds. */
        fun registerExtras(
            sender: String,
            instanceId: String,
            versionCode: Int,
            versionName: String,
            sdkInt: Int,
            scope: String = DEFAULT_IID_SCOPE,
        ): Map<String, String> =
            linkedMapOf(
                "subscription" to sender,
                "X-subscription" to sender,
                "subtype" to sender,
                "X-subtype" to sender,
                "scope" to scope,
                "appid" to instanceId,
                "gmsv" to versionCode.toString(),
                "osv" to sdkInt.toString(),
                "app_ver" to versionCode.toString(),
                "app_ver_name" to versionName,
                "cliv" to "iid-${(versionCode / 1000) * 1000}",
            )

        fun get(context: Context): ConstellationIidTokens = instance ?: synchronized(this) {
            val app = context.applicationContext
            instance ?: ConstellationIidTokens(
                app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
                CheckinIidRegistrar(app),
                onIdentityReset = { ConstellationDeviceKey.get(app).clearAck() },
            ).also { instance = it }
        }

        @Volatile
        private var instance: ConstellationIidTokens? = null
    }
}

/** Registers through microG's check-in credentials, without touching GcmDatabase (Play services is not a push app). */
private class CheckinIidRegistrar(private val context: Context) : IidRegistrar {
    override suspend fun androidId(): Long {
        // The check-in wait posts to a Handler of the calling thread, so it runs on the main thread.
        withContext(Dispatchers.Main) { ensureCheckinIsUpToDate(context) }
        return LastCheckinInfo.read(context).androidId
    }

    override suspend fun register(sender: String, extras: Map<String, String>): String = withContext(Dispatchers.IO) {
        val checkin = LastCheckinInfo.read(context)
        if (checkin.androidId == 0L || checkin.securityToken == 0L) throw IOException("Missing Android ID or security token")
        val request = RegisterRequest().build(context)
            .checkin(checkin)
            .app(Constants.GMS_PACKAGE_NAME, Constants.GMS_PACKAGE_SIGNATURE_SHA1, BuildConfig.VERSION_CODE)
            .sender(sender)
        extras.forEach { (name, value) -> request.extraParam(name, value) }
        val response = request.response
        response.token?.takeIf { it.isNotEmpty() } ?: throw IOException(response.responseText ?: "No registration token")
    }
}
