/*
 * SPDX-FileCopyrightText: 2023 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.moduleinstall

import android.os.Binder
import android.os.Bundle
import android.util.Log
import com.google.android.gms.common.Feature
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.api.internal.IStatusCallback
import com.google.android.gms.common.internal.ConnectionInfo
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.internal.IGmsCallbacks
import com.google.android.gms.common.moduleinstall.ModuleAvailabilityResponse
import com.google.android.gms.common.moduleinstall.ModuleAvailabilityResponse.AvailabilityStatus.STATUS_ALREADY_AVAILABLE
import com.google.android.gms.common.moduleinstall.ModuleAvailabilityResponse.AvailabilityStatus.STATUS_UNKNOWN_MODULE
import com.google.android.gms.common.moduleinstall.ModuleInstallIntentResponse
import com.google.android.gms.common.moduleinstall.ModuleInstallResponse
import com.google.android.gms.common.moduleinstall.ModuleInstallStatusCodes
import com.google.android.gms.common.moduleinstall.internal.ApiFeatureRequest
import com.google.android.gms.common.moduleinstall.internal.IModuleInstallCallbacks
import com.google.android.gms.common.moduleinstall.internal.IModuleInstallService
import com.google.android.gms.common.moduleinstall.internal.IModuleInstallStatusListener
import org.microg.gms.BaseService
import org.microg.gms.common.GmsService
import org.microg.gms.cyclon.UnsupportedApiRecorder

private const val TAG = "ModuleInstall"

/**
 * Modules that do not pass as installed, unlike every other one: microG has nothing behind them, and their clients ask
 * first because they can work without them.
 *
 * - `home`: local smart home data for the Google Home APIs. HomeInteractionService never answers reads or subscriptions,
 *   so a "yes" makes Google Home wait for data that never comes. On a "no" it uses its cloud data at once (CYC-6301).
 *   Matter commissioning clients ask for it too; microG has no commissioning service either.
 */
private val MISSING_MODULES = setOf("home")

private val ApiFeatureRequest?.wantsMissingModule: Boolean
    get() = this?.features.orEmpty().any { it.name in MISSING_MODULES }

class ModuleInstallService : BaseService(TAG, GmsService.MODULE_INSTALL) {
    override fun handleServiceRequest(callback: IGmsCallbacks, request: GetServiceRequest, service: GmsService) {
        val binder = ModuleInstallServiceImpl().asBinder()
        callback.onPostInitCompleteWithConnectionInfo(CommonStatusCodes.SUCCESS, binder, ConnectionInfo().apply {
            features = arrayOf(Feature("moduleinstall", 7))
        })
    }
}

class ModuleInstallServiceImpl : IModuleInstallService.Stub() {
    override fun areModulesAvailable(callbacks: IModuleInstallCallbacks?, request: ApiFeatureRequest?) {
        Log.d(TAG, "Not yet implemented: areModulesAvailable $request")
        UnsupportedApiRecorder.recordModuleInstallProbe(request?.callingPackage, request?.features, Binder.getCallingUid())
        val response = if (request.wantsMissingModule) {
            ModuleAvailabilityResponse(false, STATUS_UNKNOWN_MODULE)
        } else {
            ModuleAvailabilityResponse(true, STATUS_ALREADY_AVAILABLE)
        }
        runCatching { callbacks?.onModuleAvailabilityResponse(Status.SUCCESS, response) }
    }

    override fun installModules(callbacks: IModuleInstallCallbacks?, request: ApiFeatureRequest?, listener: IModuleInstallStatusListener?) {
        Log.d(TAG, "Not yet implemented: installModules $request")
        UnsupportedApiRecorder.recordModuleInstallProbe(request?.callingPackage, request?.features, Binder.getCallingUid())
        val status = if (request.wantsMissingModule) Status(ModuleInstallStatusCodes.UNKNOWN_MODULE) else Status.SUCCESS
        runCatching {
            // ModuleInstallClient.deferredInstall is the request that is not urgent. Its callback implements only onStatus and
            // throws on the others; installModules, the urgent one, waits for onModuleInstallResponse.
            if (request?.urgent == false) callbacks?.onStatus(status)
            else callbacks?.onModuleInstallResponse(status, ModuleInstallResponse(0, true))
        }
    }

    override fun getInstallModulesIntent(callbacks: IModuleInstallCallbacks?, request: ApiFeatureRequest?) {
        Log.d(TAG, "Not yet implemented: getInstallModulesIntent $request")
        UnsupportedApiRecorder.recordModuleInstallProbe(request?.callingPackage, request?.features, Binder.getCallingUid())
        runCatching { callbacks?.onModuleInstallIntentResponse(Status.CANCELED, ModuleInstallIntentResponse(null)) }
    }

    override fun releaseModules(callback: IStatusCallback?, request: ApiFeatureRequest?) {
        Log.d(TAG, "Not yet implemented: releaseModules $request")
        runCatching { callback?.onResult(Status.SUCCESS) }
    }

    override fun unregisterListener(callback: IStatusCallback?, listener: IModuleInstallStatusListener?) {
        Log.d(TAG, "Not yet implemented: unregisterListener")
        runCatching { callback?.onResult(Status.SUCCESS) }
    }

}