/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.identitycredentials

import android.Manifest
import android.app.ActivityManager
import android.app.AppOpsManager
import android.app.KeyguardManager
import android.app.PendingIntent
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Bundle
import android.os.PowerManager
import android.os.Process
import android.util.Log
import java.util.concurrent.TimeUnit
import androidx.core.app.PendingIntentCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.Feature
import com.google.android.gms.common.api.ApiMetadata
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.internal.ConnectionInfo
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.internal.IGmsCallbacks
import com.google.android.gms.identitycredentials.ClearCreationOptionsRequest
import com.google.android.gms.identitycredentials.ClearCredentialStateRequest
import com.google.android.gms.identitycredentials.ClearCredentialStateResponse
import com.google.android.gms.identitycredentials.ClearExportRequest
import com.google.android.gms.identitycredentials.ClearRegistryRequest
import com.google.android.gms.identitycredentials.CreateCredentialHandle
import com.google.android.gms.identitycredentials.CreateCredentialRequest
import com.google.android.gms.identitycredentials.CredentialInformation
import com.google.android.gms.identitycredentials.CredentialInformationRequest
import com.google.android.gms.identitycredentials.CredentialInformationResponse
import com.google.android.gms.identitycredentials.ExportCredentialsToDeviceSetupRequest
import com.google.android.gms.identitycredentials.GetCredentialRequest
import com.google.android.gms.identitycredentials.GetCredentialTransferCapabilitiesRequest
import com.google.android.gms.identitycredentials.ImportCredentialsForDeviceSetupRequest
import com.google.android.gms.identitycredentials.ImportCredentialsRequest
import com.google.android.gms.identitycredentials.PendingGetCredentialHandle
import com.google.android.gms.identitycredentials.RegisterCreationOptionsRequest
import com.google.android.gms.identitycredentials.RegisterExportRequest
import com.google.android.gms.identitycredentials.RegistrationRequest
import com.google.android.gms.identitycredentials.SignalCredentialStateRequest
import com.google.android.gms.identitycredentials.internal.IIdentityCredentialCallbacks
import com.google.android.gms.identitycredentials.internal.IIdentityCredentialService
import kotlinx.coroutines.launch
import org.microg.gms.BaseService
import org.microg.gms.common.AccountUtils
import org.microg.gms.common.GmsService
import org.microg.gms.common.PackageUtils
import org.microg.gms.fido.core.Database
import org.microg.gms.profile.Build
import org.microg.gms.profile.ProfileManager

private const val TAG = "IdentityCredentialApi"

private const val CHOOSER_ACTIVITY_CLASS = "org.microg.gms.auth.credentials.identity.IdentityCredentialChooserActivity"

const val EXTRA_GET_REQUEST = "org.microg.gms.identitycredentials.EXTRA_GET_REQUEST"
const val EXTRA_CREATE_REQUEST = "org.microg.gms.identitycredentials.EXTRA_CREATE_REQUEST"
const val EXTRA_CALLING_PACKAGE = "org.microg.gms.identitycredentials.EXTRA_CALLING_PACKAGE"

private val FEATURES = arrayOf(
    Feature("GET_CREDENTIAL", 1),
    Feature("CREDENTIAL_REGISTRY", 1),
    Feature("CLEAR_REGISTRY", 2),
    Feature("CLEAR_CREATION_OPTIONS", 1),
    Feature("GET_CREDENTIAL_INFORMATION", 1),
    Feature("CLEAR_CREDENTIAL_STATE", 1),
    Feature("CREATE_CREDENTIAL", 3),
    Feature("REGISTER_CREATION_OPTIONS", 1),
    Feature("REGISTER_EXPORT", 1),
    Feature("IMPORT_CREDENTIALS", 1),
    Feature("SIGNAL_CREDENTIAL_STATE", 1),
    Feature("CLEAR_EXPORT", 1),
    // Switch auto-resolves missing versions with update UI and a two-minute wait.
    // Keep these wire contracts reachable; unsupported operations fail in their callbacks.
    Feature("IMPORT_CREDENTIALS_FOR_DEVICE_SETUP", 3),
    Feature("EXPORT_CREDENTIALS_TO_DEVICE_SETUP", 3),
    Feature("GET_CREDENTIAL_TRANSFER_CAPABILITIES", 3),
)

