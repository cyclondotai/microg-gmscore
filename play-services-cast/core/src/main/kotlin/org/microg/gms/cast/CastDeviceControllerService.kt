/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast

import android.os.RemoteException
import com.google.android.gms.common.Feature
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.internal.ConnectionInfo
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.internal.IGmsCallbacks
import org.microg.gms.BaseService
import org.microg.gms.cast.protocol.CastConnectionPool
import org.microg.gms.common.GmsService
import java.lang.ref.WeakReference

private const val TAG = "GmsCastDeviceControllerSvc"

private val FEATURES = arrayOf(
    Feature("cxless_client_minimal", 1),
    Feature("cxless_caf_control", 1),
    Feature("module_flag_control", 1),
    Feature("analytics_proto_enum_translation", 1),
    Feature("integer_to_integer_map", 1),
    Feature("get_cast_settings", 1),
    Feature("set_bundle_setting", 1),
    Feature("get_client_updated_info", 1),
)

class CastDeviceControllerService : BaseService(TAG, GmsService.CAST, GmsService.CAST_API) {
    private val controllers = ArrayList<WeakReference<CastDeviceControllerImpl>>()

    @Throws(RemoteException::class)
    override fun handleServiceRequest(callback: IGmsCallbacks, request: GetServiceRequest, service: GmsService) {
        val binder = when (service) {
            GmsService.CAST_API -> CastServiceImpl()
            // Whether the device can be reached is reported by the controller
            else -> CastDeviceControllerImpl(
                request.packageName.orEmpty(), request.extras, callback.asBinder(), CastConnectionPool.getInstance(this)
            ).also { track(it) }
        }
        callback.onPostInitCompleteWithConnectionInfo(CommonStatusCodes.SUCCESS, binder, ConnectionInfo().apply { features = FEATURES })
    }

    @Synchronized
    private fun track(controller: CastDeviceControllerImpl) {
        controllers.removeAll { it.get() == null }
        controllers.add(WeakReference(controller))
    }

    /** No client is bound anymore. */
    @Synchronized
    override fun onDestroy() {
        controllers.forEach { it.get()?.dispose() }
        controllers.clear()
        super.onDestroy()
    }
}
