/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.serviceentitlement

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Parcel
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.Feature
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.internal.ConnectionInfo
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.internal.IGmsCallbacks
import com.google.android.gms.serviceentitlement.AuthenticationException
import com.google.android.gms.serviceentitlement.AuthenticationRequest
import com.google.android.gms.serviceentitlement.AuthenticationResult
import com.google.android.gms.serviceentitlement.GmsTs43CarrierConfig
import com.google.android.gms.serviceentitlement.GmsTs43Operator
import com.google.android.gms.serviceentitlement.GmsTs43ServiceEntitlementRequest
import com.google.android.gms.serviceentitlement.TempTokenBundle
import com.google.android.gms.serviceentitlement.internal.IAuthenticationResult
import com.google.android.gms.serviceentitlement.internal.IServiceEntitlement
import com.google.android.gms.serviceentitlement.internal.ITempTokenResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.microg.gms.BaseService
import org.microg.gms.common.GmsService
import org.microg.gms.common.PackageUtils
import org.microg.gms.utils.ExtendedPackageInfo
import org.microg.gms.utils.warnOnTransactionIssues
import java.net.URL
import java.net.URLConnection

private const val TAG = "GmsServiceEntitlement"

/** Features Google Messages requires of service 359; `service_entitlement_1p_api` gates its temporary-token call. */
internal val SERVICE_ENTITLEMENT_FEATURES = arrayOf(
    Feature("dynamic_carrier_id", 1),
    Feature("service_entitlement", 1),
    Feature("service_entitlement_1p_api", 1),
)

/** What the dynamic carrier ID calls return; Play services returns it too while its dynamic carrier ID flag is off. */
private const val UNKNOWN_CARRIER_ID = -1

/**
 * Service Entitlement service 359 (`com.google.android.gms.serviceentitlement.service.ServiceEntitlementChimeraService.START`).
 *
 * Google Messages' RCS provisioning (PEv2 `GetTempToken`) asks it for a GSMA TS.43 temporary token on carriers whose
 * RCS provisioning uses TS.43: microG authenticates the SIM to the carrier's entitlement server with EAP-AKA,
 * acquires the temporary token and returns the server's raw response, which Messages hands to Jibe. The OIDC/EAP-AKA
 * authentication calls (1–3) and the carrier-table calls (4, 5) are Play-services-internal and answered as Play
 * services answers unlisted callers.
 *
 * EAP-AKA needs READ_PRIVILEGED_PHONE_STATE for the IMSI and `getIccAuthentication`; without it the call fails with
 * `51503` and Messages retries later.
 */
class ServiceEntitlementService : BaseService(TAG, GmsService.SERVICE_ENTITLEMENT) {
    override fun handleServiceRequest(callback: IGmsCallbacks, request: GetServiceRequest, service: GmsService) {
        val packageName = PackageUtils.getAndCheckCallingPackage(this, request.packageName)
            ?: throw IllegalArgumentException("Missing package name")
        callback.onPostInitCompleteWithConnectionInfo(
            ConnectionResult.SUCCESS,
            ServiceEntitlementServiceImpl(this, packageName, lifecycle).asBinder(),
            ConnectionInfo().apply { features = SERVICE_ENTITLEMENT_FEATURES }
        )
    }
}

