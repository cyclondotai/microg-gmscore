package com.android.vending.licensing

import android.accounts.Account
import android.accounts.AccountManager
import android.accounts.AuthenticatorException
import android.accounts.OperationCanceledException
import android.content.pm.PackageInfo
import android.os.RemoteException
import android.util.Log
import com.android.vending.AUTH_TOKEN_SCOPE
import com.android.vending.buildRequestHeaders
import com.google.android.finsky.getAuthTokenForAccount
import io.ktor.client.plugins.ClientRequestException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.microg.vending.billing.core.HttpClient
import org.microg.vending.billing.proto.GoogleApiResponse
import java.io.IOException

private const val TAG = "FakeLicenseChecker"

/* Possible response codes for checkLicense v1, from
 * https://developer.android.com/google/play/licensing/licensing-reference#server-response-codes and
 * the LVL library.
 */

/**
 * The application is licensed to the user. The user has purchased the application, or is authorized to
 * download and install the alpha or beta version of the application.
 */
const val LICENSED: Int = 0x0

/**
 * The application is not licensed to the user.
 */
const val NOT_LICENSED: Int = 0x1

/**
 * The application is licensed to the user, but there is an updated application version available that is
 * signed with a different key.
 */
const val LICENSED_OLD_KEY: Int = 0x2

/**
 * Server error — the application (package name) was not recognized by Google Play.
 */
const val ERROR_NOT_MARKET_MANAGED: Int = 0x3

/**
 * Server error — the server could not load the application's key pair for licensing.
 */
const val ERROR_SERVER_FAILURE: Int = 0x4
const val ERROR_OVER_QUOTA: Int = 0x5

/**
 * Local error — the Google Play application was not able to reach the licensing server, possibly because
 * of network availability problems.
 */
const val ERROR_CONTACTING_SERVER: Int = 0x101

/**
 * Local error — the application requested a license check for a package that is not installed on the device.
 */
const val ERROR_INVALID_PACKAGE_NAME: Int = 0x102

/**
 * Local error — the application requested a license check for a package whose UID (package, user ID pair)
 * does not match that of the requesting application.
 */
const val ERROR_NON_MATCHING_UID: Int = 0x103


sealed class LicenseRequestParameters
data class V1Parameters(
    val nonce: Long
) : LicenseRequestParameters()
object V2Parameters : LicenseRequestParameters()

sealed class LicenseResponse(
    val result: Int
)
class V1Response(
    result: Int,
    val signedData: String,
    val signature: String
) : LicenseResponse(result)
class V2Response(
    result: Int,
    val jwt: String?
): LicenseResponse(result)
class ErrorResponse(
    result: Int
): LicenseResponse(result)

/**
 * Performs license check including caller UID verification, using a given account, for which
 * an auth token is fetched.
 */
