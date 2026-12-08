/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.constellation

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.os.Build
import android.os.Process
import android.os.UserManager
import android.util.Base64
import android.util.Log
import com.google.android.gms.BuildConfig
import com.google.android.gms.droidguard.DroidGuardClient
import com.google.android.gms.tasks.await
import com.squareup.wire.GrpcCall
import com.squareup.wire.GrpcException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okio.ByteString.Companion.toByteString
import org.microg.gms.checkin.LastCheckinInfo
import org.microg.gms.constellation.proto.ClientAuth
import org.microg.gms.constellation.proto.ClientInfo
import org.microg.gms.constellation.proto.DeviceId
import org.microg.gms.constellation.proto.DeviceSignals
import org.microg.gms.constellation.proto.DeviceType
import org.microg.gms.constellation.proto.DroidGuardToken
import org.microg.gms.constellation.proto.GetConsentRequest
import org.microg.gms.constellation.proto.GetConsentResponse
import org.microg.gms.constellation.proto.NetworkAvailability
import org.microg.gms.constellation.proto.NetworkConnectionState
import org.microg.gms.constellation.proto.NetworkInfo
import org.microg.gms.constellation.proto.NetworkType
import org.microg.gms.constellation.proto.PhoneDeviceVerificationClient
import org.microg.gms.constellation.proto.ProceedRequest
import org.microg.gms.constellation.proto.ProceedResponse
import org.microg.gms.constellation.proto.PublicKeyStatus
import org.microg.gms.constellation.proto.RequestHeader
import org.microg.gms.constellation.proto.ResponseHeader
import org.microg.gms.constellation.proto.SetConsentRequest
import org.microg.gms.constellation.proto.SetConsentResponse
import org.microg.gms.constellation.proto.SimCountries
import org.microg.gms.constellation.proto.SyncRequest
import org.microg.gms.constellation.proto.SyncResponse
import org.microg.gms.constellation.proto.SyncTrigger
import org.microg.gms.constellation.proto.Timestamp
import org.microg.gms.constellation.proto.Trigger
import org.microg.gms.constellation.proto.UserProfileType
import org.microg.gms.gcm.createGrpcClient
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

private const val TAG = "ConstellationRpc"

/** Play services' deadline for Sync, Proceed and the consent calls (max of 10 s and its 60 s flag). */
internal const val RPC_DEADLINE_MILLIS = 60_000L

/** The DroidGuard flow every PhoneDeviceVerification call attaches (Play services flag `droid_guard_flow_name`). */
internal const val DROIDGUARD_FLOW = "constellation_verify"

/** The `rpc` value each call binds its DroidGuard result to. */
internal object DroidGuardRpc {
    const val SYNC = "sync"
    const val PROCEED = "proceed"
    const val GET_CONSENT = "getConsent"
    const val SET_CONSENT = "setConsent"
}

/** gRPC status codes the verification flow reacts to. */
internal object GrpcCodes {
    const val INVALID_ARGUMENT = 3
    const val PERMISSION_DENIED = 7
    const val FAILED_PRECONDITION = 9
    const val UNAVAILABLE = 14
    const val UNAUTHENTICATED = 16
}

/** A failed PhoneDeviceVerification call: [code] is the gRPC status, 0 when the call never got an answer. */
internal class PdvRpcException(val code: Int, message: String?, cause: Throwable? = null) : IOException(message, cause)

/** The four RPCs of `PhoneDeviceVerification`; failures are [PdvRpcException]s. */
internal interface PhoneDeviceVerificationTransport {
    suspend fun sync(request: SyncRequest): SyncResponse
    suspend fun proceed(request: ProceedRequest): ProceedResponse
    suspend fun getConsent(request: GetConsentRequest): GetConsentResponse
    suspend fun setConsent(request: SetConsentRequest): SetConsentResponse
}