private class ServiceEntitlementServiceImpl(
    private val context: Context,
    private val packageName: String,
    override val lifecycle: Lifecycle
) : IServiceEntitlement.Stub(), LifecycleOwner {

    override fun requestEapAkaAuthentication(request: AuthenticationRequest?, callback: IAuthenticationResult?) =
        rejectAuthentication("requestEapAkaAuthentication", callback)

    override fun requestOidcAuthenticationServer(request: AuthenticationRequest?, callback: IAuthenticationResult?) =
        rejectAuthentication("requestOidcAuthenticationServer", callback)

    override fun requestOidcAuthentication(request: AuthenticationRequest?, callback: IAuthenticationResult?) =
        rejectAuthentication("requestOidcAuthentication", callback)

    override fun requestTempTokenForGetPhoneNumber(allowDebugOverrides: Boolean, reserved: String?, subId: Int, callback: ITempTokenResult?) =
        rejectCarrierTableRequest("requestTempTokenForGetPhoneNumber", callback)

    override fun requestTempTokenForVerifyPhoneNumber(allowDebugOverrides: Boolean, reserved: String?, subId: Int, callback: ITempTokenResult?) =
        rejectCarrierTableRequest("requestTempTokenForVerifyPhoneNumber", callback)

    override fun requestRawResponseForGetPhoneNumber(
        subId: Int, request: GmsTs43ServiceEntitlementRequest?, operator: GmsTs43Operator?, carrierConfig: GmsTs43CarrierConfig?,
        callback: ITempTokenResult?
    ) = requestRawResponseForGetPhoneNumberWithJustification(subId, request, operator, carrierConfig, 1, callback)

    override fun requestRawResponseForGetPhoneNumberWithJustification(
        subId: Int, request: GmsTs43ServiceEntitlementRequest?, operator: GmsTs43Operator?, carrierConfig: GmsTs43CarrierConfig?,
        justification: Int, callback: ITempTokenResult?
    ) {
        Log.d(TAG, "requestRawResponseForGetPhoneNumber($packageName, subId=$subId, justification=$justification): $operator, $carrierConfig")
        // Binder.getCallingUid() is only valid on the binder thread.
        val callerAllowed = isAllowedCaller()
        lifecycleScope.launch(Dispatchers.IO) {
            val (status, bundle) = try {
                val result = acquireTemporaryToken(subId, request, operator, carrierConfig, justification, callerAllowed)
                Status.SUCCESS to TempTokenBundle(result.rawResponse, null, result.authenticationMillis, result.temporaryTokenMillis)
            } catch (e: TemporaryTokenFailure) {
                Log.w(TAG, "requestRawResponseForGetPhoneNumber($packageName) failed: ${e.statusCode} stage=${e.stage} http=${e.httpStatus}: ${e.message}")
                Status(e.statusCode, ServiceEntitlementStatusCodes.message(e.statusCode)) to TempTokenBundle("", e.toParcel(), -1, -1)
            } catch (e: Exception) {
                Log.w(TAG, "requestRawResponseForGetPhoneNumber($packageName) failed", e)
                val code = ServiceEntitlementStatusCodes.UNKNOWN
                val exception = AuthenticationException(code, -1, "", e.message.orEmpty(), "", TemporaryTokenFlow.STAGE_NONE)
                Status(code, ServiceEntitlementStatusCodes.message(code)) to TempTokenBundle("", exception, -1, -1)
            }
            runCatching { callback?.onResult(status, bundle) }
                .onFailure { Log.w(TAG, "requestRawResponseForGetPhoneNumber($packageName): callback failed", it) }
        }
    }

    private fun acquireTemporaryToken(
        subId: Int, request: GmsTs43ServiceEntitlementRequest?, operator: GmsTs43Operator?, carrierConfig: GmsTs43CarrierConfig?,
        justification: Int, callerAllowed: Boolean
    ): TemporaryTokenResult {
        val rejection = ServiceEntitlementPolicy.rejectRawResponseRequest(
            callerAllowed = callerAllowed,
            justification = justification,
            operation = operator?.operation,
            operationTargets = operator?.operationTargets,
            hasRequestAndCarrierConfig = request != null && carrierConfig != null,
            isActiveSubscription = { isActiveSubscription(subId) },
            serverUrl = carrierConfig?.serverUrl,
        )
        if (rejection != null) throw rejected(rejection, ServiceEntitlementStatusCodes.message(rejection))
        if (context.checkSelfPermission(PRIVILEGED_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            throw rejected(ServiceEntitlementStatusCodes.SERVICE_NOT_AVAILABLE, "microG lacks $PRIVILEGED_PHONE_STATE for SIM authentication")
        }
        val telephony = context.getSystemService(TelephonyManager::class.java).createForSubscriptionId(subId)
        val network = carrierConfig!!.network
        val open: (URL) -> URLConnection = if (network != null) network::openConnection else { url -> url.openConnection() }
        val client = Ts43Client(TelephonyTs43Sim(telephony), carrierConfig.toTs43Server(), UrlConnectionTransport(open), ownVersionName())
        return TemporaryTokenFlow.run(client, request!!.toTs43Parameters(), operator!!.toTs43Operation())
    }

    private fun isAllowedCaller(): Boolean {
        val caller = try {
            PackageUtils.getAndCheckCallingPackage(context, packageName)
        } catch (e: SecurityException) {
            null
        }
        val googleSigned = caller != null && ExtendedPackageInfo(context, caller).isGooglePackage
        return ServiceEntitlementPolicy.isAllowedCaller(caller, googleSigned, context.packageName)
    }

    private fun isActiveSubscription(subId: Int): Boolean = try {
        context.getSystemService(SubscriptionManager::class.java).getActiveSubscriptionInfo(subId) != null
    } catch (e: SecurityException) {
        throw rejected(ServiceEntitlementStatusCodes.SERVICE_NOT_AVAILABLE, "microG lacks READ_PHONE_STATE")
    }

    private fun ownVersionName(): String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    }.getOrNull().orEmpty()

    private fun rejectAuthentication(method: String, callback: IAuthenticationResult?) {
        Log.d(TAG, "$method($packageName): not available to this caller")
        val code = ServiceEntitlementStatusCodes.APPLICATION_NAME_MISMATCH
        val exception = AuthenticationException(code, -1, "", "Failed to verify the identity of the calling application", "", TemporaryTokenFlow.STAGE_NONE)
        runCatching { callback?.onResult(Status(code, ServiceEntitlementStatusCodes.message(code)), AuthenticationResult(null, "", exception)) }
            .onFailure { Log.w(TAG, "$method($packageName): callback failed", it) }
    }

    private fun rejectCarrierTableRequest(method: String, callback: ITempTokenResult?) {
        // Play services serves these only for carriers in its internal (Phenotype) carrier table.
        Log.d(TAG, "$method($packageName): no internal carrier configuration")
        val code = ServiceEntitlementStatusCodes.MALFORMED_REQUEST
        runCatching { callback?.onResult(Status(code, ServiceEntitlementStatusCodes.message(code)), TempTokenBundle("", null, -1, -1)) }
            .onFailure { Log.w(TAG, "$method($packageName): callback failed", it) }
    }

    override fun getDynamicSimCarrierId(subId: Int): Int {
        enforceReadPhoneState()
        return UNKNOWN_CARRIER_ID
    }

    override fun getDynamicSimCarrierIdName(subId: Int): String? {
        enforceReadPhoneState()
        return null
    }

    override fun getDynamicSimSpecificCarrierId(subId: Int): Int {
        enforceReadPhoneState()
        return UNKNOWN_CARRIER_ID
    }

    override fun getDynamicSimSpecificCarrierIdName(subId: Int): String? {
        enforceReadPhoneState()
        return null
    }

    override fun getDynamicCarrierIdFromMccMnc(subId: Int): Int {
        enforceReadPhoneState()
        return UNKNOWN_CARRIER_ID
    }

    private fun enforceReadPhoneState() =
        context.enforceCallingOrSelfPermission(Manifest.permission.READ_PHONE_STATE, "Service Entitlement dynamic carrier ID")

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean =
        warnOnTransactionIssues(code, reply, flags, TAG) { super.onTransact(code, data, reply, flags) }

    companion object {
        private const val PRIVILEGED_PHONE_STATE = "android.permission.READ_PRIVILEGED_PHONE_STATE"

        private fun rejected(code: Int, message: String) =
            TemporaryTokenFailure(code, -1, "", message, "", TemporaryTokenFlow.STAGE_NONE)
    }
}

