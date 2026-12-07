/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.constellation

import android.content.Context
import android.os.Parcel
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.asterism.AsterismClient
import com.google.android.gms.asterism.GetAsterismConsentRequest
import com.google.android.gms.asterism.GetAsterismConsentResponse
import com.google.android.gms.asterism.SetAsterismConsentRequest
import com.google.android.gms.asterism.SetAsterismConsentResponse
import com.google.android.gms.asterism.internal.IAsterismApiService
import com.google.android.gms.asterism.internal.IAsterismCallbacks
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.api.ApiMetadata
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.internal.ConnectionInfo
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.internal.IGmsCallbacks
import kotlinx.coroutines.launch
import org.microg.gms.BaseService
import org.microg.gms.common.GmsService
import org.microg.gms.common.PackageUtils
import org.microg.gms.utils.warnOnTransactionIssues

private const val TAG = "GmsAsterism"

/**
 * Asterism service 199 (`com.google.android.gms.asterism.service.START`): consents of apps that use verified phone
 * numbers. Google Messages records its phone number verification consent here before it asks Constellation to
 * verify the number. Consents are kept on the phone; each answer carries Play services' token for the Asterism project.
 *
 * Only microG itself and Google-signed first-party apps may call it (matching Play services 26.45), and consent
 * slots are scoped per authenticated calling package so one app cannot overwrite another app's consent state.
 */
class AsterismService : BaseService(TAG, GmsService.ASTERISM) {
    override fun handleServiceRequest(callback: IGmsCallbacks, request: GetServiceRequest, service: GmsService) {
        val packageName = PackageUtils.getAndCheckCallingPackage(this, request.packageName)
            ?: throw IllegalArgumentException("Missing package name")
        callback.onPostInitCompleteWithConnectionInfo(
            ConnectionResult.SUCCESS,
            AsterismServiceImpl(
                AsterismOperations.create(this),
                packageName,
                lifecycle,
                authorizeCaller = { isFirstPartyConstellationCaller(this, packageName) },
            ).asBinder(),
            ConnectionInfo().apply { features = ASTERISM_FEATURES }
        )
    }
}

/** What each Asterism call answers, independent of the binder. */
internal class AsterismOperations(
    private val iidTokens: ConstellationIidTokens,
    private val store: AsterismConsentStore,
) {
    suspend fun getConsent(request: GetAsterismConsentRequest?, ownerPackage: String = ""): Pair<Status, GetAsterismConsentResponse?> = try {
        asterismProblemWith(request)?.let { return Status(AsterismStatusCodes.INVALID_ARGUMENT, it) to null }
        request!!
        val consent = store.get(request.asterismClient, ownerPackage)
        val token = asterismToken()
        Status.SUCCESS to GetAsterismConsentResponse(
            request.requestCode, consent?.value ?: AsterismClient.CONSENT_UNKNOWN, token?.token, token?.instanceId, consent?.version ?: 0
        )
    } catch (e: Exception) {
        Log.w(TAG, "getConsent failed: ${e.javaClass.simpleName}: ${e.message}")
        Status(AsterismStatusCodes.INTERNAL_ERROR, e.message) to null
    }

    suspend fun setConsent(request: SetAsterismConsentRequest?, ownerPackage: String = ""): Pair<Status, SetAsterismConsentResponse?> = try {
        asterismProblemWith(request)?.let { return Status(AsterismStatusCodes.INVALID_ARGUMENT, it) to null }
        request!!
        store.record(request, ownerPackage)
        val token = asterismToken()
        Status.SUCCESS to SetAsterismConsentResponse(request.requestCode, token?.token, token?.instanceId)
    } catch (e: Exception) {
        Log.w(TAG, "setConsent failed: ${e.javaClass.simpleName}: ${e.message}")
        Status(AsterismStatusCodes.INTERNAL_ERROR, e.message) to null
    }

    /**
     * Whether the phone takes part in Google's phone number verification on Constellation devices: Play services
     * 26.45 answers "API disabled" while its server flag for it is off, which it is by default.
     */
    fun isPnvrConstellationDevice(): Pair<Status, Boolean> = Status(AsterismStatusCodes.API_DISABLED) to false

    /** The consent is kept even when the token cannot be made; callers get the answer without one. */
    private suspend fun asterismToken(): IidToken? = try {
        iidTokens.token(ConstellationProjects.DEFAULT)
    } catch (e: Exception) {
        Log.w(TAG, "No Instance ID token for Asterism: ${e.javaClass.simpleName}: ${e.message}")
        null
    }

    companion object {
        fun create(context: Context) = AsterismOperations(ConstellationIidTokens.get(context), AsterismConsentStore.get(context))
    }
}

internal class AsterismServiceImpl(
    private val operations: AsterismOperations,
    private val packageName: String,
    override val lifecycle: Lifecycle,
    private val authorizeCaller: () -> Boolean = { true },
) : IAsterismApiService.Stub(), LifecycleOwner {

    private fun unauthorizedStatus() = Status(AsterismStatusCodes.CALLER_NOT_ALLOWED, "Caller $packageName is not authorized")

    override fun getAsterismConsent(callbacks: IAsterismCallbacks?, request: GetAsterismConsentRequest?, apiMetadata: ApiMetadata?) {
        Log.d(TAG, "getAsterismConsent($packageName): $request")
        if (!authorizeCaller()) {
            Log.w(TAG, "getAsterismConsent($packageName): unauthorized caller")
            runCatching { callbacks?.onConsentFetched(unauthorizedStatus(), null, ApiMetadata.DEFAULT) }
                .onFailure { Log.w(TAG, "getAsterismConsent: callback failed", it) }
            return
        }
        lifecycleScope.launch {
            val (status, response) = operations.getConsent(request, packageName)
            runCatching { callbacks?.onConsentFetched(status, response, ApiMetadata.DEFAULT) }
                .onFailure { Log.w(TAG, "getAsterismConsent: callback failed", it) }
        }
    }

    override fun setAsterismConsent(callbacks: IAsterismCallbacks?, request: SetAsterismConsentRequest?, apiMetadata: ApiMetadata?) {
        Log.d(TAG, "setAsterismConsent($packageName): $request")
        if (!authorizeCaller()) {
            Log.w(TAG, "setAsterismConsent($packageName): unauthorized caller")
            runCatching { callbacks?.onConsentRegistered(unauthorizedStatus(), null, ApiMetadata.DEFAULT) }
                .onFailure { Log.w(TAG, "setAsterismConsent: callback failed", it) }
            return
        }
        lifecycleScope.launch {
            val (status, response) = operations.setConsent(request, packageName)
            runCatching { callbacks?.onConsentRegistered(status, response, ApiMetadata.DEFAULT) }
                .onFailure { Log.w(TAG, "setAsterismConsent: callback failed", it) }
        }
    }

    override fun getIsPnvrConstellationDevice(callbacks: IAsterismCallbacks?, apiMetadata: ApiMetadata?) {
        Log.d(TAG, "getIsPnvrConstellationDevice($packageName)")
        val (status, isDevice) = operations.isPnvrConstellationDevice()
        runCatching { callbacks?.onIsPnvrConstellationDevice(status, isDevice, ApiMetadata.DEFAULT) }
            .onFailure { Log.w(TAG, "getIsPnvrConstellationDevice: callback failed", it) }
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean =
        warnOnTransactionIssues(code, reply, flags, TAG) { super.onTransact(code, data, reply, flags) }
}
