/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.protocol

import android.content.Context
import android.util.Log
import com.google.android.gms.cast.CastStatusCodes
import com.google.android.gms.cast.internal.CastEurekaInfo
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "GmsCastTcpProber"

/** What is known about a receiver after asking it. */
class CastProbeResult internal constructor(
    /** `CastStatusCodes.SUCCESS`, or why the receiver could not be asked. */
    val statusCode: Int,
    val eurekaInfo: EurekaInfo? = null,
    /** For each app it was asked for, unless the receiver did not tell. */
    val appAvailability: Map<String, Boolean> = emptyMap(),
    val receiverStatus: CastReceiverStatus? = null,
    val deviceInfo: DeviceInfo? = null
) {
    class EurekaInfo(
        val version: Int,
        val name: String?,
        /** Without dashes, like the ids found by mDNS. */
        val deviceId: String?,
        val isMultizoneSupported: Boolean,
        val manufacturer: String?,
        val productName: String?,
        val buildType: String?,
        val castBuildRevision: String?,
        val systemBuildNumber: String?,
        val isMultiplexSupported: Boolean,
        val cloudDeviceId: String?,
        /** Whether the receiver was set up, `null` if not known. */
        val isTosAccepted: Boolean?
    ) {
        fun toCastEurekaInfo(): CastEurekaInfo = CastEurekaInfo().also {
            it.version = version
            it.multizoneSupported = isMultizoneSupported
            it.manufacturer = manufacturer
            it.productName = productName
            it.buildType = buildType
            it.castBuildVersion = castBuildRevision
            it.systemBuildNumber = systemBuildNumber
            it.multiplexSupported = isMultiplexSupported
        }
    }

    class DeviceInfo(
        val deviceId: String?,
        val friendlyName: String?,
        val deviceModel: String?,
        val deviceIconUrl: String?,
        /** See `CastDevice.CAPABILITY_*`. */
        val capabilities: Int?,
        val receiverMetricsId: String?
    )

    val isSuccess: Boolean
        get() = statusCode == CastStatusCodes.SUCCESS

    /** Which of the criteria the receiver fulfills: ids of apps it can run, or `%` and a namespace of the app it runs. */
    fun matchedCriteria(criteria: Collection<String>): Set<String> {
        if (eurekaInfo?.isTosAccepted == false) return emptySet()
        return criteria.filter { criterion ->
            if (criterion.startsWith(CastTcpProber.NAMESPACE_CRITERION_PREFIX)) {
                criterion.removePrefix(CastTcpProber.NAMESPACE_CRITERION_PREFIX) in receiverStatus?.application?.namespaces.orEmpty()
            } else {
                appAvailability[criterion] == true
            }
        }.toSet()
    }
}