class IdentityCredentialApiService : BaseService(TAG, GmsService.IDENTITY_CREDENTIALS) {

    override fun handleServiceRequest(callback: IGmsCallbacks, request: GetServiceRequest, service: GmsService) {
        val callingPackage = if (Binder.getCallingUid() == Process.myUid()) {
            request.packageName?.takeIf { it.isNotBlank() } ?: packageName
        } else {
            try {
                PackageUtils.getAndCheckCallingPackage(this, request.packageName)
            } catch (e: SecurityException) {
                Log.w(TAG, "Rejecting spoofed calling package ${request.packageName} from uid=${Binder.getCallingUid()}", e)
                callback.onPostInitComplete(ConnectionResult.DEVELOPER_ERROR, null, null)
                return
            }
        }
        if (callingPackage.isNullOrBlank()) {
            Log.w(TAG, "Rejecting unknown calling package for uid=${Binder.getCallingUid()}")
            callback.onPostInitComplete(ConnectionResult.DEVELOPER_ERROR, null, null)
            return
        }
        Log.d(TAG, "handleServiceRequest pkg=$callingPackage")
        val connectionInfo = ConnectionInfo()
        connectionInfo.features = FEATURES
        ProfileManager.ensureInitialized(this)
        callback.onPostInitCompleteWithConnectionInfo(
            ConnectionResult.SUCCESS,
            IdentityCredentialApiServiceImpl(this, callingPackage, lifecycle).asBinder(),
            connectionInfo
        )
    }
}

