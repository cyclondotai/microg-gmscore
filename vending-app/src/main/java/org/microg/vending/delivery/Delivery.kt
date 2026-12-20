/*
 * SPDX-FileCopyrightText: 2025 e foundation
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.vending.delivery

import android.accounts.AccountManager
import android.content.Context
import android.util.Log
import com.android.vending.buildRequestHeaders
import com.google.android.finsky.BulkGrant
import com.google.android.finsky.BulkRequest
import com.google.android.finsky.BulkRequestWrapper
import com.google.android.finsky.BulkResponseWrapper
import com.google.android.finsky.DeviceSyncInfo
import com.google.android.finsky.SyncResponse
import com.google.android.finsky.splitinstallservice.PackageComponent
import com.google.android.finsky.syncDeviceInfo
import org.microg.vending.billing.core.AuthData
import org.microg.vending.billing.core.GooglePlayApi
import org.microg.vending.billing.core.GooglePlayApi.Companion.URL_DELIVERY
import org.microg.vending.billing.core.GooglePlayApi.Companion.URL_RESOLVE_WEBAPK
import org.microg.vending.billing.core.HttpClient
import org.microg.vending.billing.proto.GoogleApiResponse
import org.microg.vending.delivery.proto.ResolveWebApkResponse
import org.microg.vending.splitinstall.SPLIT_LANGUAGE_TAG
import java.net.URLEncoder

private const val TAG = "GmsVendingDelivery"

/**
 * Call the FDFE delivery endpoint to retrieve download URLs for the
 * desired components. If specific split install packages are requested,
 * only those will be contained in the result.
 */
suspend fun HttpClient.requestDownloadUrls(
        context: Context,
        packageName: String,
        versionCode: Long,
        auth: AuthData,
        requestSplitPackages: List<String>? = null,
        deliveryToken: String? = null,
        skipBulkGrant: Boolean = false,
): List<PackageComponent> {

    val requestUrl = StringBuilder("$URL_DELIVERY?doc=${URLEncoder.encode(packageName, "UTF-8")}&ot=1&vc=$versionCode")

    requestSplitPackages?.apply {
        requestUrl.append(
            "&bvc=$versionCode&pf=1&pf=2&pf=3&pf=4&pf=5&pf=7&pf=8&pf=9&pf=10&bda=4&bf=4&fdcf=1&fdcf=2&ch="
        )
        forEach { requestUrl.append("&mn=").append(it) }
    }

    deliveryToken?.let {
        requestUrl.append("&dtok=").append(URLEncoder.encode(it, "UTF-8"))
    }

    Log.v(TAG, "requestDownloadUrls start")
    val languages = requestSplitPackages?.filter { it.startsWith(SPLIT_LANGUAGE_TAG) }?.map {
        it.replace(SPLIT_LANGUAGE_TAG, "")
    }
    Log.d(TAG, "requestDownloadUrls languages: $languages")

    val androidId = parseHexAndroidId(auth.gsfId)
    val headers = buildRequestHeaders(
        auth = auth.authToken,
        androidId = androidId,
        languages
    ).minus(
        // TODO: understand behavior. According to tests, these headers break split install queries but may be needed for normal ones
        (if (requestSplitPackages != null) listOf("X-DFE-Encoded-Targets", "X-DFE-Phenotype", "X-DFE-Device-Id", "X-DFE-Client-Id") else emptyList()).toSet()
    )

    if (!skipBulkGrant) {
        kotlin.runCatching {
            //Authorize the account to prevent the inability to obtain split information
            post(
                    url = GooglePlayApi.URL_BULK,
                    headers = headers,
                    payload = BulkRequestWrapper.build {
                        request(BulkRequest.build {
                            packageName(packageName)
                            grant(BulkGrant.build { grantLevel = 1 })
                        })
                    },
                    adapter = BulkResponseWrapper.ADAPTER
            )
        }
    }

    val response = get(
        url = requestUrl.toString(),
        headers = headers,
        adapter = GoogleApiResponse.ADAPTER,
        cache = deliveryToken == null,
    )
    Log.d(TAG, "requestDownloadUrls end status=${response.payload?.deliveryResponse?.status}")

    val deliveryData = response.payload?.deliveryResponse?.deliveryData ?: return emptyList()
    val basePackage = deliveryData.let {
        if (it.baseUrl != null && it.baseBytes != null) {
            PackageComponent(packageName, "base", it.baseUrl, it.baseBytes.toLong())
        } else null
    }
    val splitComponents = deliveryData.splitPackages.filter {
        !it.splitPackageName.isNullOrEmpty() && !it.downloadUrl.isNullOrEmpty() && it.size != null && it.size > 0
    }.mapNotNull {
        val splitName = it.splitPackageName!!
        if (requestSplitPackages != null) {
            // Only download splits that match a requested module or language split.
            if (requestSplitPackages.any { requestComponent -> matchesRequestedSplit(splitName, requestComponent) }) {
                PackageComponent(packageName, splitName, it.downloadUrl!!, it.size!!.toLong())
            } else null
        } else {
            // Download all offered components (server chooses)
            PackageComponent(packageName, splitName, it.downloadUrl!!, it.size!!.toLong())
        }
    }

    val components = if (requestSplitPackages != null) {
        splitComponents
    } else {
        listOfNotNull(basePackage) + splitComponents
    }

    Log.d(TAG, "requestDownloadUrls end -> ${components.size} component(s)")

    return components
}

