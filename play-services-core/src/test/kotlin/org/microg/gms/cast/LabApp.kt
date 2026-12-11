/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast

import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.IInterface
import android.os.Looper
import android.os.Parcel
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.ApplicationMetadata
import com.google.android.gms.cast.ApplicationStatus
import com.google.android.gms.cast.CastDevice
import com.google.android.gms.cast.CastDeviceStatus
import com.google.android.gms.cast.JoinOptions
import com.google.android.gms.cast.LaunchOptions
import com.google.android.gms.cast.framework.CastOptions
import com.google.android.gms.cast.framework.CastState
import com.google.android.gms.cast.framework.ICastConnectionController
import com.google.android.gms.cast.framework.ICastContext
import com.google.android.gms.cast.framework.ICastSession
import com.google.android.gms.cast.framework.ICastStateListener
import com.google.android.gms.cast.framework.ISession
import com.google.android.gms.cast.framework.ISessionManagerListener
import com.google.android.gms.cast.framework.ISessionProvider
import com.google.android.gms.cast.framework.ISessionProxy
import com.google.android.gms.cast.framework.internal.CastDynamiteModuleImpl
import com.google.android.gms.cast.framework.internal.ICastDynamiteModule
import com.google.android.gms.cast.framework.internal.IMediaRouter
import com.google.android.gms.cast.framework.internal.IMediaRouterCallback
import com.google.android.gms.cast.internal.ICastDeviceController
import com.google.android.gms.cast.internal.ICastDeviceControllerListener
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.api.ApiMetadata
import com.google.android.gms.common.internal.ConnectionInfo
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.internal.IGmsCallbacks
import com.google.android.gms.common.internal.IGmsServiceBroker
import com.google.android.gms.common.internal.safeparcel.SafeParcelWriter
import com.google.android.gms.dynamic.IObjectWrapper
import com.google.android.gms.dynamic.ObjectWrapper
import org.json.JSONObject
import org.microg.gms.cast.protocol.CastNamespaces
import org.robolectric.RuntimeEnvironment
import java.util.concurrent.CopyOnWriteArrayList

/** What the other side of [binder] gets to see if it is in another process. */
private inline fun <T : IInterface> T.remote(asInterface: (IBinder) -> T): T = asInterface(RemoteBinder(asBinder()))

/** Binds to a service of GMS like apps do, where everything is done through parcels. */
internal class LabConnection(gms: IBinder, serviceId: Int, packageName: String, extras: Bundle = Bundle()) {
    var statusCode: Int? = null
        private set
    var info: ConnectionInfo? = null
        private set
    private var service: IBinder? = null

    /** The other side of the service. */
    val binder: IBinder
        get() = RemoteBinder(service!!)

    private val callbacks = object : IGmsCallbacks.Stub() {
        override fun onPostInitComplete(statusCode: Int, binder: IBinder?, params: Bundle?) {
            this@LabConnection.statusCode = statusCode
            service = binder
        }

        override fun onAccountValidationComplete(statusCode: Int, params: Bundle?) = throw AssertionError()

        override fun onPostInitCompleteWithConnectionInfo(statusCode: Int, binder: IBinder?, info: ConnectionInfo?) {
            onPostInitComplete(statusCode, binder, null)
            this@LabConnection.info = info
        }
    }
    private val remoteCallbacks = RemoteBinder(callbacks)

    init {
        val broker = IGmsServiceBroker.Stub.asInterface(RemoteBinder(gms))
        broker.getService(IGmsCallbacks.Stub.asInterface(remoteCallbacks), GetServiceRequest(serviceId).apply {
            this.packageName = packageName
            this.extras = extras
        })
    }

    /** The process of the app ends. */
    fun die() = remoteCallbacks.die()
}

/**
 * The connection of an app to a receiver, as `Cast.getClient()` has it.
 *
 * @param metadata what to send along with every call: nothing for apps with an old Cast SDK
 */
internal open class LabClient(gms: LabGms, device: CastDevice, packageName: String, private val metadata: ApiMetadata? = null) {
    private val handler = Handler(Looper.getMainLooper())
    private val connection = LabConnection(gms.controllerService, 10, packageName, Bundle().apply { device.putInBundle(this) })
    val controller: ICastDeviceController = ICastDeviceController.Stub.asInterface(connection.binder)

    val events = CopyOnWriteArrayList<String>()
    val messages = CopyOnWriteArrayList<String>()
    val statuses = CopyOnWriteArrayList<CastDeviceStatus>()

