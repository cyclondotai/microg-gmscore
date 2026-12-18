/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.constellation

import android.content.Context
import android.os.Bundle
import android.os.Parcel
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.api.ApiMetadata
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.internal.ConnectionInfo
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.internal.IGmsCallbacks
import com.google.android.gms.constellation.GetIidTokenRequest
import com.google.android.gms.constellation.GetIidTokenResponse
import com.google.android.gms.constellation.GetPnvCapabilitiesRequest
import com.google.android.gms.constellation.GetPnvCapabilitiesResponse
import com.google.android.gms.constellation.PhoneNumberInfo
import com.google.android.gms.constellation.VerifyPhoneNumberRequest
import com.google.android.gms.constellation.VerifyPhoneNumberResponse
import com.google.android.gms.constellation.internal.IConstellationApiService
import com.google.android.gms.constellation.internal.IConstellationCallbacks
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.microg.gms.BaseService
import org.microg.gms.common.GmsService
import org.microg.gms.common.PackageUtils
import org.microg.gms.utils.warnOnTransactionIssues

private const val TAG = "GmsConstellation"

/**
 * Constellation service 155 (`com.google.android.gms.constellation.service.START`): Play services' own Instance ID
 * tokens, SIM verification capabilities and reads of verified phone numbers.
 *
 * Google Messages asks it for Play services' token for project 466216207879 before it provisions RCS and retries
 * forever without one (CYC-3310). A full phone number verification (UPI mode 5, Google Messages' am_profiles) runs
 * Play services' Sync/Proceed flow with SMS or carrier challenges ([ConstellationVerifier], CYC-4248); when it
 * verifies nothing, the request fails with [ConstellationStatusCodes.API_DISABLED] (see [ConstellationOperations.verify]).
 *
 * Only microG itself and Google-signed first-party apps may call it (matching Play services 26.45), protecting
 * Play services' shared IID tokens, device-key signatures, verified numbers and privileged SIM/IMSI reads.
 */
class ConstellationService : BaseService(TAG, GmsService.CONSTELLATION) {
    override fun handleServiceRequest(callback: IGmsCallbacks, request: GetServiceRequest, service: GmsService) {
        val packageName = PackageUtils.getAndCheckCallingPackage(this, request.packageName)
            ?: throw IllegalArgumentException("Missing package name")
        callback.onPostInitCompleteWithConnectionInfo(
            ConnectionResult.SUCCESS,
            ConstellationServiceImpl(
                ConstellationOperations.create(this),
                packageName,
                lifecycle,
                authorizeCaller = { isFirstPartyConstellationCaller(this, packageName) },
            ).asBinder(),
            ConnectionInfo().apply { features = CONSTELLATION_FEATURES }
        )
    }
}