@Throws(RemoteException::class)
suspend fun HttpClient.checkLicense(
    account: Account,
    accountManager: AccountManager,
    androidId: String?,
    packageInfo: PackageInfo,
    packageName: String,
    queryData: LicenseRequestParameters
) : LicenseResponse {

    val auth = try {
        getAuthTokenForAccount(
            accountManager = accountManager,
            account = account,
            authTokenType = AUTH_TOKEN_SCOPE,
            timeoutMs = LICENSE_AUTH_TOKEN_TIMEOUT_MS,
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: AuthenticatorException) {
        Log.e(TAG, "Could not fetch auth token for account $account", e)
        return ErrorResponse(ERROR_CONTACTING_SERVER)
    } catch (e: IOException) {
        Log.e(TAG, "Encountered a network error fetching auth token for account $account", e)
        return ErrorResponse(ERROR_CONTACTING_SERVER)
    } catch (e: OperationCanceledException) {
        Log.e(TAG, "Auth token request canceled for account $account", e)
        return ErrorResponse(ERROR_CONTACTING_SERVER)
    }

    if (auth == null) {
        return ErrorResponse(ERROR_CONTACTING_SERVER)
    }

    val decodedAndroidId = androidId?.toLongOrNull(16) ?: 1L

    return checkLicenseWithToken(
        authToken = auth,
        androidId = decodedAndroidId,
        packageInfo = packageInfo,
        packageName = packageName,
        queryData = queryData,
    )
}

internal class LicenseAuthExpiredException : Exception("Play licensing auth token expired (HTTP 401)")

@Throws(RemoteException::class)
internal suspend fun HttpClient.checkLicenseWithToken(
    authToken: String,
    androidId: Long,
    packageInfo: PackageInfo,
    packageName: String,
    queryData: LicenseRequestParameters,
    propagateAuthExpired: Boolean = false,
): LicenseResponse {
    return try {
        when (queryData) {
            is V1Parameters -> makeLicenseV1Request(
                packageName, authToken, packageInfo.versionCode, queryData.nonce, androidId
            ) ?: ErrorResponse(ERROR_CONTACTING_SERVER)
            is V2Parameters -> makeLicenseV2Request(
                packageName, authToken, packageInfo.versionCode, androidId
            ) ?: ErrorResponse(NOT_LICENSED)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: ClientRequestException) {
        if (propagateAuthExpired && e.response.status.value == 401) {
            throw LicenseAuthExpiredException()
        }
        Log.e(TAG, "Encountered HTTP ${e.response.status.value} during license check")
        ErrorResponse(ERROR_CONTACTING_SERVER)
    } catch (e: IOException) {
        Log.e(TAG, "Encountered a network error during operation", e)
        ErrorResponse(ERROR_CONTACTING_SERVER)
    } catch (e: OperationCanceledException) {
        ErrorResponse(ERROR_CONTACTING_SERVER)
    } catch (e: Exception) {
        Log.e(TAG, "Encountered an unexpected error during license check", e)
        ErrorResponse(ERROR_CONTACTING_SERVER)
    }
}

internal const val LICENSE_AUTH_TOKEN_TIMEOUT_MS = 15_000L
internal const val PERSONAL_PHASE_TIMEOUT_MS = 45_000L

internal fun isAcceptedLicenseResult(result: Int): Boolean =
    result == LICENSED || result == LICENSED_OLD_KEY || result == ERROR_NOT_MARKET_MANAGED

internal suspend fun <A, S> resolveLicenseWithAnonymousFallback(
    accounts: List<A>,
    purchaseFreeApps: Boolean,
    checkAccount: suspend (A) -> LicenseResponse,
    acquireFreeApp: suspend (A) -> Boolean,
    getAnonymousSession: suspend (forceRefresh: Boolean) -> S?,
    invalidateAnonymousSession: suspend (S) -> Unit,
    checkAnonymous: suspend (S) -> LicenseResponse,
    acquireAnonymousFreeApp: suspend (S) -> Boolean,
    personalPhaseTimeoutMs: Long = PERSONAL_PHASE_TIMEOUT_MS,
): LicenseResponse? {
    val personalResponse = if (accounts.isNotEmpty()) {
        withTimeoutOrNull(personalPhaseTimeoutMs) {
            resolveLicenseAcrossAccounts(
                accounts = accounts,
                purchaseFreeApps = purchaseFreeApps,
                checkAccount = checkAccount,
                acquireFreeApp = acquireFreeApp,
            )
        } ?: run {
            Log.w(TAG, "Personal account license phase timed out after ${personalPhaseTimeoutMs}ms; falling back to anonymous session")
            ErrorResponse(ERROR_CONTACTING_SERVER)
        }
    } else {
        null
    }

    if (personalResponse != null && isAcceptedLicenseResult(personalResponse.result)) {
        return personalResponse
    }

    var session = try {
        getAnonymousSession(false)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "Anonymous license fallback failed to fetch session (${e.javaClass.simpleName})")
        null
    } ?: return personalResponse

    var anonymousResponse = try {
        checkAnonymous(session)
    } catch (e: CancellationException) {
        throw e
    } catch (_: LicenseAuthExpiredException) {
        invalidateAnonymousSession(session)
        session = try {
            getAnonymousSession(true)
        } catch (refreshError: CancellationException) {
            throw refreshError
        } catch (refreshError: Exception) {
            Log.w(TAG, "Anonymous license fallback failed to refresh session (${refreshError.javaClass.simpleName})")
            null
        } ?: return personalResponse
        try {
            checkAnonymous(session)
        } catch (retryError: CancellationException) {
            throw retryError
        } catch (_: LicenseAuthExpiredException) {
            invalidateAnonymousSession(session)
            Log.w(TAG, "Anonymous license check rejected after session refresh (HTTP 401)")
            ErrorResponse(ERROR_CONTACTING_SERVER)
        } catch (retryError: Exception) {
            Log.w(TAG, "Anonymous license check failed after refresh (${retryError.javaClass.simpleName})")
            ErrorResponse(ERROR_CONTACTING_SERVER)
        }
    } catch (e: Exception) {
        Log.w(TAG, "Anonymous license check failed (${e.javaClass.simpleName})")
        ErrorResponse(ERROR_CONTACTING_SERVER)
    }

    if (isAcceptedLicenseResult(anonymousResponse.result)) {
        return anonymousResponse
    }

    // Only attempt free-app acquisition after a genuine NOT_LICENSED response (not transport/auth errors).
    if (purchaseFreeApps && anonymousResponse.result == NOT_LICENSED) {
        val acquired = try {
            acquireAnonymousFreeApp(session)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Anonymous free license acquisition failed (${e.javaClass.simpleName})")
            false
        }
        if (acquired) {
            anonymousResponse = try {
                checkAnonymous(session)
            } catch (e: CancellationException) {
                throw e
            } catch (_: LicenseAuthExpiredException) {
                invalidateAnonymousSession(session)
                ErrorResponse(ERROR_CONTACTING_SERVER)
            } catch (e: Exception) {
                Log.w(TAG, "Anonymous license re-check failed after acquisition (${e.javaClass.simpleName})")
                ErrorResponse(ERROR_CONTACTING_SERVER)
            }
            if (isAcceptedLicenseResult(anonymousResponse.result)) {
                return anonymousResponse
            }
        }
    }

    return personalResponse ?: anonymousResponse
}

internal suspend fun <A> resolveLicenseAcrossAccounts(
    accounts: List<A>,
    purchaseFreeApps: Boolean,
    checkAccount: suspend (A) -> LicenseResponse,
    acquireFreeApp: suspend (A) -> Boolean,
): LicenseResponse {
    var lastResponse: LicenseResponse = ErrorResponse(ERROR_CONTACTING_SERVER)
    var licensedOldKeyResponse: LicenseResponse? = null
    val unlicensedAccounts = mutableListOf<A>()
    for (account in accounts) {
        lastResponse = try {
            checkAccount(account)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "License check failed for account", e)
            ErrorResponse(ERROR_CONTACTING_SERVER)
        }

        if (lastResponse.result == LICENSED) {
            return lastResponse
        }
        if (lastResponse.result == LICENSED_OLD_KEY && licensedOldKeyResponse == null) {
            licensedOldKeyResponse = lastResponse
        }
        if (lastResponse.result == NOT_LICENSED) {
            unlicensedAccounts.add(account)
        }
    }

    if (licensedOldKeyResponse != null) {
        return licensedOldKeyResponse
    }

    if (purchaseFreeApps) {
        for (account in unlicensedAccounts) {
            val acquired = try {
                acquireFreeApp(account)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Free license acquisition failed for account", e)
                false
            }
            if (acquired) {
                lastResponse = try {
                    checkAccount(account)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "License re-check failed after free license acquisition", e)
                    ErrorResponse(ERROR_CONTACTING_SERVER)
                }
                if (isAcceptedLicenseResult(lastResponse.result)) {
                    return lastResponse
                }
            }
        }
    }

    return lastResponse
}

suspend fun HttpClient.makeLicenseV1Request(
    packageName: String, auth: String, versionCode: Int, nonce: Long, androidId: Long
): V1Response? = get(
    url = "https://play-fe.googleapis.com/fdfe/apps/checkLicense?pkgn=$packageName&vc=$versionCode&nnc=$nonce",
    headers = buildRequestHeaders(auth, androidId),
    adapter = GoogleApiResponse.ADAPTER,
    cache = false,
).payload?.licenseV1Response?.let {
    if (it.result != null && it.signedData != null && it.signature != null) {
        V1Response(it.result, it.signedData, it.signature)
    } else null
}

suspend fun HttpClient.makeLicenseV2Request(
    packageName: String,
    auth: String,
    versionCode: Int,
    androidId: Long
): V2Response? = get(
    url = "https://play-fe.googleapis.com/fdfe/apps/checkLicenseServerFallback?pkgn=$packageName&vc=$versionCode",
    headers = buildRequestHeaders(auth, androidId),
    adapter = GoogleApiResponse.ADAPTER,
    cache = false,
).payload?.licenseV2Response?.license?.jwt?.takeIf { it.isNotEmpty() }?.let {
    // Field present and non-empty ←→ user has license
    V2Response(LICENSED, it)
}