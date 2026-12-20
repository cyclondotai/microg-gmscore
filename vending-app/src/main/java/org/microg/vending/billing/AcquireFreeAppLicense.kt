package org.microg.vending.billing

import android.accounts.Account
import android.content.Context
import android.util.Log
import io.ktor.client.plugins.ClientRequestException
import io.ktor.client.statement.readBytes
import kotlinx.coroutines.CancellationException
import org.microg.gms.checkin.DeviceConfig
import org.microg.gms.checkin.DeviceFeature
import org.microg.gms.common.DeviceConfiguration
import org.microg.vending.UploadDeviceConfigRequest
import org.microg.vending.billing.core.GooglePlayApi.Companion.URL_DETAILS
import org.microg.vending.billing.core.GooglePlayApi.Companion.URL_PURCHASE
import org.microg.vending.billing.core.GooglePlayApi.Companion.URL_UPLOAD_DEVICE_CONFIG
import org.microg.vending.billing.core.HeaderProvider
import org.microg.vending.billing.core.HttpClient
import org.microg.vending.billing.proto.BuyResponse
import org.microg.vending.billing.proto.DetailsResponse
import org.microg.vending.billing.proto.GoogleApiResponse

internal fun extractFreeAppPurchaseParameters(
    packageName: String,
    detailsResult: DetailsResponse?,
): Map<String, String>? {
    val item = detailsResult?.item
    val appDetails = item?.details?.appDetails
    val versionCode = appDetails?.versionCode
    if (detailsResult == null || versionCode == null || appDetails.packageName != packageName) {
        Log.e(TAG, "Unable to auto-purchase $packageName because the server did not send sufficient or matching details")
        return null
    }

    val offer = item.offer
    if (offer == null) {
        Log.e(TAG, "Unable to auto-purchase $packageName because the app is not being offered at the store")
        return null
    }

    if (offer.micros != 0L) {
        Log.e(TAG, "Unable to auto-purchase $packageName because it is not a free app")
        return null
    }

    val offerType = offer.offerType?.takeIf { it > 0 }
    if (offerType == null) {
        Log.e(TAG, "Unable to auto-purchase $packageName because the free offer has no valid offerType")
        return null
    }

    return mapOf(
        "ot" to offerType.toString(),
        "doc" to packageName,
        "vc" to versionCode.toString(),
    )
}

private suspend fun safeErrorSummary(error: Exception): String = when (error) {
    is ClientRequestException -> {
        val status = error.response.status.value
        val detail = try {
            val body = error.response.readBytes()
            val message = GoogleApiResponse.ADAPTER.decode(body).commands?.displayErrorMessage
            message?.replace(Regex("\\s+"), " ")?.trim()?.take(160)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }?.takeIf { it.isNotBlank() }
        if (detail != null) "HTTP $status: $detail" else "HTTP $status"
    }
    else -> error.javaClass.simpleName
}

internal fun fillMissingDeviceIdentity(
    authData: org.microg.vending.billing.core.AuthData,
    fallbackGsfId: String,
    fallbackConsistencyToken: String,
): org.microg.vending.billing.core.AuthData = authData.copy(
    gsfId = authData.gsfId.ifBlank { fallbackGsfId },
    deviceCheckInConsistencyToken = authData.deviceCheckInConsistencyToken.ifBlank { fallbackConsistencyToken },
)

internal suspend fun acquireFreeAppLicenseWithTransport(
    packageName: String,
    buildHeaders: (deviceConfigToken: String?) -> Map<String, String>,
    fetchDetails: suspend (headers: Map<String, String>) -> DetailsResponse?,
    submitPurchase: suspend (headers: Map<String, String>, parameters: Map<String, String>) -> BuyResponse?,
    uploadConfig: suspend (headers: Map<String, String>) -> String?,
    isDeviceConfigRetryable: (Exception) -> Boolean = { it is ClientRequestException && it.response.status.value == 400 },
): Boolean {
    var headers = buildHeaders(null)

    // Check if app is free
    val detailsResult = try {
        fetchDetails(headers)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e(TAG, "Unable to auto-purchase $packageName: details request failed (${safeErrorSummary(e)})")
        return false
    }

    val parameters = extractFreeAppPurchaseParameters(packageName, detailsResult) ?: return false

    // Purchase app
    val buyResult: BuyResponse? = try {
        submitPurchase(headers, parameters)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        val errorSummary = safeErrorSummary(e)
        Log.w(TAG, "acquireFreeAppLicense: purchase failed ($errorSummary)")
        if (isDeviceConfigRetryable(e)) {
            val deviceConfigResultToken = try {
                uploadConfig(headers)
            } catch (uploadError: CancellationException) {
                throw uploadError
            } catch (uploadError: Exception) {
                Log.w(TAG, "acquireFreeAppLicense: device config upload failed (${safeErrorSummary(uploadError)})")
                null
            }
            if (deviceConfigResultToken == null) {
                Log.e(TAG, "Unable to auto-purchase $packageName: device config upload produced no token")
                return false
            }
            headers = buildHeaders(deviceConfigResultToken)
            val refreshedDetails = try {
                fetchDetails(headers)
            } catch (detailsError: CancellationException) {
                throw detailsError
            } catch (detailsError: Exception) {
                Log.e(TAG, "Unable to auto-purchase $packageName: details refresh failed (${safeErrorSummary(detailsError)})")
                return false
            }
            val refreshedParameters = extractFreeAppPurchaseParameters(packageName, refreshedDetails) ?: return false
            try {
                submitPurchase(headers, refreshedParameters)
            } catch (retryError: CancellationException) {
                throw retryError
            } catch (retryError: Exception) {
                Log.e(TAG, "Unable to auto-purchase $packageName: retry purchase failed (${safeErrorSummary(retryError)})")
                return false
            }
        } else {
            Log.e(TAG, "Unable to auto-purchase $packageName: purchase request failed ($errorSummary)")
            return false
        }
    }

    if (buyResult?.deliveryToken.isNullOrBlank()) {
        Log.e(TAG, "Auto-purchasing $packageName failed. Was the purchase rejected by the server?")
        return false
    } else {
        Log.i(TAG, "Auto-purchased $packageName.")
    }

    return true
}