    /** What was sent successfully. */
    val sent = CopyOnWriteArrayList<Long>()
    var sessionId: String? = null
        private set
    var appMetadata: ApplicationMetadata? = null
        private set
    private var isOpen = true

    private val listener = object : ICastDeviceControllerListener.Stub() {
        override fun onConnectedWithResult(statusCode: Int) = post("connected $statusCode") { onConnected(statusCode) }
        override fun onDisconnected(reason: Int) = post("disconnected $reason") { this@LabClient.onDisconnected(reason) }
        override fun onConnectionSuspended(reason: Int) = post("suspended $reason") { onSuspended(reason) }

        override fun onApplicationConnectionSuccess(metadata: ApplicationMetadata, status: String?, sessionId: String?, wasLaunched: Boolean) =
            post("app connected $wasLaunched") {
                this@LabClient.sessionId = sessionId
                appMetadata = metadata
                onAppConnected(metadata, status, sessionId, wasLaunched)
            }

        override fun onApplicationConnectionFailure(statusCode: Int) = post("app failed $statusCode") { onAppFailed(statusCode) }
        override fun onApplicationDisconnected(statusCode: Int) = post("app disconnected $statusCode") { onAppDisconnected(statusCode) }
        override fun onApplicationDisconnectFailed(statusCode: Int) = post("leave failed $statusCode")
        override fun onStopApplicationFailed(statusCode: Int) = post("stop failed $statusCode")
        override fun onStatusReceived(status: String?, volume: Double, mute: Boolean) = post("status received")
        override fun onTextMessageReceived(namespace: String, message: String) = post { onMessage(namespace, message) }
        override fun onBinaryMessageReceived(namespace: String, data: ByteArray) = post { onMessage(namespace, data.toList().toString()) }
        override fun onSendMessageSuccess(response: String?, requestId: Long) = post { sent.add(requestId) }
        override fun onSendMessageFailure(response: String?, requestId: Long, statusCode: Int) = post("send failed $requestId $statusCode")
        override fun onApplicationStatusChanged(status: ApplicationStatus) = post("app status ${status.applicationStatus}")
        override fun onDeviceStatusChanged(status: CastDeviceStatus) = post { statuses.add(status) }
    }

    private fun post(event: String? = null, block: () -> Unit = {}) {
        handler.post {
            if (event != null) events.add(event)
            block()
        }
    }

    fun connect() {
        controller.registerListener(listener.remote(ICastDeviceControllerListener.Stub::asInterface), metadata)
        controller.connect(metadata)
    }

    fun launch(options: LaunchOptions = LaunchOptions()) = controller.launchApplication(LAB_APP, options, metadata)
    fun join(sessionId: String?) = controller.joinApplication(LAB_APP, sessionId, JoinOptions(), metadata)
    fun stop(sessionId: String?) = controller.stopApplication(sessionId, metadata)
    fun registerNamespace(namespace: String) = controller.registerNamespace(namespace, metadata)
    fun unregisterNamespace(namespace: String) = controller.unregisterNamespace(namespace, metadata)
    fun send(namespace: String, message: String, requestId: Long) = controller.sendMessage(namespace, message, requestId, metadata)
    fun send(namespace: String, message: ByteArray, requestId: Long) = controller.sendBinaryMessage(namespace, message, requestId, metadata)
    fun setVolume(volume: Double) = statuses.last().let { controller.setVolume(volume, it.volume, it.isMute, metadata) }
    fun setMute(mute: Boolean) = statuses.last().let { controller.setMute(mute, it.volume, it.isMute, metadata) }

    fun disconnect() {
        isOpen = false
        controller.unregisterListener(metadata)
        controller.disconnect(metadata)
    }

    fun die() {
        isOpen = false
        connection.die()
    }

    open fun onConnected(statusCode: Int) {}
    open fun onDisconnected(reason: Int) {}
    open fun onSuspended(reason: Int) {}
    open fun onAppConnected(metadata: ApplicationMetadata, status: String?, sessionId: String?, wasLaunched: Boolean) {}
    open fun onAppFailed(statusCode: Int) {}
    open fun onAppDisconnected(statusCode: Int) {}
    open fun onMessage(namespace: String, message: String) {
        messages.add("${namespace.substringAfterLast('.')} $message")
    }
}

