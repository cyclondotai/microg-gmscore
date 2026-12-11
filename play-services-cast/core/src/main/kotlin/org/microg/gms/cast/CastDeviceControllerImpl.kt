/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast

import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import android.os.RemoteException
import android.util.Log
import com.google.android.gms.cast.ApplicationMetadata
import com.google.android.gms.cast.ApplicationStatus
import com.google.android.gms.cast.CastDevice
import com.google.android.gms.cast.CastDeviceStatus
import com.google.android.gms.cast.CastStatusCodes
import com.google.android.gms.cast.EqualizerBandSettings
import com.google.android.gms.cast.EqualizerSettings
import com.google.android.gms.cast.JoinOptions
import com.google.android.gms.cast.LaunchOptions
import com.google.android.gms.cast.internal.IBundleCallback
import com.google.android.gms.cast.internal.ICastDeviceController
import com.google.android.gms.cast.internal.ICastDeviceControllerListener
import com.google.android.gms.common.api.ApiMetadata
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.internal.BinderWrapper
import org.microg.gms.cast.protocol.CastAppConnection
import org.microg.gms.cast.protocol.CastConnectionPool
import org.microg.gms.cast.protocol.CastDeviceClient
import org.microg.gms.cast.protocol.CastDeviceKey
import org.microg.gms.cast.protocol.CastExecutors
import org.microg.gms.cast.protocol.CastLaunchOptions
import org.microg.gms.cast.protocol.CastNamespaces
import org.microg.gms.cast.protocol.CastReceiverApp
import org.microg.gms.cast.protocol.CastReceiverStatus
import org.microg.gms.cast.protocol.CastResult

private const val TAG = "GmsCastDeviceController"

/** What to pass to a callback of a client that sent [metadata] with its call. Clients that did not send any don't expect any. */
internal fun replyMetadata(metadata: ApiMetadata?): ApiMetadata = if (metadata == null || metadata.skip) ApiMetadata.SKIP else ApiMetadata.DEFAULT

/**
 * Controls a receiver for an app.
 *
 * There are two kinds of clients:
 * - Those that use `GoogleApiClient` supply their listener when they bind. They are connected from the start.
 * - Others (`Cast.API_CXLESS`) register a listener and then call [connect].
 *
 * Both expect GMS to rejoin their last application transport automatically after a dropped connection reconnects.
 *
 * @param binder of the client. The connection is closed when it dies.
 */
