// Modified by Cyclon in 2026: Advertise sms_code_browser/sms_code_autofill features and wire GMS-parity SmsCodeBrowser/SmsCodeAutofill handlers (CYC-4427).
/*
 * SPDX-FileCopyrightText: 2023 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.auth.phone

import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.auth.api.phone.SmsCodeAutofillClient.PermissionState
import com.google.android.gms.auth.api.phone.SmsRetrieverStatusCodes
import com.google.android.gms.auth.api.phone.internal.IAutofillPermissionStateCallback
import com.google.android.gms.auth.api.phone.internal.IOngoingSmsRequestCallback
import com.google.android.gms.auth.api.phone.internal.ISmsRetrieverApiService
import com.google.android.gms.auth.api.phone.internal.ISmsRetrieverResultCallback
import com.google.android.gms.common.Feature
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.api.internal.IStatusCallback
import com.google.android.gms.common.internal.ConnectionInfo
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.internal.IGmsCallbacks
import kotlinx.coroutines.launch
import org.microg.gms.BaseService
import org.microg.gms.common.GmsService
import org.microg.gms.common.PackageUtils


private const val TAG = "SmsRetrieverService"
internal val SMS_RETRIEVER_FEATURES = arrayOf(
    Feature("sms_code_autofill", 2),
    Feature("sms_code_browser", 2),
    Feature("sms_retrieve", 1),
    Feature("user_consent", 3),
)

class SmsRetrieverService : BaseService(TAG, GmsService.SMS_RETRIEVER) {
    override fun handleServiceRequest(callback: IGmsCallbacks, request: GetServiceRequest, service: GmsService) {
        val packageName = PackageUtils.getAndCheckCallingPackage(this, request.packageName)
            ?: throw IllegalArgumentException("Missing package name")
        val smsRetriever = SmsRetrieverCore.getInstance(applicationContext)
        callback.onPostInitCompleteWithConnectionInfo(
            CommonStatusCodes.SUCCESS,
            SmsRetrieverServiceImpl(smsRetriever, packageName, lifecycle),
            ConnectionInfo().apply { features = SMS_RETRIEVER_FEATURES }
        )
    }
}


class SmsRetrieverServiceImpl(private val smsRetriever: SmsRetrieverCore, private val packageName: String, override val lifecycle: Lifecycle) :
    ISmsRetrieverApiService.Stub(), LifecycleOwner {

    override fun startSmsRetriever(callback: ISmsRetrieverResultCallback) {
        Log.d(TAG, "startSmsRetriever($packageName)")
        lifecycleScope.launch {
            val status = try {
                smsRetriever.startSmsRetriever(packageName)
                Status.SUCCESS
            } catch (e: Exception) {
                Status(CommonStatusCodes.INTERNAL_ERROR, e.message)
            }
            try {
                callback.onResult(status)
            } catch (e: Exception) {
                Log.w(TAG, "Failed delivering $status for startSmsRetriever()", e)
            }
        }
    }

    override fun startWithConsentPrompt(senderPhoneNumber: String?, callback: ISmsRetrieverResultCallback) {
        Log.d(TAG, "startWithConsentPrompt($packageName)")
        lifecycleScope.launch {
            val status = try {
                smsRetriever.startWithConsentPrompt(packageName, senderPhoneNumber)
                Status.SUCCESS
            } catch (e: Exception) {
                Status(CommonStatusCodes.INTERNAL_ERROR, e.message)
            }
            try {
                callback.onResult(status)
            } catch (e: Exception) {
                Log.w(TAG, "Failed delivering $status for startWithConsentPrompt()", e)
            }
        }
    }

    override fun startSmsCodeAutofill(callback: IStatusCallback) {
        Log.d(TAG, "startSmsCodeAutofill($packageName)")
        lifecycleScope.launch {
            val status = try {
                smsRetriever.startSmsCodeAutofill(packageName)
            } catch (e: Exception) {
                Status(CommonStatusCodes.INTERNAL_ERROR, e.message)
            }
            try {
                callback.onResult(status)
            } catch (e: Exception) {
                Log.w(TAG, "Failed delivering $status for startSmsCodeAutofill()", e)
            }
        }
    }

    override fun checkAutofillPermissionState(callback: IAutofillPermissionStateCallback) {
        Log.d(TAG, "checkAutofillPermissionState($packageName)")
        try {
            if (!smsRetriever.isAutofillPlatformSupported()) {
                callback.onCheckPermissionStateResult(Status(SmsRetrieverStatusCodes.PLATFORM_NOT_SUPPORTED), PermissionState.NONE)
            } else if (!smsRetriever.isEligibleAutofillService(packageName)) {
                callback.onCheckPermissionStateResult(Status(SmsRetrieverStatusCodes.API_NOT_AVAILABLE), PermissionState.NONE)
            } else {
                callback.onCheckPermissionStateResult(Status.SUCCESS, PermissionState.GRANTED)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed delivering result for checkAutofillPermissionState()", e)
        }
    }

    override fun checkOngoingSmsRequest(targetPackageName: String?, callback: IOngoingSmsRequestCallback) {
        Log.d(TAG, "checkOngoingSmsRequest($packageName -> $targetPackageName)")
        try {
            if (!smsRetriever.isAutofillPlatformSupported()) {
                callback.onHasOngoingSmsRequestResult(Status(SmsRetrieverStatusCodes.PLATFORM_NOT_SUPPORTED), false)
                return
            }
            if (!smsRetriever.isEligibleAutofillService(packageName)) {
                callback.onHasOngoingSmsRequestResult(Status(SmsRetrieverStatusCodes.API_NOT_AVAILABLE), false)
                return
            }
            val result = try {
                smsRetriever.hasOngoingSmsRequest(targetPackageName)
            } catch (e: Exception) {
                false
            }
            callback.onHasOngoingSmsRequestResult(Status.SUCCESS, result)
        } catch (e: Exception) {
            Log.w(TAG, "Failed delivering result for checkOngoingSmsRequest()", e)
        }
    }

    override fun startSmsCodeBrowser(callback: IStatusCallback) {
        Log.d(TAG, "startSmsCodeBrowser($packageName)")
        lifecycleScope.launch {
            val status = try {
                smsRetriever.startSmsCodeBrowser(packageName)
            } catch (e: Exception) {
                Status(CommonStatusCodes.INTERNAL_ERROR, e.message)
            }
            try {
                callback.onResult(status)
            } catch (e: Exception) {
                Log.w(TAG, "Failed delivering $status for startSmsCodeBrowser()", e)
            }
        }
    }
}
