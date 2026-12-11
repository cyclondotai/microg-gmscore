/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast

import android.os.Bundle
import android.os.RemoteException
import android.util.Log
import com.google.android.gms.cast.RequestItem
import com.google.android.gms.cast.internal.IBundleCallback
import com.google.android.gms.cast.internal.ICastService
import com.google.android.gms.common.api.ApiMetadata
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.api.internal.IStatusCallback

private const val TAG = "GmsCastService"

/** Answers questions of the Cast SDK that are not about a certain receiver. */
class CastServiceImpl : ICastService.Stub() {

    override fun broadcastPrecacheMessageLegacy(callback: IStatusCallback?, arg2: Array<out String>?, precacheData: String?, metadata: ApiMetadata?) =
        precache(callback, precacheData, null)

    override fun broadcastPrecacheMessage(
        callback: IStatusCallback?, arg2: Array<out String>?, precacheData: String?, requestItems: MutableList<RequestItem>?, metadata: ApiMetadata?
    ) = precache(callback, precacheData, requestItems)

    /** Precaching only speeds up later requests. */
    private fun precache(callback: IStatusCallback?, precacheData: String?, requestItems: List<RequestItem>?) = reply(callback) {
        it.onResult(Status(if (precacheData.isNullOrEmpty() && requestItems.isNullOrEmpty()) PRECACHE_WITHOUT_DATA else PRECACHE_DISABLED))
    }

    override fun unused(data: ByteArray?, metadata: ApiMetadata?) {}

    override fun getCxLessStatus(callback: IStatusCallback?, metadata: ApiMetadata?) = reply(callback) { it.onResult(Status.SUCCESS) }

    override fun getFeatureFlags(callback: IBundleCallback?, flags: Array<out String>?, metadata: ApiMetadata?) =
        replyBundle(callback, metadata, flags?.asList()) { flag ->
            when (flag) {
                FLAG_OUTPUT_SWITCHER_ENABLED -> putBoolean(flag, ENABLE_OUTPUT_SWITCHER)
                FLAG_SHOW_SYSTEM_OUTPUT_SWITCHER_ON_CAST_ICON_CLICK -> putBoolean(flag, false)
                FLAG_CLIENT_ANALYTICS_ENABLED, FLAG_CLIENT_SESSION_ANALYTICS_ENABLED, FLAG_CLIENT_FEATURE_USAGE_ANALYTICS_ENABLED -> putBoolean(flag, false)
                FLAG_CLIENT_SESSION_ANALYTICS_MODE -> putInt(flag, 0)
            }
        }

    override fun getCastStatusCodeDictionary(callback: IBundleCallback?, dictionaries: Array<out String>?, metadata: ApiMetadata?) =
        replyBundle(callback, metadata, dictionaries?.asList()) { key ->
            when (key) {
                DICTIONARY_APP_SESSION_ERROR -> putSerializable(key, HashMap(CastStatusCodeMaps.APP_SESSION_ERRORS))
                DICTIONARY_APP_SESSION_CHANGE_REASON -> putSerializable(key, HashMap(CastStatusCodeMaps.APP_SESSION_CHANGE_REASONS))
            }
        }

    override fun getIntegerMaps(callback: IBundleCallback?, keys: Array<out String>?, metadata: ApiMetadata?) =
        replyBundle(callback, metadata, keys?.asList()) { key ->
            if (key == MAP_REASON_CODES) putSerializable(key, HashMap(CastStatusCodeMaps.REASON_CODES))
        }

    override fun getBundle(callback: IBundleCallback?, keys: MutableList<String>?, metadata: ApiMetadata?) =
        replyBundle(callback, metadata, keys) { key ->
            when (key) {
                KEY_CAST_ENABLED_STATUS -> putInt(key, CAST_ENABLED)
                KEY_NEARBY_TOGGLE_STATE -> putBoolean(key, false)
                KEY_NEARBY_TOGGLE_TIMESTAMP -> putLong(key, 0)
            }
        }

    private fun replyBundle(callback: IBundleCallback?, metadata: ApiMetadata?, keys: List<String?>?, put: Bundle.(String) -> Unit) = reply(callback) {
        val bundle = Bundle()
        keys.orEmpty().filterNotNull().forEach { key -> bundle.put(key) }
        it.onBundle(bundle, replyMetadata(metadata))
    }

    private fun <T : Any> reply(callback: T?, block: (T) -> Unit) {
        try {
            callback?.let(block)
        } catch (e: RemoteException) {
            Log.w(TAG, e)
        }
    }