/** Calls phonedeviceverification-pa.googleapis.com with Play services' headers ([PhoneDeviceVerificationHeaders]). */
internal class GrpcPhoneDeviceVerificationTransport : PhoneDeviceVerificationTransport {
    private val client by lazy {
        createGrpcClient<PhoneDeviceVerificationClient>(PHONE_DEVICE_VERIFICATION_BASE_URL, PhoneDeviceVerificationHeaders)
    }

    private suspend fun <S : Any, R : Any> execute(name: String, call: GrpcCall<S, R>, request: S): R = withContext(Dispatchers.IO) {
        call.timeout.timeout(RPC_DEADLINE_MILLIS, TimeUnit.MILLISECONDS)
        try {
            call.executeBlocking(request)
        } catch (e: GrpcException) {
            throw PdvRpcException(e.grpcStatus.code, "$name: ${e.grpcStatus.name} ${e.grpcMessage.orEmpty()}", e)
        } catch (e: IOException) {
            throw PdvRpcException(0, "$name: ${e.javaClass.simpleName}", e)
        }
    }

    override suspend fun sync(request: SyncRequest) = execute("Sync", client.Sync(), request)
    override suspend fun proceed(request: ProceedRequest) = execute("Proceed", client.Proceed(), request)
    override suspend fun getConsent(request: GetConsentRequest) = execute("GetConsent", client.GetConsent(), request)
    override suspend fun setConsent(request: SetConsentRequest) = execute("SetConsent", client.SetConsent(), request)
}

/** Runs one DroidGuard flow and returns its result string. */
internal fun interface DroidGuardRunner {
    suspend fun run(flow: String, data: Map<String, String>): String
}

/** microG's DroidGuard, in its own process like every other DroidGuard flow. The verdict is Google's to judge. */
internal class MicrogDroidGuardRunner(private val context: Context) : DroidGuardRunner {
    override suspend fun run(flow: String, data: Map<String, String>): String =
        DroidGuardClient.getResults(context, flow, data).await()
}

/**
 * The `iidHash` a DroidGuard result is bound to: SHA-256 of the Instance ID token, zero-padded to 64 bytes, in
 * standard Base64 without padding, cut to 32 characters (so the first 24 bytes of the hash).
 */
internal fun constellationIidHash(iidToken: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(iidToken.toByteArray(Charsets.UTF_8))
    return Base64.encodeToString(digest.copyOf(64), Base64.NO_PADDING or Base64.NO_WRAP).substring(0, 32)
}

/** Play services' `Timestamp` of a time in milliseconds. */
internal fun timestampOf(millis: Long) = Timestamp(seconds = Math.floorDiv(millis, 1000L), nanos = (Math.floorMod(millis, 1000L) * 1_000_000L).toInt())

/** Milliseconds of a `Timestamp`, or null when it is unset. */
internal fun Timestamp?.toMillis(): Long? = this?.let { (it.seconds ?: 0L) * 1000L + (it.nanos ?: 0) / 1_000_000 }

/**
 * DroidGuard results for the verification calls. The server may answer one with a token that stands in for later
 * results until it expires (Play services flag `is_droid_guard_token_stored`, on by default); this class keeps it.
 */
