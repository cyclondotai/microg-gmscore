/*
 * SPDX-FileCopyrightText: 2023 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.credential

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.Parcel
import android.util.Base64
import android.util.Log
import androidx.core.app.PendingIntentCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.Feature
import com.google.android.gms.common.api.ApiMetadata
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.api.internal.IStatusCallback
import com.google.android.gms.common.internal.ConnectionInfo
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.internal.IGmsCallbacks
import com.google.android.gms.credential.manager.EXTRA_KEY_ACCOUNT_NAME
import com.google.android.gms.credential.manager.PASSWORD_MANAGER_CLASS_NAME
import com.google.android.gms.credential.manager.common.IBooleanCallback
import com.google.android.gms.credential.manager.common.IPendingIntentCallback
import com.google.android.gms.credential.manager.common.ISettingsCallback
import com.google.android.gms.credential.manager.common.IStringCallback
import com.google.android.gms.credential.manager.firstparty.internal.ICredentialManagerService
import com.google.android.gms.credential.manager.invocationparams.CredentialManagerInvocationParams
import org.microg.gms.BaseService
import org.microg.gms.common.Constants
import org.microg.gms.common.GmsService
import org.microg.gms.common.GooglePackagePermission
import org.microg.gms.common.PackageUtils
import org.microg.gms.common.negotiatedFeatures
import org.microg.gms.utils.warnOnTransactionIssues

private const val TAG = "CredentialManager"

class CredentialManagerService : BaseService(TAG, GmsService.CREDENTIAL_MANAGER) {
    override fun handleServiceRequest(callback: IGmsCallbacks, request: GetServiceRequest, service: GmsService) {
        if (!PackageUtils.callerHasGooglePackagePermission(this, GooglePackagePermission.CREDENTIALS)) {
            Log.d(TAG, "No access to ${request.packageName}, lacks permission.")
            callback.onPostInitComplete(ConnectionResult.API_DISABLED_FOR_CONNECTION, null, null)
            return
        }
        callback.onPostInitCompleteWithConnectionInfo(ConnectionResult.SUCCESS, CredentialManagerServiceImpl(this, lifecycle), ConnectionInfo().apply {
            features = request.negotiatedFeatures(FEATURES)
        })
    }

    companion object {
        /** The credential manager module's features (GMS 26.45.31 ChimeraManifest). */
        val FEATURES = arrayOf(
            Feature("credential_manager_first_party_api", 1),
            Feature("password_checkup_first_party_api", 1),
            Feature("user_service_security", 1),
            // Chrome on Play services 26.19.30+ reads and writes "use screen lock before filling passwords" here.
            Feature("credential_manager_first_party_get_biometric_reauth", 1),
            Feature("credential_manager_first_party_set_biometric_reauth", 1),
            Feature("credential_manager_retrieve_sms_otp", 1),
        )
    }
}

internal class CredentialManagerServiceImpl(private val context: Context, override val lifecycle: Lifecycle) : ICredentialManagerService.Stub(), LifecycleOwner {

