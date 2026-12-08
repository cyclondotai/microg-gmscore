/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.constellation

import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import com.google.android.gms.constellation.PhoneNumberInfo
import com.google.android.gms.constellation.PhoneNumberVerification
import com.google.android.gms.constellation.VerifyPhoneNumberRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Interceptor
import okhttp3.Response
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import org.microg.gms.common.Constants
import org.microg.gms.constellation.proto.GetVerifiedPhoneNumbersRequest
import org.microg.gms.constellation.proto.IidTokenAuth
import org.microg.gms.constellation.proto.PhoneNumberClient
import org.microg.gms.constellation.proto.PhoneNumberSelection
import org.microg.gms.constellation.proto.RcsState
import org.microg.gms.constellation.proto.RequestInfo
import org.microg.gms.constellation.proto.Timestamp
import org.microg.gms.constellation.proto.VerifiedPhoneNumber
import org.microg.gms.gcm.createGrpcClient
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Policies Play services 26.45 answers from numbers verified before on this device (mode [VerifyPhoneNumberRequest.MODE_LOCAL_READ]). */
internal val LOCAL_READ_POLICIES = setOf("emergency_location", "qrl", "hint")

/** Policies Play services 26.45 answers with a read of verified numbers when the caller leaves the mode to it. */
internal val READ_ONLY_POLICIES = setOf("business_voice", "verifiedsmsconsent", "hint", "nearbysharing")

internal const val EXTRA_PHONE_NUMBER_SELECTION = "phone_number_selection"
internal const val EXTRA_RCS_READ_OPTION = "rcs_read_option"
internal const val EXTRA_CERTIFICATE_HASH = "certificate_hash"
internal const val EXTRA_TOKEN_NONCE = "token_nonce"
internal const val EXTRA_VERIFICATION_MODE = "verification_mode"
internal const val EXTRA_POLICY_ID = "policy_id"
internal const val EXTRA_ID_TOKEN = "id_token"
internal const val EXTRA_RCS_STATE = "rcs_state"
internal const val EXTRA_SIM_SLOT_INDEX = "sim_slot_index"
internal const val EXTRA_VERIFICATION_METHOD = "verification_method"

/** Play services' names of PhoneNumberVerification method codes, as the first API's `verification_method` extra. */
private val VERIFICATION_METHOD_NAMES = mapOf(
    1 to "MO_SMS", 2 to "MT_SMS", 3 to "CARRIER_ID", 5 to "IMSI_LOOKUP", 7 to "REGISTERED_SMS", 8 to "FLASH_CALL", 9 to "TS43"
)

/** How a verification request is answered. */
internal enum class VerifyRoute {
    /** From numbers stored on this device. */
    LOCAL_READ,
    /** From the server's numbers already verified for this device. */
    READ_ONLY,
    /** A new verification (Play services' Sync/Proceed flow; see [ConstellationService]). */
    FULL,
}

/** Play services 26.45's routing of a verification by mode and policy. */
internal fun verifyRoute(mode: Int, policyId: String?): VerifyRoute = when {
    mode == VerifyPhoneNumberRequest.MODE_LOCAL_READ && policyId in LOCAL_READ_POLICIES -> VerifyRoute.LOCAL_READ
    mode == VerifyPhoneNumberRequest.MODE_READ_ONLY -> VerifyRoute.READ_ONLY
    mode == VerifyPhoneNumberRequest.MODE_DEFAULT && policyId in READ_ONLY_POLICIES -> VerifyRoute.READ_ONLY
    else -> VerifyRoute.FULL
}

/** The selections of the first verification API: the bundle's list, else `rcs_read_option`, else verified numbers. */
internal fun selectionsFromBundle(extras: Bundle?): List<Int> {
    extras?.getIntegerArrayList(EXTRA_PHONE_NUMBER_SELECTION)?.filterNotNull()?.takeIf { it.isNotEmpty() }?.let { return it }
    return when (extras?.getString(EXTRA_RCS_READ_OPTION, "")) {
        "READ_PROVISIONED" -> listOf(1, 2)
        "READ_PROVISIONED_ONLY" -> listOf(2)
        else -> listOf(1)
    }
}

/** The value of the `rcs_state` extra: the wire value, or -1 for one this client does not know. */
internal fun rcsStateValue(state: RcsState?): Int = state?.value ?: -1

/**
 * A number the server returned, as stored and handed to callers. [method] (a PhoneNumberVerification method code) and
 * [slotIndex] are known when this phone verified the number itself (Sync/Proceed), not for a read.
 */
internal data class VerifiedNumber(
    val phoneNumber: String,
    val verificationTimeMillis: Long,
    val idToken: String?,
    val rcsState: Int,
    val method: Int = PhoneNumberVerification.METHOD_UNKNOWN,
    val slotIndex: Int = -1,
) {
    fun toPhoneNumberInfo(): PhoneNumberInfo = PhoneNumberInfo(phoneNumber, verificationTimeMillis, Bundle().apply {
        if (!idToken.isNullOrEmpty()) putString(EXTRA_ID_TOKEN, idToken)
        putInt(EXTRA_RCS_STATE, rcsState)
        if (slotIndex >= 0) putString(EXTRA_SIM_SLOT_INDEX, slotIndex.toString())
        VERIFICATION_METHOD_NAMES[method]?.let { putString(EXTRA_VERIFICATION_METHOD, it) }
    })

    fun toPhoneNumberVerification(): PhoneNumberVerification = PhoneNumberVerification(
        phoneNumber, verificationTimeMillis, method, slotIndex, idToken?.takeIf { it.isNotEmpty() },
        Bundle().apply { putInt(EXTRA_RCS_STATE, rcsState) }, PhoneNumberVerification.STATUS_VERIFIED, -1
    )

    companion object {
        fun from(number: VerifiedPhoneNumber): VerifiedNumber? {
            val phoneNumber = number.phone_number?.takeIf { it.isNotEmpty() } ?: return null
            val time = number.verification_time
            return VerifiedNumber(
                phoneNumber,
                (time?.seconds ?: 0L) * 1000L + (time?.nanos ?: 0) / 1_000_000,
                number.id_token,
                rcsStateValue(number.rcs_state),
            )
        }
    }
}