/** What each Constellation call answers, independent of the binder. */
internal class ConstellationOperations(
    private val iidTokens: ConstellationIidTokens,
    private val signer: (String) -> ClientSignature,
    private val reader: VerifiedNumbersReader,
    private val store: VerifiedNumberStore,
    private val activeSims: () -> List<ActiveSim>,
    private val fullVerifier: FullVerifier? = null,
) {
    suspend fun getIidToken(request: GetIidTokenRequest?): Pair<Status, GetIidTokenResponse?> = try {
        val token = iidTokens.token(request?.projectNumber ?: ConstellationProjects.DEFAULT, request?.forceRefresh == true)
        val signature = runCatching { withContext(Dispatchers.IO) { signer(token.token) } }
            .onFailure { Log.w(TAG, "getIidToken: no client signature", it) }
            .getOrNull()
        Status.SUCCESS to GetIidTokenResponse(token.token, token.instanceId, signature?.signature, signature?.timeMillis ?: 0L)
    } catch (e: Exception) {
        Log.w(TAG, "getIidToken failed: ${e.javaClass.simpleName}: ${e.message}")
        Status(ConstellationStatusCodes.IID_FAILED, e.message) to null
    }

    fun getPnvCapabilities(request: GetPnvCapabilitiesRequest?): Pair<Status, GetPnvCapabilitiesResponse?> = try {
        Status.SUCCESS to pnvCapabilities(activeSims(), request)
    } catch (e: SecurityException) {
        Log.w(TAG, "getPnvCapabilities: no phone state permission", e)
        Status(ConstellationStatusCodes.NOT_FIRST_PARTY, e.message) to null
    } catch (e: Exception) {
        Log.w(TAG, "getPnvCapabilities failed: ${e.javaClass.simpleName}: ${e.message}")
        Status(ConstellationStatusCodes.READ_FAILED, e.message) to null
    }

    /** The second verification API ([IConstellationCallbacks.onPhoneNumberVerificationsCompleted]). */
    suspend fun verifyPhoneNumber(request: VerifyPhoneNumberRequest?, callingPackage: String): Pair<Status, VerifyPhoneNumberResponse> = try {
        val route = verifyRoute(request?.mode ?: VerifyPhoneNumberRequest.MODE_DEFAULT, request?.policyId)
        val readRequest = ReadRequest(
            selections = request?.phoneNumberSelection?.filterNotNull()?.takeIf { it.isNotEmpty() } ?: listOf(1),
            certificateHash = request?.idTokenRequest?.certificateHash,
            callingPackage = callingPackage,
            tokenNonce = request?.idTokenRequest?.tokenNonce,
        )
        val (status, numbers) = verify(route, readRequest) { FullVerificationRequest.from(request, callingPackage) }
        status to VerifyPhoneNumberResponse(numbers.map { it.toPhoneNumberVerification() }.toTypedArray(), Bundle.EMPTY)
    } catch (e: Exception) {
        Log.w(TAG, "verifyPhoneNumber failed: ${e.javaClass.simpleName}: ${e.message}")
        Status(ConstellationStatusCodes.READ_FAILED, e.message) to VerifyPhoneNumberResponse(emptyArray(), Bundle.EMPTY)
    }

    /** The first verification API ([IConstellationCallbacks.onPhoneNumberVerified]), configured by bundle. */
    suspend fun verifyPhoneNumberV1(extras: Bundle?, callingPackage: String): Pair<Status, List<PhoneNumberInfo>> = try {
        val route = verifyRoute(extras?.getInt(EXTRA_VERIFICATION_MODE, VerifyPhoneNumberRequest.MODE_DEFAULT) ?: 0, extras?.getString(EXTRA_POLICY_ID))
        val readRequest = ReadRequest(
            selections = selectionsFromBundle(extras),
            certificateHash = extras?.getString(EXTRA_CERTIFICATE_HASH),
            callingPackage = callingPackage,
            tokenNonce = extras?.getString(EXTRA_TOKEN_NONCE),
        )
        val (status, numbers) = verify(route, readRequest) { FullVerificationRequest.fromBundle(extras, callingPackage) }
        status to numbers.map { it.toPhoneNumberInfo() }
    } catch (e: Exception) {
        Log.w(TAG, "verifyPhoneNumberV1 failed: ${e.javaClass.simpleName}: ${e.message}")
        Status(ConstellationStatusCodes.READ_FAILED, e.message) to emptyList()
    }

    /**
     * A SIM-specific RCS request needs a matching SIM association, which the device-wide read lacks.
     * Other full requests first read the numbers already verified for this instance (one call, no SMS).
     * When there are none the service runs Play services' Sync/Proceed flow ([fullVerifier]). One that still verifies nothing
     * (no SIM, a rejected Sync, an unsupported or failed challenge) is answered with
     * [ConstellationStatusCodes.API_DISABLED], not Play services' [ConstellationStatusCodes.NO_NUMBER_VERIFIED]:
     * Google Messages' UPI step (`VerifyMsisdnState`) retries 7, 8, 20 and 5002 forever, and falls back to its
     * carrier (header enrichment, IMSI, SMS OTP) provisioning on any other code unless the carrier requires UPI.
     */
    private suspend fun verify(route: VerifyRoute, request: ReadRequest, fullRequest: () -> FullVerificationRequest): Pair<Status, List<VerifiedNumber>> {
        if (route == VerifyRoute.LOCAL_READ) return Status.SUCCESS to store.load()
        val full = if (route == VerifyRoute.FULL) fullRequest() else null
        if (full?.requestedRcsImsis != null) return fullVerification(full)
        val numbers = try {
            reader.read(request).also { store.save(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Read of verified numbers failed: ${e.javaClass.simpleName}: ${e.message}")
            if (route == VerifyRoute.READ_ONLY) return Status(ConstellationStatusCodes.READ_FAILED, e.message) to emptyList()
            emptyList()
        }
        if (full != null && numbers.isEmpty()) return fullVerification(full)
        return Status.SUCCESS to numbers
    }

    private suspend fun fullVerification(request: FullVerificationRequest): Pair<Status, List<VerifiedNumber>> {
        val verifier = fullVerifier ?: return fullVerificationUnavailable()
        val verified = try {
            verifier.verify(request)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Phone number verification failed: ${e.javaClass.simpleName}: ${e.message}")
            return fullVerificationUnavailable()
        }
        if (verified.isEmpty()) return fullVerificationUnavailable()
        // A single line's result cannot replace the device-wide snapshot used by local reads.
        if (request.requestedRcsImsis == null) store.save(verified)
        return Status.SUCCESS to verified
    }

    private fun fullVerificationUnavailable(): Pair<Status, List<VerifiedNumber>> =
        Status(ConstellationStatusCodes.API_DISABLED, FULL_VERIFICATION_UNAVAILABLE) to emptyList()

    companion object {
        const val FULL_VERIFICATION_UNAVAILABLE = "Phone number verification is not available"

        fun create(context: Context): ConstellationOperations {
            val deviceKey = ConstellationDeviceKey.get(context)
            return ConstellationOperations(
                iidTokens = ConstellationIidTokens.get(context),
                signer = { token -> deviceKey.sign(token) },
                reader = GrpcVerifiedNumbersReader(context.applicationContext),
                store = VerifiedNumberStore.get(context),
                activeSims = { readActiveSims(context.applicationContext) },
                fullVerifier = ConstellationVerifier.get(context),
            )
        }
    }
}

internal class ConstellationServiceImpl(
    private val operations: ConstellationOperations,
    private val packageName: String,
    override val lifecycle: Lifecycle,
    private val authorizeCaller: () -> Boolean = { true },
) : IConstellationApiService.Stub(), LifecycleOwner {

    private fun unauthorizedStatus() = Status(ConstellationStatusCodes.NOT_FIRST_PARTY, "Caller $packageName is not authorized")

    override fun verifyPhoneNumberV1(callbacks: IConstellationCallbacks?, extras: Bundle?, apiMetadata: ApiMetadata?) {
        Log.d(TAG, "verifyPhoneNumberV1($packageName): policy=${runCatching { extras?.getString(EXTRA_POLICY_ID) }.getOrNull()}")
        if (!authorizeCaller()) {
            Log.w(TAG, "verifyPhoneNumberV1($packageName): unauthorized caller")
            runCatching { callbacks?.onPhoneNumberVerified(unauthorizedStatus(), emptyList(), ApiMetadata.DEFAULT) }
                .onFailure { Log.w(TAG, "verifyPhoneNumberV1: callback failed", it) }
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            val (status, numbers) = operations.verifyPhoneNumberV1(extras, packageName)
            runCatching { callbacks?.onPhoneNumberVerified(status, numbers, ApiMetadata.DEFAULT) }
                .onFailure { Log.w(TAG, "verifyPhoneNumberV1: callback failed", it) }
        }
    }

    /**
     * One-time verification always runs Play services' full flow (feature `one_time_verification`, not advertised):
     * answered with "API disabled" like Play services when the feature is off.
     */
    override fun verifyPhoneNumberSingleUse(callbacks: IConstellationCallbacks?, extras: Bundle?, apiMetadata: ApiMetadata?) {
        Log.d(TAG, "verifyPhoneNumberSingleUse($packageName): not supported")
        val status = if (authorizeCaller()) Status(ConstellationStatusCodes.API_DISABLED) else unauthorizedStatus()
        runCatching { callbacks?.onPhoneNumberVerified(status, emptyList(), ApiMetadata.DEFAULT) }
            .onFailure { Log.w(TAG, "verifyPhoneNumberSingleUse: callback failed", it) }
    }

    override fun verifyPhoneNumber(callbacks: IConstellationCallbacks?, request: VerifyPhoneNumberRequest?, apiMetadata: ApiMetadata?) {
        Log.d(TAG, "verifyPhoneNumber($packageName): $request")
        if (!authorizeCaller()) {
            Log.w(TAG, "verifyPhoneNumber($packageName): unauthorized caller")
            runCatching { callbacks?.onPhoneNumberVerificationsCompleted(unauthorizedStatus(), VerifyPhoneNumberResponse(emptyArray(), Bundle.EMPTY), ApiMetadata.DEFAULT) }
                .onFailure { Log.w(TAG, "verifyPhoneNumber: callback failed", it) }
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            val (status, response) = operations.verifyPhoneNumber(request, packageName)
            runCatching { callbacks?.onPhoneNumberVerificationsCompleted(status, response, ApiMetadata.DEFAULT) }
                .onFailure { Log.w(TAG, "verifyPhoneNumber: callback failed", it) }
        }
    }

    override fun getIidToken(callbacks: IConstellationCallbacks?, request: GetIidTokenRequest?, apiMetadata: ApiMetadata?) {
        Log.d(TAG, "getIidToken($packageName): $request")
        if (!authorizeCaller()) {
            Log.w(TAG, "getIidToken($packageName): unauthorized caller")
            runCatching { callbacks?.onIidTokenGenerated(unauthorizedStatus(), null, ApiMetadata.DEFAULT) }
                .onFailure { Log.w(TAG, "getIidToken: callback failed", it) }
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            val (status, response) = operations.getIidToken(request)
            runCatching { callbacks?.onIidTokenGenerated(status, response, ApiMetadata.DEFAULT) }
                .onFailure { Log.w(TAG, "getIidToken: callback failed", it) }
        }
    }

    override fun getPnvCapabilities(callbacks: IConstellationCallbacks?, request: GetPnvCapabilitiesRequest?, apiMetadata: ApiMetadata?) {
        Log.d(TAG, "getPnvCapabilities($packageName): $request")
        if (!authorizeCaller()) {
            Log.w(TAG, "getPnvCapabilities($packageName): unauthorized caller")
            runCatching { callbacks?.onGetPnvCapabilitiesCompleted(unauthorizedStatus(), null, ApiMetadata.DEFAULT) }
                .onFailure { Log.w(TAG, "getPnvCapabilities: callback failed", it) }
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            val (status, response) = operations.getPnvCapabilities(request)
            runCatching { callbacks?.onGetPnvCapabilitiesCompleted(status, response, ApiMetadata.DEFAULT) }
                .onFailure { Log.w(TAG, "getPnvCapabilities: callback failed", it) }
        }
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean =
        warnOnTransactionIssues(code, reply, flags, TAG) { super.onTransact(code, data, reply, flags) }
}