    companion object {
        /**
         * Whether apps may use the system's output switcher. It then is the `MediaRoute2ProviderService` of this app that has to
         * offer the receivers to it.
         */
        const val ENABLE_OUTPUT_SWITCHER = true

        private const val PREFIX = "com.google.android.gms.cast."
        private const val FLAG_OUTPUT_SWITCHER_ENABLED = "${PREFIX}FLAG_OUTPUT_SWITCHER_ENABLED"
        private const val FLAG_SHOW_SYSTEM_OUTPUT_SWITCHER_ON_CAST_ICON_CLICK = "${PREFIX}FLAG_SHOW_SYSTEM_OUTPUT_SWITCHER_ON_CAST_ICON_CLICK"
        private const val FLAG_CLIENT_ANALYTICS_ENABLED = "${PREFIX}FLAG_CLIENT_ANALYTICS_ENABLED"
        private const val FLAG_CLIENT_SESSION_ANALYTICS_ENABLED = "${PREFIX}FLAG_CLIENT_SESSION_ANALYTICS_ENABLED"
        private const val FLAG_CLIENT_FEATURE_USAGE_ANALYTICS_ENABLED = "${PREFIX}FLAG_CLIENT_FEATURE_USAGE_ANALYTICS_ENABLED"
        private const val FLAG_CLIENT_SESSION_ANALYTICS_MODE = "${PREFIX}FLAG_CLIENT_SESSION_ANALYTICS_MODE"

        private const val DICTIONARY_APP_SESSION_ERROR = "${PREFIX}DICTIONARY_CAST_STATUS_CODES_TO_APP_SESSION_ERROR"
        private const val DICTIONARY_APP_SESSION_CHANGE_REASON = "${PREFIX}DICTIONARY_CAST_STATUS_CODES_TO_APP_SESSION_CHANGE_REASON"
        private const val MAP_REASON_CODES = "${PREFIX}MAP_CAST_STATUS_CODES_TO_CAST_REASON_CODES"

        internal const val KEY_CAST_ENABLED_STATUS = "${PREFIX}BUNDLE_KEY_CAST_ENABLED_STATUS"
        internal const val KEY_NEARBY_TOGGLE_STATE = "${PREFIX}SETTINGS_KEY_CAST_NEARBY_TOGGLE_STATE"
        internal const val KEY_NEARBY_TOGGLE_TIMESTAMP = "${PREFIX}SETTINGS_KEY_CAST_NEARBY_TOGGLE_TIMESTAMP"
        internal const val CAST_ENABLED = 1

        private const val PRECACHE_WITHOUT_DATA = 2490
        private const val PRECACHE_DISABLED = 2491
    }
}

/** What apps are told about the status codes that Google Play Services reports. */
internal object CastStatusCodeMaps {
    /** To `CastReasonCodes` */
    val REASON_CODES: Map<Int, Int> = mapOfCodes(
        1 to listOf(8),
        2 to listOf(0, 2002, 2154, 2156, 2157, 2158, 2159, 2160, 2161, 2300),
        3 to listOf(2005) + (2050..2055),
        4 to listOf(2150, 2151),
        5 to listOf(2152, 2153),
        6 to (2250..2258) + (2262..2275),
        7 to listOf(15),
        8 to listOf(7, 2259, 2260, 2276),
        9 to listOf(2155),
        10 to (2470..2478).toList(),
        11 to (2019..2022).toList(),
        12 to listOf(2420, 2422),
        13 to listOf(2421, 2423),
        14 to listOf(2424, 2425, 2426),
        15 to (2427..2430).toList()
    )

    val APP_SESSION_CHANGE_REASONS: Map<Int, Int> = mapOf(
        1 to 13, 2 to 12, 2005 to 27, 2016 to 15, 2019 to 24, 2020 to 25, 2021 to 26, 2022 to 33,
        2050 to 28, 2051 to 29, 2052 to 30, 2053 to 31, 2054 to 32, 2055 to 8,
        2154 to 9, 2155 to 16, 2156 to 18, 2157 to 19, 2158 to 20, 2159 to 21, 2160 to 22, 2161 to 23, 2310 to 14
    )

    val APP_SESSION_ERRORS: Map<Int, Int> = mapOf(
        0 to 34, 7 to 2, 15 to 4, 2000 to 6, 2002 to 14, 2003 to 20, 2004 to 21,
        2150 to 43, 2151 to 44, 2152 to 45, 2153 to 46, 2300 to 34, 2301 to 36, 2350 to 38,
        2250 to 66, 2251 to 67, 2252 to 68, 2253 to 69, 2254 to 70, 2255 to 71, 2256 to 72, 2257 to 73, 2258 to 40, 2259 to 75,
        2260 to 76, 2262 to 78, 2263 to 79, 2264 to 80, 2265 to 81, 2266 to 82, 2267 to 83, 2268 to 84, 2269 to 85, 2270 to 86,
        2271 to 87, 2272 to 88, 2273 to 89, 2274 to 90, 2275 to 91, 2276 to 94, 2277 to 7, 2278 to 8, 2279 to 9, 2280 to 10,
        2281 to 11, 2282 to 12, 2283 to 95, 2284 to 15, 2285 to 16, 2286 to 96, 2288 to 97, 2289 to 99, 2293 to 98,
        2400 to 47, 2401 to 48, 2402 to 49, 2403 to 50, 2404 to 51, 2405 to 52, 2406 to 53, 2472 to 26, 2473 to 27, 2477 to 92, 2478 to 93
    ) + mapOfCodes(
        13 to (2452..2459).toList(),
        28 to listOf(2470, 2471, 2474, 2475, 2476),
        32 to (2200..2210).toList(),
        33 to (2490..2493).toList(),
        35 to listOf(2100, 2103, 2104),
        37 to listOf(2450, 2451),
        39 to (2351..2358).toList(),
        42 to listOf(2311, 2312, 2313)
    )

    private fun mapOfCodes(vararg entries: Pair<Int, List<Int>>): Map<Int, Int> =
        entries.flatMap { (value, codes) -> codes.map { it to value } }.toMap()
}