/** Finds out about a receiver with a connection that is only used for this. */
class CastTcpProber(
    private val config: CastTransportConfig = CastTransportConfig(),
    private val cache: CastAppAvailabilityCache = CastAppAvailabilityCache.instance
) {
    /**
     * Asks the receiver and blocks until it answered. An answer that is missing does not make the probe fail, except for the
     * [CastReceiverStatus] that every receiver has.
     *
     * @param deviceId what the result is cached for
     * @param criteria the ids of the apps to ask for, unless it is already known whether they are available. Others that start
     *                 with `%` are ignored, see [CastProbeResult.matchedCriteria].
     */
    fun probe(deviceId: String, host: String, port: Int, criteria: Collection<String>): CastProbeResult {
        val connection = ProbeConnection(host, port)
        try {
            val connected = connection.connect()
            if (connected != CastStatusCodes.SUCCESS) return CastProbeResult(connected)

            val eurekaInfo = connection.request(CastNamespaces.SETUP, eurekaInfoRequest(), CastV2Transport.SETUP_REQUEST_ID)?.let { parseEurekaInfo(it) }

            val appIds = criteria.filter { !it.startsWith(NAMESPACE_CRITERION_PREFIX) }.distinct()
            val unknownAppIds = appIds.filter { cache.get(deviceId, it) == null }
            if (unknownAppIds.isNotEmpty()) {
                val response = connection.request(CastNamespaces.RECEIVER, CastDeviceClient.appAvailabilityRequest(unknownAppIds))
                if (response != null) cache.putAll(deviceId, CastDeviceClient.parseAppAvailability(response).filterKeys { it in unknownAppIds })
            }

            val status = connection.request(CastNamespaces.RECEIVER, JSONObject().put("type", "GET_STATUS"))
                ?: return CastProbeResult(connection.failure, eurekaInfo, cache.getAll(deviceId, appIds))

            val deviceInfo = if (eurekaInfo != null && eurekaInfo.version >= DEVICE_INFO_VERSION) {
                connection.request(CastNamespaces.RECEIVER_DISCOVERY, JSONObject().put("type", "GET_DEVICE_INFO"))?.let { parseDeviceInfo(it) }
            } else null

            return CastProbeResult(
                CastStatusCodes.SUCCESS, eurekaInfo, cache.getAll(deviceId, appIds), CastDeviceClient.parseStatus(status), deviceInfo
            )
        } finally {
            connection.close()
        }
    }

    private inner class ProbeConnection(host: String, port: Int) : CastV2Transport.Listener {
        private val sourceId = "$PACKAGE_NAME-${nextSourceId.getAndIncrement()}"
        private val transport = CastV2Transport(
            host, port, CastTransportConfig(
                tls = config.tls,
                deviceAuthMode = config.deviceAuthMode,
                heartbeatIntervalMs = config.heartbeatIntervalMs,
                heartbeatTimeoutMs = config.heartbeatTimeoutMs,
                reconnectDelaysMs = emptyList()
            ), this
        )
        private val connected = CountDownLatch(1)

        /** Why the last request failed. */
        @Volatile
        var failure = CastStatusCodes.TIMEOUT
            private set

        fun connect(): Int {
            transport.connect()
            failure = CastStatusCodes.TIMEOUT
            if (!connected.await(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) return CastStatusCodes.TIMEOUT
            if (transport.state != CastV2Transport.State.CONNECTED) return failure
            val payload = JSONObject().put("type", "CONNECT").put("package", PACKAGE_NAME).put("origin", JSONObject()).toString()
            transport.connectVirtual(sourceId, CastV2Transport.PLATFORM_RECEIVER) { payload }
            return CastStatusCodes.SUCCESS
        }

        /** Returns `null` if the request failed or the receiver does not know it. */
        fun request(namespace: String, request: JSONObject, idField: String = CastV2Transport.REQUEST_ID): JSONObject? {
            if (transport.state != CastV2Transport.State.CONNECTED) return null
            val done = CountDownLatch(1)
            var result: CastResult<JSONObject>? = null
            transport.request(sourceId, CastV2Transport.PLATFORM_RECEIVER, namespace, request, idField, config.requestTimeoutMs.coerceAtMost(REQUEST_TIMEOUT_MS)) {
                result = it
                done.countDown()
            }
            done.await()
            return when (val it = result) {
                is CastResult.Success -> it.value.takeIf { response -> response.string("type") != "INVALID_REQUEST" }
                is CastResult.Failure -> {
                    Log.d(TAG, "Request failed: ${it.statusCode}")
                    failure = it.statusCode
                    null
                }

                null -> null
            }
        }

        fun close() = transport.close()

        override fun onConnected() = connected.countDown()

        override fun onConnectionFailed(statusCode: Int) {
            failure = statusCode
            connected.countDown()
        }

        override fun onSuspended(reason: Int) {}
        override fun onReconnected() {}
        override fun onDisconnected(reason: Int) {}
        override fun onMessage(message: CastMessage) {}
        override fun onVirtualConnectionClosed(sourceId: String, destinationId: String) {}
    }

    companion object {
        internal const val NAMESPACE_CRITERION_PREFIX = "%"
        private const val PACKAGE_NAME = "gms_cast_prober"
        private const val CONNECT_TIMEOUT_MS = 20_000L
        private const val REQUEST_TIMEOUT_MS = 5_000L

        /** The versions of the eureka info since which there are certain features. */
        private const val DEVICE_INFO_VERSION = 5

        private val nextSourceId = AtomicInteger(1)
        private val EUREKA_INFO_PARAMS = listOf(
            "version", "name", "multizone", "device_info.ssdp_udn", "device_info.manufacturer", "device_info.product_name",
            "build_info.build_type", "build_info.cast_build_revision", "build_info.system_build_number",
            "device_info.capabilities.multiplexed_connections_supported", "device_info.cloud_device_id", "tos_accepted"
        )

        @JvmStatic
        fun create(context: Context): CastTcpProber = CastTcpProber(CastConnectionPool.getInstance(context).config)

        private fun eurekaInfoRequest(): JSONObject =
            JSONObject().put("type", "eureka_info").put("data", JSONObject().put("params", JSONArray(EUREKA_INFO_PARAMS)))

        internal fun parseEurekaInfo(response: JSONObject): CastProbeResult.EurekaInfo? {
            if (response.optInt("response_code", 200) != 200) return null
            val data = response.optJSONObject("data") ?: return null
            // Old versions have all values at the top
            val device = data.optJSONObject("device_info")
            val build = data.optJSONObject("build_info")
            fun string(group: JSONObject?, name: String) = group?.string(name) ?: data.string(name)
            val capabilities = device?.optJSONObject("capabilities") ?: data.optJSONObject("capabilities")
            return CastProbeResult.EurekaInfo(
                version = data.optInt("version", 0),
                name = data.string("name"),
                deviceId = string(device, "ssdp_udn")?.replace("-", ""),
                isMultizoneSupported = data.has("multizone"),
                manufacturer = string(device, "manufacturer"),
                productName = string(device, "product_name"),
                buildType = string(build, "build_type"),
                castBuildRevision = string(build, "cast_build_revision"),
                systemBuildNumber = string(build, "system_build_number"),
                isMultiplexSupported = capabilities?.boolean("multiplexed_connections_supported") ?: false,
                cloudDeviceId = string(device, "cloud_device_id"),
                isTosAccepted = data.boolean("tos_accepted")
            )
        }

        internal fun parseDeviceInfo(response: JSONObject): CastProbeResult.DeviceInfo? {
            if (response.string("type") != "DEVICE_INFO") return null
            return CastProbeResult.DeviceInfo(
                deviceId = response.string("deviceId"),
                friendlyName = response.string("friendlyName"),
                deviceModel = response.string("deviceModel"),
                deviceIconUrl = response.string("deviceIconUrl"),
                capabilities = response.string("deviceCapabilities")?.toIntOrNull(),
                receiverMetricsId = response.string("receiverMetricsId")
            )
        }
    }
}