suspend fun HttpClient.acquireFreeAppLicense(context: Context, account: Account, packageName: String): Boolean {
    val authData = try {
        AuthManager.getAuthDataSuspend(context, account)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "Unable to auto-purchase $packageName because authentication failed", e)
        return false
    }

    val deviceInfo = try {
        createDeviceEnvInfo(context)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "Unable to auto-purchase $packageName because device environment info failed", e)
        return false
    }

    if (deviceInfo == null || authData == null) {
        Log.e(
            TAG,
            "Unable to auto-purchase $packageName (deviceInfoAvailable=${deviceInfo != null}, authDataAvailable=${authData != null})"
        )
        return false
    }

    return acquireFreeAppLicenseWithAuthData(context, authData, packageName)
}

suspend fun HttpClient.acquireFreeAppLicenseWithAuthData(
    context: Context,
    authData: org.microg.vending.billing.core.AuthData,
    packageName: String,
): Boolean {
    val deviceInfo = try {
        createDeviceEnvInfo(context)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "Unable to auto-purchase $packageName because device environment info failed (${safeErrorSummary(e)})")
        return false
    } ?: return false

    val effectiveAuthData = if (authData.gsfId.isBlank() || authData.deviceCheckInConsistencyToken.isBlank()) {
        val fallbackGsfId = runCatching {
            GServices.getString(context.contentResolver, "android_id", "0")
                ?.toBigIntegerOrNull()
                ?.takeIf { it > java.math.BigInteger.ZERO }
                ?.toString(16)
                .orEmpty()
        }.getOrDefault("")
        val fallbackConsistencyToken = try {
            CheckinServiceClient.getConsistencyTokenSuspend(context)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            ""
        }
        fillMissingDeviceIdentity(authData, fallbackGsfId, fallbackConsistencyToken)
    } else {
        authData
    }

    return acquireFreeAppLicenseWithTransport(
        packageName = packageName,
        buildHeaders = { deviceConfigToken ->
            if (deviceConfigToken != null) {
                effectiveAuthData.deviceConfigToken = deviceConfigToken
            }
            HeaderProvider.getDefaultHeaders(effectiveAuthData, deviceInfo)
        },
        fetchDetails = { headers ->
            get(
                url = URL_DETAILS,
                headers = headers,
                params = mapOf("doc" to packageName),
                adapter = GoogleApiResponse.ADAPTER,
                cache = false,
            ).payload?.detailsResponse
        },
        submitPurchase = { headers, parameters ->
            purchase(headers, parameters)
        },
        uploadConfig = { headers ->
            uploadDeviceConfig(context, headers)
        },
    )
}

private suspend fun HttpClient.purchase(headers: Map<String, String> = emptyMap(), parameters: Map<String, String> = emptyMap()) = post(
    url = URL_PURCHASE,
    headers = headers,
    params = parameters,
    adapter = GoogleApiResponse.ADAPTER
).payload?.buyResponse


private fun DeviceConfiguration.asProto(): DeviceConfig = DeviceConfig(
    availableFeature = availableFeatures,
    densityDpi = densityDpi,
    glEsVersion = glEsVersion,
    glExtension = glExtensions,
    hasFiveWayNavigation = hasFiveWayNavigation,
    hasHardKeyboard = hasHardKeyboard,
    heightPixels = heightPixels,
    keyboardType = keyboardType,
    locale = locales,
    nativePlatform = nativePlatforms,
    navigation = navigation,
    screenLayout = screenLayout,
    sharedLibrary = sharedLibraries,
    touchScreen = touchScreen,
    widthPixels = widthPixels,
    deviceFeatures = availableFeatures.map { name -> DeviceFeature(name, 0) }
)

private suspend fun HttpClient.uploadDeviceConfig(context: Context, headers: Map<String, String> = emptyMap()) = post(
    url = URL_UPLOAD_DEVICE_CONFIG,
    headers = headers,
    payload = UploadDeviceConfigRequest(DeviceConfiguration(context).asProto()),
    adapter = GoogleApiResponse.ADAPTER
).payload?.uploadDeviceConfigResponse?.deviceConfigToken