internal fun matchesRequestedSplit(splitPackageName: String, requestComponent: String): Boolean {
    if (splitPackageName == requestComponent) return true
    if (requestComponent.startsWith(SPLIT_LANGUAGE_TAG)) {
        val tag = requestComponent.removePrefix(SPLIT_LANGUAGE_TAG)
        val normalized = tag.replace('-', '_').lowercase(java.util.Locale.ROOT)
        val primary = normalized.substringBefore('_')
        val lowerSplit = splitPackageName.lowercase(java.util.Locale.ROOT)
        val candidates = buildSet {
            add("$SPLIT_LANGUAGE_TAG$normalized")
            add(requestComponent.lowercase(java.util.Locale.ROOT))
            if (primary.isNotEmpty()) add("$SPLIT_LANGUAGE_TAG$primary")
        }
        return candidates.any { candidate ->
            lowerSplit == candidate || lowerSplit.endsWith(".$candidate")
        }
    }
    return splitPackageName.startsWith("$requestComponent.")
}

internal fun allRequestedSplitsCovered(
    requestedSplits: List<String>,
    components: List<PackageComponent>,
): Boolean = requestedSplits.all { requestComponent ->
    components.any { matchesRequestedSplit(it.componentName, requestComponent) }
}

internal fun parseHexAndroidId(gsfId: String): Long {
    val trimmed = gsfId.trim()
    if (trimmed.isEmpty()) return 0L
    return trimmed.toULongOrNull(16)?.toLong() ?: 0L
}

/**
 * Call the FDFE `resolveWebApk` endpoint (`GET /fdfe/resolveWebApk?doc=<pkg>&wamToken=<token>`)
 * to exchange Chrome's WebAPK minting token (`wam_token`) for a Play delivery token (`dtok`).
 */
suspend fun HttpClient.resolveWebApk(
    packageName: String,
    wamToken: String,
    auth: AuthData,
): ResolveWebApkResponse? {
    val androidId = parseHexAndroidId(auth.gsfId)
    val headers = buildRequestHeaders(
        auth = auth.authToken,
        androidId = androidId,
    )
    val response = get(
        url = URL_RESOLVE_WEBAPK,
        headers = headers,
        params = mapOf(
            "doc" to packageName,
            "wamToken" to wamToken,
        ),
        adapter = GoogleApiResponse.ADAPTER,
        cache = false,
    )
    return response.payload?.resolveWebApkResponse
}