internal fun GmsTs43ServiceEntitlementRequest.toTs43Parameters() = Ts43Parameters(
    configurationVersion = configurationVersion,
    entitlementVersion = entitlementVersion.orEmpty(),
    authenticationToken = authenticationToken.orEmpty(),
    temporaryToken = temporaryToken.orEmpty(),
    terminalId = terminalId.orEmpty(),
    terminalVendor = terminalVendor.orEmpty(),
    terminalModel = terminalModel.orEmpty(),
    terminalSoftwareVersion = terminalSoftwareVersion.orEmpty(),
    appName = appName.orEmpty(),
    appIds = listOfNotNull(appId?.takeIf { it.isNotEmpty() }),
    appVersion = appVersion.orEmpty(),
    acceptContentType = acceptContentType.orEmpty(),
    boostType = boostType.orEmpty(),
    gid1 = gid1.orEmpty(),
)

internal fun GmsTs43Operator.toTs43Operation() = Ts43Operation(
    operation = operation.orEmpty(),
    operationType = operationType,
    operationTargets = operationTargets.orEmpty(),
    companionTerminalId = companionTerminalId.orEmpty(),
    companionTerminalVendor = companionTerminalVendor.orEmpty(),
    companionTerminalModel = companionTerminalModel.orEmpty(),
    companionTerminalSoftwareVersion = companionTerminalSoftwareVersion.orEmpty(),
    companionTerminalFriendlyName = companionTerminalFriendlyName.orEmpty(),
    companionTerminalService = companionTerminalService.orEmpty(),
    companionTerminalIccid = companionTerminalIccid.orEmpty(),
    companionTerminalEid = companionTerminalEid.orEmpty(),
    terminalIccid = terminalIccid.orEmpty(),
    terminalEid = terminalEid.orEmpty(),
    targetTerminalId = targetTerminalId.orEmpty(),
    targetTerminalIds = targetTerminalIds.orEmpty(),
    targetTerminalIccid = targetTerminalIccid.orEmpty(),
    targetTerminalEid = targetTerminalEid.orEmpty(),
    targetTerminalSerialNumber = targetTerminalSerialNumber.orEmpty(),
    targetTerminalModel = targetTerminalModel.orEmpty(),
    oldTerminalId = oldTerminalId.orEmpty(),
    oldTerminalIccid = oldTerminalIccid.orEmpty(),
    messageResponse = messageResponse.orEmpty(),
    messageButton = messageButton.orEmpty(),
)

internal fun GmsTs43CarrierConfig.toTs43Server() = Ts43Server(
    url = serverUrl.orEmpty().trim(),
    clientTs43 = clientTs43.orEmpty(),
    useHttpPost = useHttpPost,
    timeoutSeconds = timeoutInSec.takeIf { it > 0 } ?: DEFAULT_TIMEOUT_SECONDS,
    eapAkaRealm = eapAkaRealm.orEmpty().ifEmpty { DEFAULT_EAP_AKA_REALM },
)

internal fun TemporaryTokenFailure.toParcel() =
    AuthenticationException(statusCode, httpStatus, retryAfter, message.orEmpty(), body, stage)
