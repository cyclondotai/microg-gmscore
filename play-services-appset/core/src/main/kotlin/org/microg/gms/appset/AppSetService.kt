/*
 * SPDX-FileCopyrightText: 2024 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.appset

import android.content.Context
import android.content.pm.PackageManager
import android.os.Binder
import com.google.android.gms.appset.AppSetIdInfo
import com.google.android.gms.appset.AppSetIdRequestParams
import com.google.android.gms.appset.AppSetInfoParcel
import com.google.android.gms.appset.internal.IAppSetIdCallback
import com.google.android.gms.appset.internal.IAppSetService
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.Feature
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.internal.ConnectionInfo
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.internal.IGmsCallbacks
import org.microg.gms.BaseService
import org.microg.gms.common.GmsService
import java.io.IOException

private const val TAG = "AppSetService"
private val FEATURES = arrayOf(Feature("app_set_id", 1L))

class AppSetService : BaseService(TAG, GmsService.APP_SET_ID) {

    override fun handleServiceRequest(callback: IGmsCallbacks?, request: GetServiceRequest?, service: GmsService?) {
        callback?.onPostInitCompleteWithConnectionInfo(
            ConnectionResult.SUCCESS,
            AppSetServiceImpl(applicationContext, request?.packageName).asBinder(),
            ConnectionInfo().apply { features = FEATURES }
        )
    }
}

internal class AppSetServiceImpl(
    private val context: Context,
    private val brokerPackage: String?,
    private val boundUid: Int = Binder.getCallingUid()
) : IAppSetService.Stub() {
    override fun getAppSetIdInfo(params: AppSetIdRequestParams?, callback: IAppSetIdCallback?) {
        if (callback == null) return
        val info = try {
            lookup()
        } catch (_: PackageManager.NameNotFoundException) {
            null
        } catch (_: IOException) {
            null
        }
        callback.onAppSetInfo(if (info == null) Status(43000) else Status.SUCCESS, info)
    }

    private fun lookup(): AppSetInfoParcel? {
        // An ordinary publisher cannot nominate another package in its request.
        val uid = Binder.getCallingUid()
        if (uid != boundUid) return null
        val pm = context.packageManager
        val pkg = brokerPackage?.takeIf { it.isNotEmpty() } ?: pm.getPackagesForUid(uid)?.singleOrNull() ?: return null
        val installed = pm.getPackageInfo(pkg, 0)
        if (installed.applicationInfo?.uid != uid) return null
        val id = AppSetStore.get(context, installed.packageName, installed.firstInstallTime, uid)
        return AppSetInfoParcel(id, AppSetIdInfo.SCOPE_APP)
    }
}
