/*
 * SPDX-FileCopyrightText: 2023 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.vending.licensing

import android.accounts.AccountManager
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.RemoteException
import android.util.Log
import com.android.vending.VendingPreferences.isLicensingEnabled
import com.android.vending.VendingPreferences.isLicensingPurchaseFreeAppsEnabled
import com.google.android.finsky.DefaultAuroraAnonymousAuth
import com.google.android.finsky.orderPlayIntegrityAccountNames
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.microg.gms.auth.AuthConstants
import org.microg.gms.profile.ProfileManager.ensureInitialized
import org.microg.vending.billing.acquireFreeAppLicense
import org.microg.vending.billing.acquireFreeAppLicenseWithAuthData
import org.microg.vending.billing.core.HttpClient

class LicensingService : Service() {
    private lateinit var accountManager: AccountManager
    private var androidId: String? = null
    private lateinit var httpClient: HttpClient
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val backgroundLicenseService: IBinder = object : Binder() {
        init {
            attachInterface(null, ACTION_BACKGROUND_LICENSING_SERVICE)
        }

        override fun getInterfaceDescriptor(): String = ACTION_BACKGROUND_LICENSING_SERVICE

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == TRANSACTION_REPORT_SUCCESSFUL_LICENSE_CHECK) {
                data.enforceInterface(ACTION_BACKGROUND_LICENSING_SERVICE)
                val packageName = data.readString()
                if (data.readInt() != 0) {
                    Bundle.CREATOR.createFromParcel(data)
                }
                Log.d(TAG, "reportSuccessfulLicenseCheck (background) for $packageName")
                return true
            }
            return super.onTransact(code, data, reply, flags)
        }
    }

    private val mLicenseService: ILicensingService.Stub = object : ILicensingService.Stub() {

        @Throws(RemoteException::class)
        override fun checkLicense(
            nonce: Long,
            packageName: String,
            listener: ILicenseResultListener
        ) {
            val callingUid = getCallingUid()
            serviceScope.launch {
                val response = try {
                    Log.v(TAG, "checkLicense($nonce, $packageName)")
                    checkLicenseCommon(packageName, callingUid, V1Parameters(nonce))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Log.e(TAG, "Unexpected error during checkLicense($packageName)", e)
                    ErrorResponse(ERROR_CONTACTING_SERVER)
                }

                /* If a license is found, it is now stored in `lastResponse`. Otherwise, it now contains
                 * an error. In either case, we should send it to the application.
                 */
                try {
                    when (response) {
                        is V1Response -> listener.verifyLicense(response.result, response.signedData, response.signature)
                        is ErrorResponse -> listener.verifyLicense(response.result, null, null)
                        is V2Response -> Unit // should never happen
                        null -> Unit // no license check was performed at all
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Remote threw an exception while returning license result $response")
                }
            }
        }

        @Throws(RemoteException::class)
        override fun checkLicenseV2(
            packageName: String,
            listener: ILicenseV2ResultListener,
            extraParams: Bundle?
        ) {
            val callingUid = getCallingUid()
            serviceScope.launch {
                val response = try {
                    Log.v(TAG, "checkLicenseV2($packageName, $extraParams)")
                    checkLicenseCommon(packageName, callingUid, V2Parameters)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Log.e(TAG, "Unexpected error during checkLicenseV2($packageName)", e)
                    null
                }

                /*
                 * Suppress failures on V2. V2 is commonly used by free apps whose checker
                 * will not throw users out of the app if it never receives a response.
                 *
                 * This means that users who are signed in to a Google account will not
                 * get a worse experience in these apps than users that are not signed in.
                 *
                 * Normally, we would otherwise always send the response.
                 */
                if (response?.result == LICENSED && response is V2Response) {
                    val bundle = Bundle()
                    Log.d(TAG, "checkLicenseV2: delivering LICENSED JWT (${response.jwt?.length ?: 0} chars)")
                    bundle.putString(KEY_V2_RESULT_JWT, response.jwt)

                    try {
                        listener.verifyLicense(response.result, bundle)
                    } catch (e: Exception) {
                        Log.w(TAG, "Remote threw an exception while returning license result $response")
                    }
                } else {
                    Log.i(TAG, "Suppressed negative license result for package $packageName")
                }
            }
        }

        override fun reportSuccessfulLicenseCheck(
            packageName: String?,
            extraParams: Bundle?
        ) {
            Log.d(TAG, "reportSuccessfulLicenseCheck for $packageName")
        }

        /**
         * Checks for license on all personal accounts, with last-resort fallback to an anonymous
         * Aurora Play session (matching CYC-4080 / CYC-4307) when no personal account is signed in
         * or personal accounts cannot license/purchase the free app (e.g. region mismatch).
         *
         * @return `null` if no check is performed (for example, because the feature is disabled),
         * an instance of [LicenseResponse] otherwise.
         */
        suspend fun checkLicenseCommon(
            packageName: String,
            callingUid: Int,
            request: LicenseRequestParameters
        ): LicenseResponse? {
            if (!isLicensingEnabled(this@LicensingService)) {
                Log.d(TAG, "not checking license, as it is disabled by user")
                return null
            }

            val packageInfo = try {
                packageManager.getPackageInfo(packageName, 0)
            } catch (e: PackageManager.NameNotFoundException) {
                Log.e(TAG,
                    "an app tried to request licenses for package $packageName, which does not exist"
                )
                return ErrorResponse(ERROR_INVALID_PACKAGE_NAME)
            }

            // Verify caller identity
            if (packageInfo.applicationInfo?.uid != callingUid) {
                Log.e(
                    TAG,
                    "an app illegally tried to request licenses for another app (caller: $callingUid)"
                )
                return ErrorResponse(ERROR_NON_MATCHING_UID)
            }

            val accounts = accountManager.getAccountsByType(AuthConstants.DEFAULT_ACCOUNT_TYPE)
            val packageManager = packageManager
            val accountsByName = accounts.associateBy { it.name }
            val orderedAccounts = orderPlayIntegrityAccountNames(accounts.map { it.name })
                .mapNotNull { accountsByName[it] }
                .ifEmpty { accounts.toList() }

            val purchaseFreeApps = isLicensingPurchaseFreeAppsEnabled(this@LicensingService)
            if (purchaseFreeApps) {
                Log.d(TAG, "Auto-purchase of free apps is enabled for $packageName")
            } else {
                Log.d(TAG, "Not auto-purchasing $packageName as it is disabled by the user")
            }

            val fallbackAndroidId = androidId?.toLongOrNull(16) ?: 1L
            val result = resolveLicenseWithAnonymousFallback(
                accounts = orderedAccounts,
                purchaseFreeApps = purchaseFreeApps,
                checkAccount = { account ->
                    httpClient.checkLicense(
                        account, accountManager, androidId, packageInfo, packageName, request
                    )
                },
                acquireFreeApp = { account ->
                    Log.d(TAG, "Attempting to acquire license for free app $packageName")
                    httpClient.acquireFreeAppLicense(
                        this@LicensingService,
                        account,
                        packageName
                    )
                },
                getAnonymousSession = { forceRefresh ->
                    Log.d(TAG, "Falling back to anonymous Play session for license check of $packageName (forceRefresh=$forceRefresh)")
                    DefaultAuroraAnonymousAuth.getSession(this@LicensingService, forceRefresh = forceRefresh)
                },
                invalidateAnonymousSession = { session ->
                    DefaultAuroraAnonymousAuth.invalidate(this@LicensingService, session)
                },
                checkAnonymous = { session ->
                    val sessionAndroidId = session.authData.gsfId.toLongOrNull(16) ?: fallbackAndroidId
                    httpClient.checkLicenseWithToken(
                        authToken = session.authData.authToken,
                        androidId = sessionAndroidId,
                        packageInfo = packageInfo,
                        packageName = packageName,
                        queryData = request,
                        propagateAuthExpired = true,
                    )
                },
                acquireAnonymousFreeApp = { session ->
                    Log.d(TAG, "Attempting to acquire free license for $packageName via anonymous Play session")
                    httpClient.acquireFreeAppLicenseWithAuthData(
                        this@LicensingService,
                        session.authData,
                        packageName
                    )
                },
            )

            if (accounts.isEmpty() && (result == null || !isAcceptedLicenseResult(result.result))) {
                handleNoAccounts(packageName, packageManager)
                // Preserve completed V1 responses (or transport error) so V1 clients aren't
                // stranded without a callback; keep V2 negative suppression separate.
                return if (request is V1Parameters) {
                    result ?: ErrorResponse(ERROR_CONTACTING_SERVER)
                } else {
                    null
                }
            }

            return result
        }

        private fun handleNoAccounts(packageName: String, packageManager: PackageManager) {
            try {
                Log.e(TAG, "not checking license, as user is not signed in")

                packageManager.getPackageInfo(packageName, 0)!!.let {
                    sendLicenseServiceNotification(
                        packageName,
                        packageManager.getApplicationLabel(it.applicationInfo!!),
                        it.applicationInfo!!.uid
                    )
                }

            } catch (e: PackageManager.NameNotFoundException) {
                Log.e(TAG, "ignored license request, but package name $packageName was not known!")
                // don't send sign in notification
            } catch (e: NullPointerException) {
                Log.e(TAG, "ignored license request, but couldn't get package info for $packageName")
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureInitialized(this)
        accountManager = AccountManager.get(this)
        httpClient = HttpClient()
        refreshAndroidId()
    }

    override fun onBind(intent: Intent): IBinder {
        ensureInitialized(this)

        if (intent.action == ACTION_BACKGROUND_LICENSING_SERVICE) {
            return backgroundLicenseService
        }

        if (androidId == null) {
            refreshAndroidId()
        }

        return mLicenseService
    }

    private fun refreshAndroidId() {
        runCatching {
            contentResolver.query(
                CHECKIN_SETTINGS_PROVIDER,
                arrayOf("androidId"),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToNext()) {
                    androidId = java.lang.Long.toHexString(cursor.getLong(0))
                }
            }
        }
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "FakeLicenseService"
        private const val KEY_V2_RESULT_JWT = "LICENSE_DATA"
        private const val ACTION_BACKGROUND_LICENSING_SERVICE =
            "com.android.vending.licensing.IBackgroundLicensingService"
        private const val TRANSACTION_REPORT_SUCCESSFUL_LICENSE_CHECK = 3

        private val CHECKIN_SETTINGS_PROVIDER: Uri =
            Uri.parse("content://com.google.android.gms.microg.settings/check-in")
    }
}
