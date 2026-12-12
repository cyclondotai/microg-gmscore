/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.protocol

import android.os.Build
import com.google.android.gms.cast.CastStatusCodes
import org.json.JSONArray
import org.json.JSONObject
import org.microg.gms.common.Constants

/** Identifies a connection to a receiver. Speaker groups have the address of one of their devices and a port of their own. */
data class CastDeviceKey(val deviceId: String, val host: String, val port: Int)

class CastLaunchOptions(
    /** Launch the app again if it is already running, instead of joining it. */
    val relaunchIfRunning: Boolean = false,
    val language: String? = null,
    val androidReceiverCompatible: Boolean = false,
    val credentials: String? = null,
    val credentialsType: String? = null
)

/** An app a [CastDeviceClient] is connected to. */
class CastAppConnection(val app: CastReceiverApp, val wasLaunched: Boolean)

/**
 * One of possibly several users of the connection to a receiver.
 *
 * All methods can be called from any thread and never block, results are reported on [CastExecutors.control]. Once [connect] was
 * called, [disconnect] must be called eventually.
 */
class CastDeviceClient internal constructor(
    private val pool: CastConnectionPool,
    val key: CastDeviceKey,
    val packageName: String,
    /** Whether to connect to the app on the receiver again after the connection was lost and reestablished. */
    private val rejoinApp: Boolean,
    private val listener: Listener
) {
    interface Listener {
        /** @param reconnected whether this follows [onSuspended] */
        fun onConnected(reconnected: Boolean) {}
        fun onConnectionFailed(statusCode: Int) {}
        fun onSuspended(reason: Int) {}
        fun onDisconnected(reason: Int) {}
        fun onReceiverStatus(status: CastReceiverStatus) {}

        /** The app this client was connected to is gone, and not because [stopApp] or [leaveApp] was called. */
        fun onAppDisconnected(reason: Int) {}

        /** The app closed the connection to this client. It may still run. */
        fun onAppConnectionClosed() {}
        fun onTextMessage(namespace: String, message: String) {}
        fun onBinaryMessage(namespace: String, message: ByteArray) {}
    }

    private class PendingLaunch(val appId: String, val complete: (CastReceiverApp) -> Unit) {
        /** The receiver has seen the request. */
        @Volatile
        var acknowledged = false
    }

    /** How the receiver knows this client. */
    val sourceId: String = pool.newSourceId(packageName)

    // All below is only used on CastExecutors.control
    private var connection: CastDeviceConnection? = null
    private var connectionGeneration = 0L
    private var app: CastReceiverApp? = null
    private var pendingLaunch: PendingLaunch? = null
    private var stoppingSessionId: String? = null
    private var wasConnected = false

    /** What this client has virtual connections to. */
    internal val destinations = LinkedHashSet<String>()

    /** Whether connected, as far as known. */
    @Volatile
    var isConnected: Boolean = false
        private set

    /** The app this client is connected to. */
    @Volatile
    var currentApp: CastReceiverApp? = null
        private set

    /** The last known status. */
    val status: CastReceiverStatus?
        get() = connection?.effectiveStatus

    fun connect() = CastExecutors.onControl {
        val existing = connection
        when {
            existing == null -> pool.acquire(key).also { connection = it }.attach(this)
            existing.isConnected -> listener.onConnected(false)
        }
    }

    /** Leaves the app and, if this is the last client, closes the connection. The listener is not told about it. */
    fun disconnect() = CastExecutors.onControl {
        connection?.detach(this)
        reset()
    }

    fun getStatus(callback: (CastResult<CastReceiverStatus>) -> Unit) {
        val request = JSONObject().put("type", "GET_STATUS")
        receiverRequest(request, accept = { it.string("type") == RECEIVER_STATUS }) { result ->
            callback(result.map { parseStatus(it) })
        }
    }

    /** Asks which apps the receiver can run. */
    fun getAppAvailability(appIds: Collection<String>, callback: (CastResult<Map<String, Boolean>>) -> Unit) {
        receiverRequest(appAvailabilityRequest(appIds)) { result -> callback(result.map { parseAppAvailability(it) }) }
    }

    fun launchApp(appId: String, options: CastLaunchOptions = CastLaunchOptions(), callback: (CastResult<CastAppConnection>) -> Unit) {
        if (options.relaunchIfRunning) {
            CastExecutors.onControl { launch(appId, options, callback) }
        } else getStatus { result ->
            val running = (result as? CastResult.Success)?.value?.applications?.firstOrNull { it.matches(appId) }
            when {
                running != null -> {
                    enterApp(running, CONNECTION_TYPE_STRONG)
                    callback(CastResult.Success(CastAppConnection(running, wasLaunched = false)))
                }
                result is CastResult.Failure -> callback(result)
                else -> launch(appId, options, callback)
            }
        }
    }

    private fun launch(appId: String, options: CastLaunchOptions, callback: (CastResult<CastAppConnection>) -> Unit) {
        val request = JSONObject().put("type", "LAUNCH").put("appId", appId).put("senderDeviceName", Build.MODEL.orEmpty())
        if (!options.language.isNullOrEmpty()) request.put("language", options.language)
        request.put("supportedAppTypes", JSONArray().put("WEB").apply { if (options.androidReceiverCompatible) put("ANDROID_TV") })
        if (options.credentials != null || options.credentialsType != null) {
            val credentials = JSONObject().putOpt("credentials", options.credentials).putOpt("credentialsType", options.credentialsType)
            request.put("appParams", JSONObject().put("launchCheckerParams", JSONObject().put("credentialsData", credentials)))
        }
        val generation = connectionGeneration
        var pending: PendingLaunch? = null
        // The first of the response, or the app showing up in a status that follows the response
        val finish = { result: CastResult<CastReceiverApp> ->
            if (pending != null) {
                if (pendingLaunch === pending) pendingLaunch = null
                pending = null
                if (generation != connectionGeneration) {
                    callback(CastResult.Failure(CastStatusCodes.CANCELED))
                } else {
                    callback(result.map { app ->
                        enterApp(app, CONNECTION_TYPE_STRONG)
                        CastAppConnection(app, wasLaunched = true)
                    })
                }
            }
        }
        val launch = PendingLaunch(appId) { finish(CastResult.Success(it)) }
        pending = launch
        pendingLaunch = launch
        receiverRequest(request, pool.config.launchTimeoutMs, accept = { response ->
            when (response.string("type")) {
                RECEIVER_STATUS -> {
                    launch.acknowledged = true
                    findLaunchedApp(response, appId) != null
                }
                // The owner of the receiver is asked for permission. There may be no other response if the app is then launched.
                LAUNCH_STATUS -> {
                    launch.acknowledged = true
                    false
                }
                else -> false
            }
        }) { result ->
            finish(result.map { findLaunchedApp(it, appId) ?: return@receiverRequest })
        }
    }

    private fun findLaunchedApp(response: JSONObject, appId: String): CastReceiverApp? {
        val status = parseStatus(response)
        // Some ids launch an app that has another id
        return status.applications.firstOrNull { it.matches(appId) } ?: status.application?.takeIf { !it.isIdleScreen }
    }

    /**
     * Connects to an app that is already running.
     *
     * @param appId     the app, or `null` for any
     * @param sessionId the session of the app, or `null` for any
     */
    fun joinApp(
        appId: String?, sessionId: String?, connectionType: Int = CONNECTION_TYPE_STRONG, callback: (CastResult<CastAppConnection>) -> Unit
    ) = getStatus { result ->
        when (result) {
            is CastResult.Failure -> callback(result)
            is CastResult.Success -> {
                val app = result.value.applications.firstOrNull { app ->
                    (if (appId.isNullOrEmpty()) !app.isIdleScreen else app.matches(appId)) && (sessionId.isNullOrEmpty() || app.sessionId == sessionId)
                }
                if (app != null) {
                    enterApp(app, connectionType)
                    callback(CastResult.Success(CastAppConnection(app, wasLaunched = false)))
                } else {
                    callback(CastResult.Failure(CastStatusCodes.APPLICATION_NOT_FOUND))
                }
            }
        }
    }

    /** @param sessionId the session to stop, by default that of the app this client is connected to or else the one in front */
    fun stopApp(sessionId: String?, callback: (CastResult<Unit>) -> Unit) = CastExecutors.onControl {
        val id = sessionId?.takeIf { it.isNotEmpty() } ?: app?.sessionId ?: status?.application?.sessionId
        if (id == null) {
            callback(CastResult.Failure(CastStatusCodes.INVALID_REQUEST))
            return@onControl
        }
        stoppingSessionId = id
        receiverRequest(JSONObject().put("type", "STOP").put("sessionId", id)) { result ->
            if (stoppingSessionId == id) stoppingSessionId = null
            if (result is CastResult.Success && app?.sessionId == id) exitApp()
            callback(result.map { })
        }
    }

    /** Disconnects from the app, but keeps it running. */
    fun leaveApp(transportId: String? = null, callback: (CastResult<Unit>) -> Unit = {}) = CastExecutors.onControl {
        val app = app
        if (app != null && (transportId == null || transportId == app.transportId)) {
            exitApp()
            callback(CastResult.Success(Unit))
        } else {
            callback(CastResult.Failure(CastStatusCodes.INVALID_REQUEST))
        }
    }

    /** Values that follow each other closely may be skipped. */
    fun setVolume(level: Double) = CastExecutors.onControl { connection?.volume?.setLevel(this, level) }

    fun setMute(muted: Boolean) = CastExecutors.onControl { connection?.volume?.setMuted(this, muted) }

    fun setEqualizer(lowShelf: CastReceiverStatus.EqualizerBand?, highShelf: CastReceiverStatus.EqualizerBand?, callback: (CastResult<Unit>) -> Unit = {}) {
        fun json(band: CastReceiverStatus.EqualizerBand) = JSONObject().put("gain_db", band.gainDb.toDouble()).apply {
            if (band.frequency != -1f) put("frequency", band.frequency.toDouble())
            if (band.quality != -1f) put("quality", band.quality.toDouble())
        }

        val equalizer = JSONObject().putOpt("low_shelf", lowShelf?.let { json(it) }).putOpt("high_shelf", highShelf?.let { json(it) })
        receiverRequest(JSONObject().put("type", "SET_USER_EQ").put("userEq", equalizer)) { result -> callback(result.map { }) }
    }

    /** @param transportId the app to send the message to, by default the one this client is connected to */
    fun sendAppMessage(transportId: String?, namespace: String, message: String, callback: (CastResult<Unit>) -> Unit = {}) =
        sendToApp(transportId, callback) { destinationId -> CastMessage(sourceId, destinationId, namespace, message) }

    fun sendBinaryAppMessage(transportId: String?, namespace: String, message: ByteArray, callback: (CastResult<Unit>) -> Unit = {}) =
        sendToApp(transportId, callback) { destinationId -> CastMessage(sourceId, destinationId, namespace, message) }

    private fun sendToApp(transportId: String?, callback: (CastResult<Unit>) -> Unit, message: (String) -> CastMessage) = CastExecutors.onControl {
        val destinationId = transportId ?: app?.transportId
        val connection = connection
        if (destinationId == null || connection == null) {
            callback(CastResult.Failure(CastStatusCodes.INVALID_REQUEST))
            return@onControl
        }
        connection.connectVirtual(this, destinationId)
        connection.transport.send(message(destinationId)) { status ->
            CastExecutors.onControl {
                callback(if (status == CastStatusCodes.SUCCESS) CastResult.Success(Unit) else CastResult.Failure(status))
            }
        }
    }

    /** The devices of a speaker group. */
    fun getMultizoneStatus(callback: (CastResult<CastMultizoneStatus>) -> Unit) {
        val request = JSONObject().put("type", "GET_STATUS")
        request(CastNamespaces.MULTIZONE, request, accept = { it.string("type") in setOf("MULTIZONE_STATUS", "INVALID_REQUEST") }) { result ->
            callback(result.map { CastMultizoneStatus.parse(it.optJSONObject("status") ?: JSONObject()) })
        }
    }

    class PlaybackDevice(val deviceId: String, val host: String? = null, val port: Int = 0)

    /** Changes what devices the session of this client plays on. */
    fun setPlaybackDevices(devices: List<PlaybackDevice>, sessionName: String? = null, callback: (CastResult<JSONObject>) -> Unit) = CastExecutors.onControl {
        val sessionId = app?.sessionId ?: status?.application?.sessionId
        val deviceList = JSONArray()
        devices.forEach { device ->
            deviceList.put(JSONObject().put("deviceId", device.deviceId).apply {
                if (device.host != null) put("ipAddress", device.host).put("port", device.port)
            })
        }
        val request = JSONObject().put("type", "SET_PLAYBACK_DEVICES").putOpt("sessionId", sessionId).put("deviceList", deviceList)
            .putOpt("sessionName", sessionName)
        request(CastNamespaces.MULTIZONE, request, callback = callback)
    }

    // Requests

    internal fun receiverRequest(
        payload: JSONObject,
        timeoutMs: Long = pool.config.requestTimeoutMs,
        accept: (JSONObject) -> Boolean = { true },
        callback: (CastResult<JSONObject>) -> Unit
    ) = request(CastNamespaces.RECEIVER, payload, timeoutMs, { it.string("type") in ERROR_TYPES || accept(it) }, callback)

    private fun request(
        namespace: String,
        payload: JSONObject,
        timeoutMs: Long = pool.config.requestTimeoutMs,
        accept: (JSONObject) -> Boolean = { true },
        callback: (CastResult<JSONObject>) -> Unit
    ) = CastExecutors.runOnControl {
        // Must be sent before anything that was asked for later happens. For example, an app is stopped right before disconnecting.
        val connection = connection
        if (connection == null) {
            CastExecutors.onControl { callback(CastResult.Failure(CastStatusCodes.NETWORK_ERROR)) }
            return@runOnControl
        }
        val generation = connectionGeneration
        connection.connectVirtual(this, CastV2Transport.PLATFORM_RECEIVER)
        connection.transport.request(
            sourceId, CastV2Transport.PLATFORM_RECEIVER, namespace, payload, timeoutMs = timeoutMs, accept = accept
        ) { result ->
            CastExecutors.onControl {
                if (generation != connectionGeneration) {
                    callback(CastResult.Failure(CastStatusCodes.CANCELED))
                    return@onControl
                }
                val error = (result as? CastResult.Success)?.let { errorOf(namespace, it.value) }
                callback(if (error != null) CastResult.Failure(error) else result)
            }
        }
    }

    // State

    private fun enterApp(app: CastReceiverApp, connectionType: Int) {
        val connection = connection ?: return
        val previous = this.app
        if (previous != null && previous.transportId != app.transportId) connection.closeVirtual(this, previous.transportId)
        setApp(app)
        connection.connectVirtual(this, app.transportId, connectionType)
        connection.publish()
    }

    private fun exitApp() {
        val app = app ?: return
        setApp(null)
        connection?.closeVirtual(this, app.transportId)
        connection?.publish()
    }

    private fun setApp(app: CastReceiverApp?) {
        this.app = app
        currentApp = app
    }

    private fun reset() {
        connection = null
        connectionGeneration++
        isConnected = false
        wasConnected = false
        stoppingSessionId = null
        pendingLaunch = null
        destinations.clear()
        setApp(null)
    }

    // Called by CastDeviceConnection

    internal fun handleConnected() {
        val reconnected = wasConnected
        wasConnected = true
        isConnected = true
        listener.onConnected(reconnected)
    }

    internal fun handleConnectionFailed(statusCode: Int) {
        reset()
        listener.onConnectionFailed(statusCode)
    }

    internal fun handleSuspended(reason: Int) {
        isConnected = false
        stoppingSessionId = null
        if (!rejoinApp) exitApp()
        if (wasConnected) listener.onSuspended(reason)
    }

    internal fun handleDisconnected(reason: Int) {
        val connected = wasConnected
        reset()
        if (connected) listener.onDisconnected(reason) else listener.onConnectionFailed(reason)
    }

    internal fun handleStatus(status: CastReceiverStatus) {
        pendingLaunch?.let { launch ->
            if (launch.acknowledged) status.applications.firstOrNull { it.matches(launch.appId) }?.let { launch.complete(it) }
        }
        val current = app
        if (current != null) {
            val running = status.applications.firstOrNull { it.sessionId == current.sessionId }
            when {
                running != null -> setApp(running)
                stoppingSessionId != current.sessionId -> {
                    exitApp()
                    listener.onAppDisconnected(if (pendingLaunch != null) CastStatusCodes.APPLICATION_NOT_RUNNING else APP_ENDED)
                }
            }
        }
        listener.onReceiverStatus(status)
    }

    /** The app may still run when it closes the connection, a later message then opens it again. */
    internal fun handleVirtualConnectionClosed(destinationId: String) {
        if (destinationId != app?.transportId) return
        listener.onAppConnectionClosed()
        getStatus { }
    }

    internal fun handleMessage(message: CastMessage) {
        if (message.payloadUtf8 != null) {
            listener.onTextMessage(message.namespace, message.payloadUtf8)
        } else if (message.payloadBinary != null) {
            listener.onBinaryMessage(message.namespace, message.payloadBinary)
        }
    }

    companion object {
        const val CONNECTION_TYPE_STRONG = 0

        /** The app ended on its own, or was ended by someone else. */
        const val APP_ENDED = 2055

        private const val PROTOCOL_VERSION = 3

        private const val RECEIVER_STATUS = "RECEIVER_STATUS"
        private const val LAUNCH_ERROR = "LAUNCH_ERROR"
        private const val LAUNCH_STATUS = "LAUNCH_STATUS"
        private const val INVALID_REQUEST = "INVALID_REQUEST"
        private val ERROR_TYPES = setOf(LAUNCH_ERROR, INVALID_REQUEST)

        internal fun appAvailabilityRequest(appIds: Collection<String>): JSONObject =
            JSONObject().put("type", "GET_APP_AVAILABILITY").put("appId", JSONArray(appIds.toList()))

        internal fun parseAppAvailability(response: JSONObject): Map<String, Boolean> {
            val availability = response.optJSONObject("availability") ?: return emptyMap()
            return availability.keys().asSequence().associateWith { availability.optString(it) == "APP_AVAILABLE" }
        }

        internal fun parseStatus(response: JSONObject): CastReceiverStatus = CastReceiverStatus.parse(response.optJSONObject("status") ?: JSONObject())

        private fun errorOf(namespace: String, response: JSONObject): Int? = when (response.string("type")) {
            LAUNCH_ERROR -> when (response.string("extendedError")) {
                "USER_NOT_ALLOWED" -> 2019
                "USER_TIMEOUT" -> 2020
                "USER_NOTIFICATIONS_DISABLED" -> 2021
                "USER_PROFILE_DISABLED" -> 2022
                else -> when (response.string("reason")) {
                    "NOT_FOUND" -> CastStatusCodes.APPLICATION_NOT_FOUND
                    "BAD_PARAMETER" -> 2471
                    "CANCELLED" -> 2472
                    "CAST_INIT_TIMEOUT" -> 2473
                    "NOT_ALLOWED" -> 2474
                    "SYSTEM_ERROR" -> 2475
                    "MULTICHANNEL_NOT_CONNECTED" -> 2478
                    else -> 2476
                }
            }

            INVALID_REQUEST -> if (namespace == CastNamespaces.MULTIZONE) {
                when (response.string("reason")) {
                    "INVALID_COMMAND" -> 2351
                    "INVALID_PARAMS" -> 2352
                    "NOT_LEADER" -> 2353
                    "NOT_LAUNCHED" -> 2354
                    "NOT_GROUP" -> 2355
                    else -> 2356
                }
            } else {
                when (response.string("reason")) {
                    "INVALID_COMMAND", "INVALID_PARAMS", "DUPLICATE_REQUEST_ID", "INVALID_SESSION_ID" -> CastStatusCodes.INVALID_REQUEST
                    else -> CastStatusCodes.UNKNOWN_ERROR
                }
            }

            else -> null
        }

        /** What is sent to open a virtual connection. */
        internal fun connectPayload(packageName: String, connectionType: Int?): String {
            val version = Constants.GMS_VERSION_CODE.toString()
            val release = Build.VERSION.RELEASE.orEmpty()
            return JSONObject()
                .put("type", "CONNECT")
                .put("origin", JSONObject().put("package", packageName))
                .put("userAgent", "Android CastSDK,$version,${Build.MODEL},${Build.PRODUCT},$release")
                .put(
                    "senderInfo", JSONObject()
                        .put("sdkType", 1)
                        .put("version", version)
                        .put("platform", 1)
                        .put("systemVersion", release)
                        .put("model", Build.MODEL.orEmpty())
                        .put("connectionType", 1)
                )
                .put("multiplexed", false)
                .put("protocolVersion", PROTOCOL_VERSION)
                .apply { if (connectionType != null) put("connType", connectionType) }
                .toString()
        }
    }
}

internal inline fun <T, R> CastResult<T>.map(transform: (T) -> R): CastResult<R> = when (this) {
    is CastResult.Success -> CastResult.Success(transform(value))
    is CastResult.Failure -> this
}