    override fun getCredentialManagerIntent(callback: IPendingIntentCallback?, params: CredentialManagerInvocationParams?, apiMetadata: ApiMetadata?) {
        lifecycleScope.launchWhenStarted {
            runCatching {
                val intent = Intent().apply {
                    setClassName(Constants.GMS_PACKAGE_NAME, PASSWORD_MANAGER_CLASS_NAME)
                    params?.account?.name?.let { putExtra(EXTRA_KEY_ACCOUNT_NAME, it) }
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val pendingIntent = PendingIntentCompat.getActivity(context, 0, intent, 0, false)
                callback?.onPendingIntent(Status.SUCCESS, pendingIntent, ApiMetadata.DEFAULT)
            }.onFailure {
                Log.d(TAG, "getCredentialManagerIntent error", it)
                runCatching { callback?.onPendingIntent(Status.INTERNAL_ERROR, null, ApiMetadata.SKIP) }
            }
        }
    }

    override fun getSetting(callback: ISettingsCallback?, key: String?, apiMetadata: ApiMetadata?) {
        lifecycleScope.launchWhenStarted {
            try {
                val value = CredentialManagerSettings.get(context, key ?: throw IllegalArgumentException("Missing setting key"))
                runCatching { callback?.onSetting(Status.SUCCESS, value, ApiMetadata.DEFAULT) }.onFailure { Log.w(TAG, it) }
            } catch (e: Exception) {
                Log.w(TAG, "getSetting failed: ${e::class.simpleName}")
                runCatching { callback?.onSetting(Status(STATUS_STORAGE_ERROR, "Error while getting settings value from storage"), null, ApiMetadata.SKIP) }
            }
        }
    }

    override fun setSetting(callback: IStatusCallback?, key: String?, value: ByteArray?, apiMetadata: ApiMetadata?) {
        lifecycleScope.launchWhenStarted {
            val status = try {
                CredentialManagerSettings.set(context, key ?: throw IllegalArgumentException("Missing setting key"),
                    value ?: throw IllegalArgumentException("Missing setting value"))
                Status.SUCCESS
            } catch (e: Exception) {
                Log.w(TAG, "setSetting failed: ${e::class.simpleName}")
                Status(STATUS_STORAGE_ERROR, "Error while saving settings value in storage")
            }
            runCatching { callback?.onResultOneWay(status) }.onFailure { Log.w(TAG, it) }
        }
    }

    override fun isBiometricReauthBeforeAutofillingRequired(callback: IBooleanCallback?, apiMetadata: ApiMetadata?) {
        lifecycleScope.launchWhenStarted {
            val required = ReauthBeforeAutofilling.isRequired(context)
            Log.d(TAG, "isBiometricReauthBeforeAutofillingRequired: $required")
            runCatching { callback?.onBoolean(Status.SUCCESS, required, ApiMetadata.DEFAULT) }.onFailure { Log.w(TAG, it) }
        }
    }

    override fun setIsReauthBeforeAutofillingRequired(callback: IStatusCallback?, required: Boolean, apiMetadata: ApiMetadata?) {
        lifecycleScope.launchWhenStarted {
            val status = if (ReauthBeforeAutofilling.setRequired(context, required)) Status.SUCCESS
            else Status(8, "Failed to save 'reauth before autofilling' in storage.")
            Log.d(TAG, "setIsReauthBeforeAutofillingRequired($required): ${status.statusCode}")
            runCatching { callback?.onResultOneWay(status) }.onFailure { Log.w(TAG, it) }
        }
    }

    /** Play services 26.45.31 ships SMS one-time-code retrieval switched off and answers exactly this. */
    override fun retrieveSmsOtp(callback: IStringCallback?, apiMetadata: ApiMetadata?) {
        if (callback == null) throw NullPointerException("Missing callback")
        lifecycleScope.launchWhenStarted {
            runCatching { callback.onString(Status(CommonStatusCodes.SUCCESS, SMS_OTP_DISABLED), "", ApiMetadata.DEFAULT) }
                .onFailure { Log.w(TAG, it) }
        }
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean = warnOnTransactionIssues(code, reply, flags, TAG) { super.onTransact(code, data, reply, flags) }

    companion object {
        /** Settings storage failures (GMS GetSettingOperation / SetSettingOperation). */
        const val STATUS_STORAGE_ERROR = 43510
        const val SMS_OTP_DISABLED = "SMS OTP retrieval disabled by feature flag."
    }
}

/**
 * Answers [IStatusCallback] as Play services 26.45.31 does (its only proxy for the interface): one-way transaction 1
 * carrying just the Status, so a slow caller cannot hold this service's main thread waiting for a reply. microG's
 * shared IStatusCallback AIDL stays two-way for its other services. A callback in this process is called directly:
 * its two-way stub would write a reply that a one-way transaction does not have.
 */
internal fun IStatusCallback.onResultOneWay(status: Status) {
    if (this is IStatusCallback.Stub) return onResult(status)
    val data = Parcel.obtain()
    try {
        data.writeInterfaceToken(IStatusCallback.DESCRIPTOR)
        data.writeInt(1)
        status.writeToParcel(data, 0)
        asBinder().transact(IBinder.FIRST_CALL_TRANSACTION, data, null, IBinder.FLAG_ONEWAY)
    } finally {
        data.recycle()
    }
}

/** First-party credential manager settings, one opaque value per key, kept across restarts. */
internal object CredentialManagerSettings {
    private const val PREFERENCES = "credential_manager_settings"

    fun get(context: Context, key: String): ByteArray? =
        prefs(context).getString(key, null)?.let { Base64.decode(it, Base64.NO_WRAP) }

    fun set(context: Context, key: String, value: ByteArray) {
        if (!prefs(context).edit().putString(key, Base64.encodeToString(value, Base64.NO_WRAP)).commit())
            throw IllegalStateException("Settings not saved")
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
}

/**
 * The device-wide "use screen lock before filling passwords" choice Chrome shows in its password settings. As in
 * Play services, it is off until the owner turns it on, and it only applies while the phone has a screen lock.
 */
internal object ReauthBeforeAutofilling {
    private const val PREFERENCES = "credential_manager"
    private const val KEY_REQUIRED = "reauth_before_autofilling"

    fun isRequired(context: Context): Boolean =
        isRequired(context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true, stored(context))

    fun isRequired(deviceSecure: Boolean, stored: Boolean): Boolean = deviceSecure && stored

    fun setRequired(context: Context, required: Boolean): Boolean =
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit().putBoolean(KEY_REQUIRED, required).commit()

    private fun stored(context: Context): Boolean =
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getBoolean(KEY_REQUIRED, false)
}