/**
 * An app that uses the Cast SDK, with a real `MediaRouter`. What the SDK itself has to do is done here, the rest by the module that it
 * loads from GMS and by the services of GMS. There can only be one at a time, as apps that are in the same process share their
 * `MediaRouter`.
 *
 * @param metadata       see [LabClient]
 * @param tellsChanges   whether the SDK tells the module about routes that change without being selected. Since 23 it does not.
 * @param stopsRoute     whether leaving a route always looks as if it was stopped, as it does for apps that use `MediaRouter2`
 * @param isActivelyScanning whether the app has a dialog to choose a route, otherwise there is only a button
 */
internal class LabApp(
    private val gms: LabGms,
    private val metadata: ApiMetadata? = null,
    tellsChanges: Boolean = true,
    stopsRoute: Boolean = false,
    isActivelyScanning: Boolean = true
) {
    private val context = RuntimeEnvironment.getApplication()
    val router: MediaRouter = MediaRouter.getInstance(context)
    private val module: ICastDynamiteModule = CastDynamiteModuleImpl().remote(ICastDynamiteModule.Stub::asInterface)
    private val options = castOptions()

    /** Those of an `ISessionManagerListener`. */
    val events = CopyOnWriteArrayList<String>()
    val castStates = CopyOnWriteArrayList<String>()
    val sessions = CopyOnWriteArrayList<Session>()
    private var requestId = 0L

    private val sessionManagerListener = object : ISessionManagerListener.Stub() {
        override fun getWrappedThis(): IObjectWrapper = ObjectWrapper.wrap(this@LabApp)
        override fun onSessionStarting(session: IObjectWrapper) = event("starting")
        override fun onSessionStarted(session: IObjectWrapper, sessionId: String?) = event("started")
        override fun onSessionStartFailed(session: IObjectWrapper, error: Int) = event("start failed $error")
        override fun onSessionEnding(session: IObjectWrapper) = event("ending")
        override fun onSessionEnded(session: IObjectWrapper, error: Int) = event("ended $error")
        override fun onSessionResuming(session: IObjectWrapper, sessionId: String?) = event("resuming")
        override fun onSessionResumed(session: IObjectWrapper, wasSuspended: Boolean) = event("resumed $wasSuspended")
        override fun onSessionResumeFailed(session: IObjectWrapper, error: Int) = event("resume failed $error")
        override fun onSessionSuspended(session: IObjectWrapper, reason: Int) = event("suspended $reason")
        override fun getSupportedVersion(): Int = SDK_VERSION

        private fun event(event: String) {
            events.add(event)
        }
    }

    private val castStateListener = object : ICastStateListener.Stub() {
        override fun getWrappedThis(): IObjectWrapper = ObjectWrapper.wrap(this@LabApp)
        override fun getSupportedVersion(): Int = SDK_VERSION

        override fun onCastStateChanged(newState: Int) {
            castStates.add(CastState.toString(newState))
        }
    }

    private val sessionProvider = object : ISessionProvider.Stub() {
        override fun getSession(sessionId: String?): IObjectWrapper = Session(sessionId).also { sessions.add(it) }.session.wrappedObject
        override fun isSessionRecoverable(): Boolean = options.resumeSavedSession
        override fun getCategory(): String = CATEGORY
        override fun getSupportedVersion(): Int = SDK_VERSION
    }

    private val mediaRouter = Router(tellsChanges, stopsRoute)
    private val castContext: ICastContext = module.newCastContextImpl(
        ObjectWrapper.wrap(context), options, mediaRouter.remote(IMediaRouter.Stub::asInterface), mapOf(CATEGORY to RemoteBinder(sessionProvider))
    ).remote(ICastContext.Stub::asInterface)
    val sessionManager = castContext.sessionManagerImpl!!

    /** Only tells that there is a button that wants to know whether there are any routes. */
    private val buttonCallback = object : MediaRouter.Callback() {}

    init {
        sessionManager.addSessionManagerListener(sessionManagerListener)
        sessionManager.addCastStateListener(castStateListener)
        router.addCallback(
            selector, buttonCallback,
            MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY or (if (isActivelyScanning) MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN else 0)
        )
    }

    val selector: MediaRouteSelector
        get() = MediaRouteSelector.fromBundle(castContext.mergedSelectorAsBundle)!!
    val castState: String
        get() = CastState.toString(sessionManager.castState)
    val session: Session?
        get() = ObjectWrapper.unwrap(sessionManager.wrappedCurrentSession) as Session?
    val isConnected: Boolean
        get() = session?.session?.isConnected == true

    /** What the app would offer. */
    val routeNames: List<String>
        get() = router.routes.filter { it.matchesSelector(selector) && !it.isDefault }.map { it.name }.sorted()

    fun route(name: String): MediaRouter.RouteInfo? = router.routes.firstOrNull { it.name == name }

    fun select(name: String) = router.selectRoute(route(name)!!)

    fun end(stopCasting: Boolean) = sessionManager.endCurrentSession(true, stopCasting)

    /** The process of the app ends. Only its preferences remain. */
    fun die() {
        sessions.forEach { it.client?.die() }
        gms.routerDies()
        close()
    }

    fun close() {
        castContext.destroy()
        MediaRouter.resetGlobalRouter()
    }

    /** What `CastSession` of the Cast SDK does. */
    inner class Session(sessionId: String?) {
        var client: LabClient? = null
            private set
        val messages = CopyOnWriteArrayList<String>()

        /** As it was reported last. */
        var media: JSONObject? = null
            private set

        private val proxy = object : ISessionProxy.Stub() {
            override fun getWrappedSession(): IObjectWrapper = ObjectWrapper.wrap(this@Session)
            override fun onStarting(routeInfoExtra: Bundle?) {}
            override fun onResuming(routeInfoExtra: Bundle?) {}
            override fun onRouteInfoUpdated(routeInfoExtra: Bundle?) {}

            override fun start(extras: Bundle?) {
                if (!connect(extras)) session.notifyFailedToStartSession(2151)
            }

            override fun resume(extras: Bundle?) {
                if (!connect(extras)) session.notifyFailedToResumeSession(2153)
            }

            override fun end(stopCasting: Boolean) {
                castSession.disconnectFromDevice(stopCasting, 0)
                session.notifySessionEnded(0)
            }

            override fun getSessionRemainingTimeMs(): Long = 0
            override fun getSupportedVersion(): Int = SDK_VERSION
        }

        private val controller = object : ICastConnectionController.Stub() {
            override fun joinApplication(applicationId: String?, sessionId: String?) = client!!.join(sessionId)
            override fun launchApplication(applicationId: String?, launchOptions: LaunchOptions) = client!!.launch(launchOptions)
            override fun stopApplication(sessionId: String?) = client!!.stop(sessionId)
            override fun getSupportedVersion(): Int = SDK_VERSION

            override fun closeConnection(reason: Int) {
                client?.disconnect()
                client = null
            }
        }

        val session: ISession = module.newSessionImpl(CATEGORY, sessionId, proxy.remote(ISessionProxy.Stub::asInterface))
        private val castSession: ICastSession =
            module.newCastSessionImpl(options, session.wrappedObject, controller.remote(ICastConnectionController.Stub::asInterface)).remote(ICastSession.Stub::asInterface)

        private fun connect(extras: Bundle?): Boolean {
            extras?.classLoader = CastDevice::class.java.classLoader
            val device = extras?.let { CastDevice.getFromBundle(it) } ?: return false
            client?.disconnect()
            client = Client(device).also { it.connect() }
            return true
        }

        private inner class Client(device: CastDevice) : LabClient(gms, device, context.packageName, metadata) {
            private val isCurrent: Boolean
                get() = client === this

            override fun onConnected(statusCode: Int) {
                if (!isCurrent) return
                if (statusCode == 0) castSession.onConnected(null) else castSession.onConnectionFailed(ConnectionResult(statusCode))
            }

            override fun onSuspended(reason: Int) {
                if (isCurrent) castSession.onConnectionSuspended(reason)
            }

            override fun onDisconnected(reason: Int) {
                if (isCurrent) castSession.onConnectionFailed(ConnectionResult(reason))
            }

            override fun onAppConnected(metadata: ApplicationMetadata, status: String?, sessionId: String?, wasLaunched: Boolean) {
                if (!isCurrent) return
                registerNamespace(CastNamespaces.MEDIA)
                castSession.onApplicationConnectionSuccess(metadata, status, sessionId, wasLaunched)
            }

            override fun onAppFailed(statusCode: Int) {
                if (isCurrent) castSession.onApplicationConnectionFailure(statusCode)
            }

            override fun onAppDisconnected(statusCode: Int) {
                if (!isCurrent) return
                castSession.disconnectFromDevice(false, statusCode)
                session.notifySessionEnded(statusCode)
            }

            override fun onMessage(namespace: String, message: String) {
                if (namespace == CastNamespaces.MEDIA) media = JSONObject(message).optJSONArray("status")?.optJSONObject(0)
                this@Session.messages.add(message)
            }
        }

        fun send(message: String): Long = (++requestId).also { client!!.send(LAB_NAMESPACE, message, it) }
        fun send(message: ByteArray): Long = (++requestId).also { client!!.send(LAB_NAMESPACE, message, it) }

        /** Sends a request to what plays the media. */
        fun media(type: String, vararg fields: Pair<String, Any>): Long = (++requestId).also { id ->
            val request = JSONObject().put("type", type).put("requestId", id)
            media?.let { request.put("mediaSessionId", it.getInt("mediaSessionId")) }
            fields.forEach { (key, value) -> request.put(key, value) }
            client!!.send(CastNamespaces.MEDIA, request.toString(), id)
        }
    }

    /** What the Cast SDK makes of `MediaRouter` for the module. */
    private inner class Router(private val tellsChanges: Boolean, private val stopsRoute: Boolean) : IMediaRouter.Stub() {
        private inner class Callback(private val target: IMediaRouterCallback) : MediaRouter.Callback() {
            override fun onRouteAdded(router: MediaRouter, route: MediaRouter.RouteInfo) = target.onRouteAdded(route.id, route.extras)
            override fun onRouteRemoved(router: MediaRouter, route: MediaRouter.RouteInfo) = target.onRouteRemoved(route.id, route.extras)
            override fun onRouteUnselected(router: MediaRouter, route: MediaRouter.RouteInfo, reason: Int) = target.onRouteUnselected(route.id, route.extras, reason)

            override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) {
                if (tellsChanges || route.isSelected) target.onRouteChanged(route.id, route.extras)
            }

            override fun onRouteSelected(router: MediaRouter, route: MediaRouter.RouteInfo, reason: Int, requested: MediaRouter.RouteInfo) =
                target.onRouteSelectedWithRequestedRoute(requested.id, route.id, route.extras)
        }

        /** There may be several for the same selector. */
        private val callbacks = HashMap<MediaRouteSelector, MutableList<Callback>>()

        private fun selector(bundle: Bundle) = MediaRouteSelector.fromBundle(bundle)!!
        private fun find(routeId: String) = router.routes.firstOrNull { it.id == routeId }

        override fun registerMediaRouterCallbackImpl(selector: Bundle, callback: IMediaRouterCallback) {
            callbacks.getOrPut(selector(selector)) { ArrayList() } += Callback(callback)
        }

        override fun addCallback(selector: Bundle, flags: Int) = callbacks[selector(selector)].orEmpty().forEach { router.addCallback(selector(selector), it, flags) }
        override fun removeCallback(selector: Bundle) = callbacks[selector(selector)].orEmpty().forEach { router.removeCallback(it) }

        override fun clearCallbacks() {
            callbacks.values.flatten().forEach { router.removeCallback(it) }
            callbacks.clear()
        }

        override fun isRouteAvailable(selector: Bundle, flags: Int): Boolean = router.isRouteAvailable(selector(selector), flags)
        override fun selectRouteById(routeId: String) = find(routeId)?.let { router.selectRoute(it) } ?: Unit
        override fun selectDefaultRoute() = if (stopsRoute) router.unselect(MediaRouter.UNSELECT_REASON_STOPPED) else router.selectRoute(router.defaultRoute)
        override fun isDefaultRouteSelected(): Boolean = router.selectedRoute.isDefault
        override fun getRouteInfoExtrasById(routeId: String): Bundle? = find(routeId)?.extras
        override fun getSelectedRouteId(): String = router.selectedRoute.id
        override fun isBluetoothRouteSelected(): Boolean = false
        override fun unselect(reason: Int) = router.unselect(reason)
        override fun disconnectRoute(routeId: String) {}
        override fun getSupportedVersion(): Int = SDK_VERSION
    }

    companion object {
        const val CATEGORY = "com.google.android.gms.cast.CATEGORY_CAST/$LAB_APP///ALLOW_IPV6"

        /** All versions of the Cast SDK claim to be this one. */
        private const val SDK_VERSION = 12451000

        private fun castOptions(): CastOptions {
            val parcel = Parcel.obtain()
            try {
                val start = SafeParcelWriter.writeObjectHeader(parcel)
                SafeParcelWriter.write(parcel, 2, LAB_APP, false)
                SafeParcelWriter.writeStringList(parcel, 3, emptyList<String>(), false)
                SafeParcelWriter.write(parcel, 4, false)
                SafeParcelWriter.write(parcel, 5, LaunchOptions(), 0, false)
                SafeParcelWriter.write(parcel, 6, true)
                SafeParcelWriter.finishObjectHeader(parcel, start)
                parcel.setDataPosition(0)
                return CastOptions.CREATOR.createFromParcel(parcel)
            } finally {
                parcel.recycle()
            }
        }
    }
}