class CastDeviceControllerImpl(
    private val packageName: String,
    extras: Bundle?,
    private val binder: IBinder?,
    pool: CastConnectionPool
) : ICastDeviceController.Stub(), CastDeviceClient.Listener {
    private val device: CastDevice?
    private val client: CastDeviceClient?
    private val isConnectedByBinding: Boolean
    private val deathRecipient = IBinder.DeathRecipient {
        Log.d(TAG, "$packageName died")
        dispose()
    }

    // All below is only used on CastExecutors.control
    private var listener: ICastDeviceControllerListener? = null
    private val namespaces = HashSet<String>()
    private var isDisposed = false
    private var lastDeviceStatus: CastDeviceStatus? = null
    private var lastApplicationStatus: String? = null

    init {
        extras?.classLoader = CastDevice::class.java.classLoader
        val listenerBinder = extras?.let { getListener(it) }
        isConnectedByBinding = listenerBinder != null
        device = extras?.let { CastDevice.getFromBundle(it) }
        client = device?.let { device ->
            val key = CastDeviceKey(device.deviceId.orEmpty(), device.address.orEmpty(), device.servicePort)
            pool.newClient(key, packageName, this, rejoinApp = true)
        }
        binder?.let { link(it) }
        if (listenerBinder != null) {
            setListener(ICastDeviceControllerListener.Stub.asInterface(listenerBinder))
            CastExecutors.onControl { connectClient() }
        }
    }

    @Suppress("DEPRECATION")
    private fun getListener(extras: Bundle): IBinder? = (extras.get(EXTRA_LISTENER) as? BinderWrapper)?.binder

    /** Disconnects and stops using the client. */
    fun dispose() = CastExecutors.onControl {
        if (!isDisposed) {
            isDisposed = true
            binder?.let { unlink(it) }
            releaseListener()
            client?.disconnect()
        }
    }

    // Connection

    override fun connect(metadata: ApiMetadata?) {
        Log.d(TAG, "connect: $packageName to $device")
        CastExecutors.onControl { connectClient() }
    }

    private fun connectClient() {
        if (isDisposed) return
        if (client == null) {
            Log.w(TAG, "$packageName did not say what device to connect to")
            onConnectionFailed(CommonStatusCodes.DEVELOPER_ERROR)
        } else {
            client.connect()
        }
    }

    override fun disconnect(metadata: ApiMetadata?) {
        Log.d(TAG, "disconnect: $packageName from $device")
        CastExecutors.onControl {
            client?.disconnect()
            releaseListener()
            forgetStatus()
        }
    }

    override fun registerListener(listener: ICastDeviceControllerListener?, metadata: ApiMetadata?) = CastExecutors.onControl {
        releaseListener()
        if (!isDisposed && listener != null) setListener(listener)
    }

    override fun unregisterListener(metadata: ApiMetadata?) = CastExecutors.onControl { releaseListener() }

    private fun setListener(listener: ICastDeviceControllerListener) {
        this.listener = listener
        link(listener.asBinder())
    }

    private fun releaseListener() {
        listener?.let { unlink(it.asBinder()) }
        listener = null
    }

    private fun link(binder: IBinder) {
        try {
            binder.linkToDeath(deathRecipient, 0)
        } catch (e: RemoteException) {
            // Died already
            dispose()
        }
    }

    private fun unlink(binder: IBinder) {
        try {
            binder.unlinkToDeath(deathRecipient, 0)
        } catch (e: NoSuchElementException) {
            // Was not linked
        }
    }

    // Apps

    override fun launchApplicationLegacy(applicationId: String?, relaunchIfRunning: Boolean, metadata: ApiMetadata?) =
        launch(applicationId, CastLaunchOptions(relaunchIfRunning = relaunchIfRunning))

    override fun launchApplication(applicationId: String?, options: LaunchOptions?, metadata: ApiMetadata?) = launch(
        applicationId, CastLaunchOptions(
            relaunchIfRunning = options?.relaunchIfRunning ?: false,
            language = options?.language,
            androidReceiverCompatible = options?.androidReceiverCompatible ?: false,
            credentials = options?.credentialsData?.credentials,
            credentialsType = options?.credentialsData?.credentialsType
        )
    )

    private fun launch(applicationId: String?, options: CastLaunchOptions) {
        Log.d(TAG, "launchApplication: $applicationId by $packageName")
        withClient({ onApplicationConnectionFailure(it) }) { client ->
            if (applicationId.isNullOrEmpty()) {
                notifyListener { onApplicationConnectionFailure(MISSING_APPLICATION_ID) }
            } else {
                client.launchApp(applicationId, options) { onApplicationConnection(it) }
            }
        }
    }

    override fun joinApplicationLegacy(applicationId: String?, sessionId: String?, metadata: ApiMetadata?) = joinApplication(applicationId, sessionId, null, metadata)

    override fun joinApplication(applicationId: String?, sessionId: String?, options: JoinOptions?, metadata: ApiMetadata?) {
        Log.d(TAG, "joinApplication: $applicationId by $packageName")
        withClient({ onApplicationConnectionFailure(it) }) { client ->
            client.joinApp(applicationId, sessionId, options?.connectionType ?: JoinOptions.CONNECTION_TYPE_STRONG) { onApplicationConnection(it) }
        }
    }

    private fun onApplicationConnection(result: CastResult<CastAppConnection>) = when (result) {
        is CastResult.Success -> {
            val app = result.value.app
            notifyListener { onApplicationConnectionSuccess(app.toMetadata(), app.statusText.orEmpty(), app.sessionId, result.value.wasLaunched) }
        }

        is CastResult.Failure -> notifyListener { onApplicationConnectionFailure(result.statusCode) }
    }

    override fun leaveApplication(metadata: ApiMetadata?) = withClient({ onApplicationDisconnectFailed(it) }) { client ->
        client.leaveApp { result ->
            notifyListener {
                when (result) {
                    is CastResult.Success -> onApplicationDisconnected(CastStatusCodes.SUCCESS)
                    is CastResult.Failure -> onApplicationDisconnectFailed(result.statusCode)
                }
            }
        }
    }

    override fun stopApplication(sessionId: String?, metadata: ApiMetadata?) = withClient({ onStopApplicationFailed(it) }) { client ->
        client.stopApp(sessionId) { result ->
            notifyListener {
                when (result) {
                    is CastResult.Success -> onApplicationDisconnected(CastStatusCodes.SUCCESS)
                    is CastResult.Failure -> onStopApplicationFailed(result.statusCode)
                }
            }
        }
    }

    // Messages

    override fun registerNamespace(namespace: String?, metadata: ApiMetadata?) = CastExecutors.onControl {
        if (namespace != null && CastNamespaces.isUsableByApps(namespace)) namespaces.add(namespace)
    }

    override fun unregisterNamespace(namespace: String?, metadata: ApiMetadata?) = CastExecutors.onControl { namespaces.remove(namespace) }

    override fun sendMessage(namespace: String?, message: String?, requestId: Long, metadata: ApiMetadata?) =
        send(namespace, message, requestId) { ns, payload, callback -> sendAppMessage(null, ns, payload, callback) }

    override fun sendBinaryMessage(namespace: String?, message: ByteArray?, requestId: Long, metadata: ApiMetadata?) =
        send(namespace, message, requestId) { ns, payload, callback -> sendBinaryAppMessage(null, ns, payload, callback) }

    override fun sendMessageToTransport(namespace: String?, message: String?, requestId: Long, transportId: String?, metadata: ApiMetadata?) =
        send(namespace, message, requestId) { ns, payload, callback -> sendAppMessage(transportId?.takeIf { it.isNotEmpty() }, ns, payload, callback) }

    private fun <T : Any> send(namespace: String?, message: T?, requestId: Long, send: CastDeviceClient.(String, T, (CastResult<Unit>) -> Unit) -> Unit) =
        withClient({ onSendMessageFailure(namespace, requestId, it) }) { client ->
            if (namespace == null || message == null || !CastNamespaces.isUsableByApps(namespace)) {
                notifyListener { onSendMessageFailure(namespace, requestId, CastStatusCodes.INVALID_REQUEST) }
            } else {
                client.send(namespace, message) { result ->
                    notifyListener {
                        when (result) {
                            is CastResult.Success -> onSendMessageSuccess(namespace, requestId)
                            is CastResult.Failure -> onSendMessageFailure(namespace, requestId, result.statusCode)
                        }
                    }
                }
            }
        }

    // Device

    override fun requestStatus(metadata: ApiMetadata?) = withClient { client ->
        // Report it even if it is still the same
        forgetStatus()
        client.getStatus { }
    }

    override fun setVolume(volume: Double, originalVolume: Double, originalMute: Boolean, metadata: ApiMetadata?) = withClient { it.setVolume(volume) }

    override fun setMute(mute: Boolean, originalVolume: Double, originalMute: Boolean, metadata: ApiMetadata?) = withClient { it.setMute(mute) }

    override fun setEqualizerSettings(settings: EqualizerSettings?, metadata: ApiMetadata?) = withClient { client ->
        if (settings != null) client.setEqualizer(settings.lowShelf?.toBand(), settings.highShelf?.toBand())
    }

    override fun getBundle(callback: IBundleCallback?, keys: Array<out String>?, metadata: ApiMetadata?) {
        // The one thing that can be asked for is the name of a multizone playback session
        try {
            callback?.onBundle(Bundle(), replyMetadata(metadata))
        } catch (e: RemoteException) {
            Log.w(TAG, e)
        }
    }

    // CastDeviceClient.Listener

    override fun onConnected(reconnected: Boolean) = notifyListener { onConnectedWithResult(CastStatusCodes.SUCCESS) }

    override fun onConnectionFailed(statusCode: Int) {
        Log.d(TAG, "Could not connect $packageName to $device: $statusCode")
        notifyListener {
            onConnectedWithResult(statusCode)
            // Clients that connect by binding consider themselves connected
            if (isConnectedByBinding) onDisconnected(statusCode)
        }
    }

    override fun onSuspended(reason: Int) {
        Log.d(TAG, "Lost connection of $packageName to $device: $reason")
        forgetStatus()
        notifyListener { onConnectionSuspended(reason) }
    }

    override fun onDisconnected(reason: Int) {
        forgetStatus()
        notifyListener { onDisconnected(reason) }
    }

    override fun onReceiverStatus(status: CastReceiverStatus) {
        val app = status.application
        val applicationStatus = app?.statusText
        if (applicationStatus != lastApplicationStatus) {
            lastApplicationStatus = applicationStatus
            notifyListener { onApplicationStatusChanged(ApplicationStatus(applicationStatus.orEmpty())) }
        }
        val deviceStatus = CastDeviceStatus(
            status.volumeLevel ?: Double.NaN,
            status.isMuted ?: false,
            status.isActiveInput.toState(),
            app?.toMetadata(),
            status.isStandBy.toState(),
            if (status.lowShelf != null || status.highShelf != null) EqualizerSettings(status.lowShelf?.toSettings(), status.highShelf?.toSettings()) else null,
            status.volumeStepInterval ?: Double.NaN
        )
        if (deviceStatus != lastDeviceStatus) {
            lastDeviceStatus = deviceStatus
            notifyListener { onDeviceStatusChanged(deviceStatus) }
        }
    }

    override fun onAppDisconnected(reason: Int) = notifyListener { onApplicationDisconnected(reason) }

    override fun onTextMessage(namespace: String, message: String) {
        if (namespace in namespaces) notifyListener { onTextMessageReceived(namespace, message) }
    }

    override fun onBinaryMessage(namespace: String, message: ByteArray) {
        if (namespace in namespaces) notifyListener { onBinaryMessageReceived(namespace, message) }
    }

    private fun forgetStatus() {
        lastDeviceStatus = null
        lastApplicationStatus = null
    }

    /** @param onMissing how to tell the listener that there is no client, given the status code */
    private fun withClient(onMissing: ICastDeviceControllerListener.(Int) -> Unit = {}, block: (CastDeviceClient) -> Unit) = CastExecutors.onControl {
        if (client != null && !isDisposed) block(client) else notifyListener { onMissing(CommonStatusCodes.DEVELOPER_ERROR) }
    }

    private fun notifyListener(block: ICastDeviceControllerListener.() -> Unit) {
        try {
            listener?.block()
        } catch (e: RemoteException) {
            Log.w(TAG, "Could not notify $packageName", e)
        }
    }

    companion object {
        private const val EXTRA_LISTENER = "listener"

        /** A launch without saying what to launch. */
        private const val MISSING_APPLICATION_ID = 2470

        private const val PLATFORM_ANDROID = 1
        private const val DEFAULT_APP_TYPE = "WEB"

        private fun Boolean?.toState(): Int = when (this) {
            null -> -1
            false -> 0
            true -> 1
        }

        private fun EqualizerBandSettings.toBand() = CastReceiverStatus.EqualizerBand(frequency, qualityFactor, gainDb)

        private fun CastReceiverStatus.EqualizerBand.toSettings() = EqualizerBandSettings(frequency, quality, gainDb)

        internal fun CastReceiverApp.toMetadata(): ApplicationMetadata {
            val app = this
            val senderApp = senderApps.firstOrNull { it.platform == PLATFORM_ANDROID }
            return ApplicationMetadata().apply {
                applicationId = app.publicAppId
                name = app.displayName
                images = ArrayList()
                namespaces = ArrayList(app.namespaces)
                senderAppIdentifier = senderApp?.packageName
                senderAppLaunchUri = senderApp?.url?.let { Uri.parse(it) }
                iconUrl = app.iconUrl
                applicationType = if (app.universalAppId != null) app.appType ?: DEFAULT_APP_TYPE else null
                senderConnected = app.senderConnected
                launchedFromCloud = app.launchedFromCloud
            }
        }
    }
}