class IdentityCredentialApiServiceImpl(
    private val context: Context,
    private val clientPackageName: String,
    override val lifecycle: Lifecycle,
    private val conditionalCreateClient: ConditionalCreateClient = ConditionalCreateClient(context),
    private val foregroundChecker: (Context, String) -> Boolean = ::isCallingAppInForeground,
) : IIdentityCredentialService.Stub(), LifecycleOwner {

    override fun getCredential(callback: IIdentityCredentialCallbacks, request: GetCredentialRequest, apiMetadata: ApiMetadata) {
        Log.d(TAG, "getCredential pkg=$clientPackageName options=${request.credentialOptions.size} origin=${request.origin}")
        callback.onGetCredential(Status.SUCCESS, PendingGetCredentialHandle(buildChooserPendingIntent(request)), ApiMetadata.SKIP)
    }

    override fun createCredential(callback: IIdentityCredentialCallbacks, request: CreateCredentialRequest, apiMetadata: ApiMetadata) {
        Log.d(TAG, "createCredential pkg=$clientPackageName type=${request.type} origin=${request.origin}")
        if (request.type == CredentialProviderDiscovery.TYPE_DIGITAL_CREDENTIAL) {
            callback.onCreateCredential(Status.SUCCESS, CreateCredentialHandle(buildCreateChooserPendingIntent(request), null), ApiMetadata.SKIP)
            return
        }
        if (!isConditionalCreateRequest(request)) {
            if (!CredentialProviderDiscovery.isSupportedNonConditionalCreateType(request.type)) {
                callback.onCreateCredential(Status(CommonStatusCodes.API_NOT_CONNECTED), null, ApiMetadata.SKIP)
                return
            }
            if (android.os.Build.VERSION.SDK_INT < 34) {
                callback.onCreateCredential(Status.SUCCESS, CreateCredentialHandle(buildCreateChooserPendingIntent(request), null), ApiMetadata.SKIP)
                return
            }
            callback.onCreateCredential(Status(CommonStatusCodes.API_NOT_CONNECTED), null, ApiMetadata.SKIP)
            return
        }
        if (!foregroundChecker(context, clientPackageName)) {
            Log.d(TAG, "createCredential conditional request blocked: caller $clientPackageName not in foreground")
            callback.onCreateCredential(Status(CommonStatusCodes.API_NOT_CONNECTED), null, ApiMetadata.SKIP)
            return
        }
        conditionalCreateClient.execute(
            clientPackageName = clientPackageName,
            request = request,
            callback = callback,
            coroutineScope = lifecycleScope,
        )
    }

    override fun clearCredentialState(callback: IIdentityCredentialCallbacks, request: ClearCredentialStateRequest, apiMetadata: ApiMetadata) {
        Log.d(TAG, "clearCredentialState pkg=$clientPackageName")
        callback.onClearCredentialState(Status.SUCCESS, ClearCredentialStateResponse(), ApiMetadata.SKIP)
    }

    override fun getCredentialInformation(callback: IIdentityCredentialCallbacks, request: CredentialInformationRequest, apiMetadata: ApiMetadata) {
        val packageNames = request.packageNames.orEmpty()
        Log.d(TAG, "getCredentialInformation pkg=$clientPackageName count=${packageNames.size}")
        if (Build.VERSION.SDK_INT < 34) {
            callback.onGetCredentialInformation(Status.SUCCESS, CredentialInformationResponse(emptyList()))
            return
        }
        lifecycleScope.launch {
            fun resolveCredentialInformation(packageName: String): CredentialInformation {
                val installed = runCatching { context.packageManager.getPackageInfo(packageName, 0) }.isSuccess
                if (!installed) return CredentialInformation(packageName, 0, 0, 0, 0)
                val hasPasskey = runCatching { Database(context).getKnownRegistrationInfo(packageName).isNotEmpty() }.getOrDefault(false)
                val hasGoogleAccount = AccountUtils.get(context).getSelectedAccount(packageName) != null
                return CredentialInformation(packageName, 0, if (hasPasskey) 1 else 0, if (hasGoogleAccount) 1 else 0, 0)
            }
            val infos = packageNames.filterNotNull().map { resolveCredentialInformation(it) }
            runCatching { callback.onGetCredentialInformation(Status.SUCCESS, CredentialInformationResponse(infos)) }
                .onFailure { Log.w(TAG, "getCredentialInformation callback failed", it) }
        }
    }

    override fun register(callback: IIdentityCredentialCallbacks, request: RegistrationRequest, apiMetadata: ApiMetadata) {
        Log.d(TAG, "register: not implemented")
        callback.onRegister(Status(CommonStatusCodes.API_NOT_CONNECTED), null, ApiMetadata.SKIP)
    }

    override fun clearRegistry(callback: IIdentityCredentialCallbacks, request: ClearRegistryRequest, apiMetadata: ApiMetadata) {
        Log.d(TAG, "clearRegistry: not implemented")
        callback.onClearRegistry(Status(CommonStatusCodes.API_NOT_CONNECTED), null, ApiMetadata.SKIP)
    }

    override fun importCredentials(callback: IIdentityCredentialCallbacks, request: ImportCredentialsRequest, apiMetadata: ApiMetadata) {
        Log.d(TAG, "importCredentials: not implemented")
        callback.onImportCredentials(Status(CommonStatusCodes.API_NOT_CONNECTED), null, ApiMetadata.SKIP)
    }

    override fun registerExport(callback: IIdentityCredentialCallbacks, request: RegisterExportRequest, apiMetadata: ApiMetadata) {
        Log.d(TAG, "registerExport: not implemented")
        callback.onRegisterExport(Status(CommonStatusCodes.API_NOT_CONNECTED), null, ApiMetadata.SKIP)
    }

    override fun registerCreationOptions(callback: IIdentityCredentialCallbacks, request: RegisterCreationOptionsRequest, apiMetadata: ApiMetadata) {
        Log.d(TAG, "registerCreationOptions: not implemented")
        callback.onRegisterCreationOptions(Status(CommonStatusCodes.API_NOT_CONNECTED), null, ApiMetadata.SKIP)
    }

    override fun signalCredentialState(callback: IIdentityCredentialCallbacks, request: SignalCredentialStateRequest, apiMetadata: ApiMetadata) {
        Log.d(TAG, "signalCredentialState: not implemented")
        callback.onSignalCredentialState(Status(CommonStatusCodes.API_NOT_CONNECTED), null, ApiMetadata.SKIP)
    }

    override fun clearExport(callback: IIdentityCredentialCallbacks, request: ClearExportRequest, apiMetadata: ApiMetadata) {
        Log.d(TAG, "clearExport: not implemented")
        callback.onClearExport(Status(CommonStatusCodes.API_NOT_CONNECTED), null, ApiMetadata.SKIP)
    }

    override fun importCredentialsForDeviceSetup(callback: IIdentityCredentialCallbacks, request: ImportCredentialsForDeviceSetupRequest, apiMetadata: ApiMetadata) {
        Log.d(TAG, "importCredentialsForDeviceSetup: not implemented")
        callback.onImportCredentialsForDeviceSetup(Status(CommonStatusCodes.API_NOT_CONNECTED), null, ApiMetadata.SKIP)
    }

    override fun exportCredentialsToDeviceSetup(callback: IIdentityCredentialCallbacks, request: ExportCredentialsToDeviceSetupRequest, apiMetadata: ApiMetadata) {
        Log.d(TAG, "exportCredentialsToDeviceSetup: not implemented")
        callback.onExportCredentialsToDeviceSetup(Status(CommonStatusCodes.API_NOT_CONNECTED), null, ApiMetadata.SKIP)
    }

    override fun getCredentialTransferCapabilities(callback: IIdentityCredentialCallbacks, request: GetCredentialTransferCapabilitiesRequest, apiMetadata: ApiMetadata) {
        Log.d(TAG, "getCredentialTransferCapabilities: not implemented")
        callback.onGetCredentialTransferCapabilities(Status(CommonStatusCodes.API_NOT_CONNECTED), null, ApiMetadata.SKIP)
    }

    override fun clearCreationOptions(callback: IIdentityCredentialCallbacks, request: ClearCreationOptionsRequest, apiMetadata: ApiMetadata) {
        Log.d(TAG, "clearCreationOptions: not implemented")
        callback.onClearCreationOptions(Status(CommonStatusCodes.API_NOT_CONNECTED), null, ApiMetadata.SKIP)
    }

    private fun buildChooserPendingIntent(request: GetCredentialRequest): PendingIntent =
        buildChooserPendingIntent(request.hashCode()) {
            putExtra(EXTRA_GET_REQUEST, Bundle().apply { putParcelable(EXTRA_GET_REQUEST, request) })
        }

    private fun buildCreateChooserPendingIntent(request: CreateCredentialRequest): PendingIntent =
        buildChooserPendingIntent(request.hashCode()) {
            putExtra(EXTRA_CREATE_REQUEST, Bundle().apply { putParcelable(EXTRA_CREATE_REQUEST, request) })
        }

    private inline fun buildChooserPendingIntent(requestCode: Int, configure: Intent.() -> Unit): PendingIntent {
        val intent = Intent().apply {
            component = ComponentName(context.packageName, CHOOSER_ACTIVITY_CLASS)
            putExtra(EXTRA_CALLING_PACKAGE, clientPackageName)
            configure()
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_ONE_SHOT
        return PendingIntentCompat.getActivity(context, requestCode, intent, flags, true)!!
    }

}

fun isConditionalCreateRequest(request: CreateCredentialRequest): Boolean {
    val candidateQueryData = request.candidateQueryData ?: return false
    return candidateQueryData.containsKey(CredentialProviderDiscovery.KEY_IS_CONDITIONAL_REQUEST_SHORT) ||
        candidateQueryData.containsKey(CredentialProviderDiscovery.KEY_IS_CONDITIONAL_REQUEST)
}

fun isCallingAppInForeground(context: Context, callingPackage: String): Boolean {
    val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    if (powerManager != null && !powerManager.isInteractive) {
        return false
    }
    val keyguardManager = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
    if (keyguardManager != null && keyguardManager.isKeyguardLocked) {
        return false
    }

    if (context.checkSelfPermission("android.permission.REAL_GET_TASKS") == PackageManager.PERMISSION_GRANTED) {
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        val identity = Binder.clearCallingIdentity()
        val runningTasks = try {
            @Suppress("DEPRECATION")
            runCatching { activityManager.getRunningTasks(1) }.getOrNull().orEmpty()
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
        val topBasePackage = runningTasks.firstOrNull()?.baseActivity?.packageName
        return topBasePackage == callingPackage
    }

    isForegroundViaUsageStats(context, callingPackage)?.let { return it }

    val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
    if (activityManager != null) {
        val identity = Binder.clearCallingIdentity()
        val processes = try {
            runCatching { activityManager.runningAppProcesses }.getOrNull().orEmpty()
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
        val matching = processes.filter { info ->
            info.processName == callingPackage || info.pkgList?.contains(callingPackage) == true
        }
        if (matching.isNotEmpty()) {
            return matching.any { it.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND }
        }
    }

    // Intentional divergence from GMS czzw.x: shipping microG privapp-permissions-cyclon-gmscore.xml does not
    // allowlist REAL_GET_TASKS or PACKAGE_USAGE_STATS (declaring privileged permissions without an OS allowlist
    // update fails boot under enforced privapp permissions), so Android hides other UIDs' tasks/processes.
    // After enforcing screen interactivity, unlocked keyguard, and any visible task/usage/process state,
    // fail open so Chrome conditional passkey creation remains functional on shipping builds.
    return true
}

private fun isForegroundViaUsageStats(context: Context, callingPackage: String): Boolean? {
    val identity = Binder.clearCallingIdentity()
    return try {
        val ops = context.getSystemService(AppOpsManager::class.java)
        val mode = ops?.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        val usageAllowed = mode == AppOpsManager.MODE_ALLOWED ||
            ((mode == null || mode == AppOpsManager.MODE_DEFAULT) &&
                context.checkSelfPermission(Manifest.permission.PACKAGE_USAGE_STATS) == PackageManager.PERMISSION_GRANTED)
        if (!usageAllowed) return null

        val usage = context.getSystemService(UsageStatsManager::class.java) ?: return null
        val now = System.currentTimeMillis()
        val start = now - TimeUnit.MINUTES.toMillis(30)
        val events = usage.queryEvents(start, now) ?: return null
        val event = UsageEvents.Event()
        var lastResumedPkg: String? = null
        var lastResumedTs = -1L
        var callerResumedTs = -1L
        var callerStoppedTs = -1L
        while (events.getNextEvent(event)) {
            when (event.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED -> {
                    if (event.timeStamp >= lastResumedTs) {
                        lastResumedTs = event.timeStamp
                        lastResumedPkg = event.packageName
                    }
                    if (event.packageName == callingPackage) {
                        callerResumedTs = maxOf(callerResumedTs, event.timeStamp)
                    }
                }
                UsageEvents.Event.ACTIVITY_STOPPED -> {
                    if (event.packageName == callingPackage) {
                        callerStoppedTs = maxOf(callerStoppedTs, event.timeStamp)
                    }
                }
            }
        }
        when {
            lastResumedPkg == null -> null
            lastResumedPkg != callingPackage -> false
            callerStoppedTs > callerResumedTs -> false
            else -> true
        }
    } catch (_: SecurityException) {
        null
    } finally {
        Binder.restoreCallingIdentity(identity)
    }
}