internal class ConstellationDroidGuard(
    private val prefs: SharedPreferences,
    private val runner: DroidGuardRunner,
    private val now: () -> Long = System::currentTimeMillis,
    private val timeoutMillis: Long = DROIDGUARD_TIMEOUT_MILLIS,
) {
    /** The stored token while it is valid. */
    fun storedToken(): String? {
        val token = prefs.getString(KEY_TOKEN, null)?.takeIf { it.isNotEmpty() } ?: return null
        return token.takeIf { prefs.getLong(KEY_TOKEN_EXPIRY, 0L) > now() }
    }

    /** The device signals for [rpc]: the stored token, else a fresh result bound to [iidToken]. */
    suspend fun signals(iidToken: String, rpc: String): DeviceSignals {
        storedToken()?.let { return DeviceSignals(droidguard_token = it) }
        val result = try {
            withTimeoutOrNull(timeoutMillis) {
                runner.run(DROIDGUARD_FLOW, mapOf("iidHash" to constellationIidHash(iidToken), "rpc" to rpc))
            }.also { if (it == null) Log.w(TAG, "DroidGuard for $rpc timed out after ${timeoutMillis}ms") }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The request still goes out; the server decides what an attempt without a result gets.
            Log.w(TAG, "DroidGuard for $rpc failed: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
        return DeviceSignals(droidguard_result = result?.takeIf { it.isNotEmpty() })
    }

    /** Keeps a token the server issued. */
    fun onToken(token: DroidGuardToken?) {
        val value = token?.token?.takeIf { it.isNotEmpty() } ?: return
        prefs.edit().putString(KEY_TOKEN, value).putLong(KEY_TOKEN_EXPIRY, token.expire_time.toMillis() ?: 0L).apply()
    }

    /** Drops the token after the server rejected a request (Play services does so for suspicious-client errors). */
    fun onRejected(code: Int) {
        if (code == GrpcCodes.PERMISSION_DENIED || code == GrpcCodes.UNAUTHENTICATED || code == GrpcCodes.FAILED_PRECONDITION) {
            prefs.edit().remove(KEY_TOKEN).remove(KEY_TOKEN_EXPIRY).apply()
        }
    }

    companion object {
        private const val KEY_TOKEN = "droidguard_token"
        private const val KEY_TOKEN_EXPIRY = "droidguard_token_expiry"
        internal const val DROIDGUARD_TIMEOUT_MILLIS = 30_000L
    }
}

/** The Android IDs ClientInfo.device_id names. */
internal data class DeviceIdentity(val primaryAndroidId: Long, val userSerial: Long, val userAndroidId: Long)

/** What ClientInfo says about the phone besides its SIMs. */
internal data class ClientEnvironment(
    val identity: DeviceIdentity,
    val locale: String,
    val gmsVersionCode: Int,
    val gmsVersionName: String,
    val sdkInt: Int,
    val model: String,
    val manufacturer: String,
    val fingerprint: String,
    val managedProfile: Boolean,
    val networks: List<NetworkInfo>,
)

@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
internal fun readClientEnvironment(context: Context): ClientEnvironment {
    val androidId = LastCheckinInfo.read(context).androidId
    val userManager = context.getSystemService(UserManager::class.java)
    val networks = runCatching {
        context.getSystemService(ConnectivityManager::class.java)?.allNetworkInfo.orEmpty()
            .filter { it.type == ConnectivityManager.TYPE_MOBILE || it.type == ConnectivityManager.TYPE_WIFI }
            .map { info ->
                NetworkInfo(
                    type = if (info.type == ConnectivityManager.TYPE_MOBILE) NetworkType.NETWORK_TYPE_MOBILE else NetworkType.NETWORK_TYPE_WIFI,
                    state = when (info.state) {
                        android.net.NetworkInfo.State.CONNECTING -> NetworkConnectionState.NETWORK_CONNECTION_STATE_CONNECTING
                        android.net.NetworkInfo.State.CONNECTED -> NetworkConnectionState.NETWORK_CONNECTION_STATE_CONNECTED
                        android.net.NetworkInfo.State.DISCONNECTING -> NetworkConnectionState.NETWORK_CONNECTION_STATE_DISCONNECTING
                        android.net.NetworkInfo.State.DISCONNECTED -> NetworkConnectionState.NETWORK_CONNECTION_STATE_DISCONNECTED
                        android.net.NetworkInfo.State.SUSPENDED -> NetworkConnectionState.NETWORK_CONNECTION_STATE_SUSPENDED
                        else -> NetworkConnectionState.NETWORK_CONNECTION_STATE_UNKNOWN
                    },
                    availability = if (info.isAvailable) NetworkAvailability.NETWORK_AVAILABILITY_AVAILABLE else NetworkAvailability.NETWORK_AVAILABILITY_UNAVAILABLE,
                )
            }
    }.getOrDefault(emptyList())
    val locale = Locale.getDefault()
    return ClientEnvironment(
        identity = DeviceIdentity(
            primaryAndroidId = androidId,
            userSerial = userManager?.getSerialNumberForUser(Process.myUserHandle()) ?: 0L,
            userAndroidId = androidId,
        ),
        locale = "${locale.language}_${locale.country}",
        gmsVersionCode = BuildConfig.VERSION_CODE,
        gmsVersionName = BuildConfig.VERSION_NAME,
        sdkInt = Build.VERSION.SDK_INT,
        model = Build.MODEL,
        manufacturer = Build.MANUFACTURER,
        fingerprint = Build.FINGERPRINT,
        managedProfile = userManager?.isManagedProfile == true,
        networks = networks,
    )
}

/** One verification run: its Sync and Proceed calls share the session ID, the token and the SIMs. */
internal class VerificationSession(
    val id: String,
    val iidToken: String,
    val sims: List<SimSnapshot>,
    val trigger: SyncTrigger = SyncTrigger.SYNC_TRIGGER_API_CALL,
)

/**
 * Builds Play services' RequestHeader. ClientInfo always carries the device key's public half; once the server has
 * acknowledged it ([ConstellationDeviceKey.isPublicKeyAcked]), calls that ask for it also carry ClientAuth, a
 * signature over `<iid token>:<seconds>:<nanos>`.
 */
internal class RequestHeaderFactory(
    private val deviceKey: ConstellationDeviceKey,
    private val droidGuard: ConstellationDroidGuard,
    private val environment: () -> ClientEnvironment,
    private val now: () -> Long = System::currentTimeMillis,
) {
    suspend fun build(
        session: VerificationSession,
        rpc: String,
        withClientAuth: Boolean,
        withDroidGuard: Boolean,
        signatureTimeMillis: Long = now(),
    ): RequestHeader {
        val env = environment()
        val deviceId = DeviceId(
            iid_token = session.iidToken,
            primary_device_android_id = env.identity.primaryAndroidId,
            user_serial = env.identity.userSerial,
            user_android_id = env.identity.userAndroidId,
        )
        val clientInfo = ClientInfo(
            device_id = deviceId,
            public_key = deviceKey.publicKey.toByteString(),
            locale = env.locale,
            gmscore_version = env.gmsVersionCode / 1000,
            gmscore_version_name = env.gmsVersionName,
            sdk_version = env.sdkInt,
            device_signals = if (withDroidGuard) droidGuard.signals(session.iidToken, rpc) else null,
            profile_type = if (env.managedProfile) UserProfileType.USER_PROFILE_TYPE_MANAGED else UserProfileType.USER_PROFILE_TYPE_REGULAR,
            countries = SimCountries(
                network_country_iso = session.sims.mapNotNull { it.networkCountryIso?.takeIf { iso -> iso.isNotEmpty() } },
                sim_country_iso = session.sims.mapNotNull { it.simCountryIso?.takeIf { iso -> iso.isNotEmpty() } },
            ),
            networks = env.networks,
            model = env.model,
            manufacturer = env.manufacturer,
            device_type = DeviceType.DEVICE_TYPE_PHONE,
            standalone_wearable = false,
            fingerprint = env.fingerprint,
        )
        val clientAuth = if (withClientAuth && deviceKey.isPublicKeyAcked) {
            val signature = deviceKey.sign(session.iidToken, signatureTimeMillis)
            ClientAuth(
                device_id = deviceId,
                signature = signature.signature.toByteString(),
                signature_time = Timestamp(seconds = signature.seconds, nanos = signature.nanos),
            )
        } else null
        return RequestHeader(
            client_info = clientInfo,
            client_auth = clientAuth,
            session_id = session.id,
            trigger = Trigger(trigger = session.trigger),
        )
    }

    /** Records the server's acknowledgement of the public key ([ResponseHeader.public_key_ack]). */
    fun onResponseHeader(header: ResponseHeader?) {
        if (header?.public_key_ack?.status == PublicKeyStatus.PUBLIC_KEY_STATUS_ACKED && !deviceKey.isPublicKeyAcked) {
            Log.i(TAG, "The verification backend acknowledged the device key")
            deviceKey.markPublicKeyAcked()
        }
    }
}