/** What the caller asked the server for. */
internal data class ReadRequest(val selections: List<Int>, val certificateHash: String?, val callingPackage: String, val tokenNonce: String?)

/** The read of numbers the server already verified for this Play services instance. */
internal fun interface VerifiedNumbersReader {
    suspend fun read(request: ReadRequest): List<VerifiedNumber>
}

/** Builds Play services' GetVerifiedPhoneNumbers request. */
internal fun getVerifiedPhoneNumbersRequest(
    sessionId: String,
    iidToken: String,
    signature: ClientSignature?,
    request: ReadRequest,
): GetVerifiedPhoneNumbersRequest = GetVerifiedPhoneNumbersRequest.Builder()
    .session_id(sessionId)
    .iid_token_auth(IidTokenAuth.Builder().apply {
        iid_token(iidToken)
        if (signature != null) {
            client_signature(signature.signature.toByteString())
            signature_time(Timestamp.Builder().seconds(signature.seconds).nanos(signature.nanos).build())
        }
    }.build())
    .selections(request.selections.mapNotNull { PhoneNumberSelection.fromValue(it) })
    .request_info(RequestInfo.Builder().apply {
        request.certificateHash?.takeIf { it.isNotEmpty() }?.let { certificate_hash(it) }
        calling_package(request.callingPackage)
        request.tokenNonce?.takeIf { it.isNotEmpty() }?.let { token_nonce(it) }
    }.build())
    .build()

/**
 * Reads from phonedeviceverification-pa.googleapis.com, authenticated by Play services' token for
 * [ConstellationProjects.READ_ONLY] and a device-key signature. The server checks the signature against the public key
 * a Sync registered for the same Instance ID, so the read only succeeds after this instance's first Sync
 * ([ConstellationVerifier]).
 */
internal class GrpcVerifiedNumbersReader(private val context: Context) : VerifiedNumbersReader {
    override suspend fun read(request: ReadRequest): List<VerifiedNumber> {
        val token = ConstellationIidTokens.get(context).token(ConstellationProjects.READ_ONLY).token
        val signature = ConstellationDeviceKey.get(context).sign(token)
        val body = getVerifiedPhoneNumbersRequest(UUID.randomUUID().toString(), token, signature, request)
        val response = withContext(Dispatchers.IO) {
            val call = createGrpcClient<PhoneNumberClient>(PHONE_DEVICE_VERIFICATION_BASE_URL, PhoneDeviceVerificationHeaders)
                .GetVerifiedPhoneNumbers()
            call.timeout.timeout(READ_ONLY_DEADLINE_MILLIS, TimeUnit.MILLISECONDS)
            call.executeBlocking(body)
        }
        return response.phone_numbers.mapNotNull { VerifiedNumber.from(it) }
    }
}

/** The headers Play services sends to the verification backend; no account, so no OAuth token. */
internal object PhoneDeviceVerificationHeaders : Interceptor {
    val headers = mapOf(
        "X-Goog-Api-Key" to PHONE_DEVICE_VERIFICATION_API_KEY,
        "X-Android-Package" to Constants.GMS_PACKAGE_NAME,
        // Play services sends its certificate's SHA-1 in upper-case hex.
        "X-Android-Cert" to Constants.GMS_PACKAGE_SIGNATURE_SHA1.uppercase(Locale.ROOT),
    )

    override fun intercept(chain: Interceptor.Chain): Response {
        val builder = chain.request().newBuilder()
        headers.forEach { (name, value) -> builder.header(name, value) }
        return chain.proceed(builder.build())
    }
}

/** Numbers the server returned before, for the local read (Play services keeps its own verification records). */
internal class VerifiedNumberStore(private val prefs: SharedPreferences) {
    fun load(): List<VerifiedNumber> = runCatching {
        val array = JSONArray(prefs.getString(KEY_NUMBERS, "[]"))
        (0 until array.length()).map { index ->
            val item = array.getJSONObject(index)
            VerifiedNumber(
                item.getString("phoneNumber"),
                item.optLong("verificationTimeMillis"),
                item.optString("idToken").takeIf { it.isNotEmpty() },
                item.optInt("rcsState", -1),
            )
        }
    }.getOrDefault(emptyList())

    /** Keeps [numbers] merged by number, the newest verification of each. */
    fun save(numbers: List<VerifiedNumber>) {
        if (numbers.isEmpty()) return
        val merged = (load() + numbers).groupBy { it.phoneNumber }.values.map { same -> same.maxBy { it.verificationTimeMillis } }
        val array = JSONArray()
        merged.forEach {
            array.put(JSONObject().apply {
                put("phoneNumber", it.phoneNumber)
                put("verificationTimeMillis", it.verificationTimeMillis)
                // ID tokens are minted per caller and nonce; a stored one is not handed to another request.
                put("rcsState", it.rcsState)
            })
        }
        prefs.edit().putString(KEY_NUMBERS, array.toString()).apply()
    }

    companion object {
        private const val PREFS_NAME = "constellation_verified_numbers"
        private const val KEY_NUMBERS = "numbers"

        fun get(context: Context) = VerifiedNumberStore(context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))
    }
}
