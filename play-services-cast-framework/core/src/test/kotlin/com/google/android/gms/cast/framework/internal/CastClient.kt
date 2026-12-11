/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.cast.framework.internal

import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.LaunchOptions
import com.google.android.gms.cast.framework.*
import com.google.android.gms.common.internal.safeparcel.SafeParcelWriter
import com.google.android.gms.dynamic.IObjectWrapper
import com.google.android.gms.dynamic.ObjectWrapper
import org.microg.gms.cast.framework.readFields
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLooper
import java.time.Duration

internal const val APP_ID = "CC1AD845"
internal const val CATEGORY = "com.google.android.gms.cast.CATEGORY_CAST/CC1AD845///ALLOW_IPV6"
internal const val ROUTE = "com.example/.Provider:living-room"
internal const val OTHER_ROUTE = "com.example/.Provider:kitchen"

internal fun castOptions(
    applicationId: String = APP_ID, namespaces: List<String> = emptyList(), stopWhenEnding: Boolean = false, resumeSavedSession: Boolean = true, launchOptions: LaunchOptions? = LaunchOptions()
): CastOptions = readFields(CastOptions.CREATOR) {
    SafeParcelWriter.write(it, 2, applicationId, false)
    SafeParcelWriter.writeStringList(it, 3, namespaces, false)
    SafeParcelWriter.write(it, 4, stopWhenEnding)
    SafeParcelWriter.write(it, 5, launchOptions, 0, false)
    SafeParcelWriter.write(it, 6, resumeSavedSession)
}

/** Runs everything posted to the main thread, without time passing. */
internal fun idle() = ShadowLooper.idleMainLooper()

internal fun idleFor(millis: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis))

/**
 * The `IMediaRouter` of the Cast SDK 23.0.0 with a `MediaRouter` of the app. As there, the selected route changes immediately, but
 * callbacks are told on the next iteration of the main looper, the unselected route first.
 */
internal class FakeMediaRouter : IMediaRouter.Stub() {
    private class Route(val id: String, val categories: Set<String>, val extras: Bundle)
    private class Registration(val selector: MediaRouteSelector, val callback: IMediaRouterCallback) {
        var flags: Int? = null
    }

    private val handler = Handler(Looper.getMainLooper())
    private val routes = linkedMapOf<String, Route>()
    private val registrations = mutableListOf<Registration>()
    private var selected: Route? = null
    val calls = mutableListOf<String>()

    val registeredSelectors: List<MediaRouteSelector>
        get() = registrations.map { it.selector }
    val flags: List<Int?>
        get() = registrations.map { it.flags }

    fun addRoute(id: String, category: String = CATEGORY) = addRoute(id, setOf(category))

    fun addRoute(id: String, categories: Set<String>) {
        val route = Route(id, categories, extrasOf(id))
        routes[id] = route
        dispatch(route) { it.onRouteAdded(id, route.extras) }
    }

    /** Models MR1 where a route gains a matching category via onRouteChanged, which SDK 23 does not forward while unselected. */
    fun addRouteSilently(id: String, category: String = CATEGORY) {
        routes[id] = Route(id, setOf(category), extrasOf(id))
    }

    fun changeRoute(id: String) {
        val route = routes.getValue(id)
        dispatch(route) { it.onRouteChanged(id, route.extras) }
    }

    fun removeRoute(id: String) {
        val route = routes.remove(id)!!
        if (selected == route) select(null, MediaRouter.UNSELECT_REASON_UNKNOWN)
        dispatch(route) { it.onRouteRemoved(id, route.extras) }
    }

    fun extrasOf(id: String) = Bundle().apply { putString("com.google.android.gms.cast.EXTRA_CAST_DEVICE", id) }

    /** The user selects a route in the route chooser of the app. */
    fun userSelects(id: String, requestedId: String = id) = select(routes.getValue(id), MediaRouter.UNSELECT_REASON_ROUTE_CHANGED, requestedId)

    /** The user stops casting in the route controller of the app, which is STOPPED, or somewhere else. */
    fun userUnselects(reason: Int = MediaRouter.UNSELECT_REASON_STOPPED) = select(null, reason)

    fun routeConnects(id: String, requestedId: String) {
        val route = routes.getValue(id)
        dispatch(route) { it.onRouteConnected(requestedId, id, route.extras) }
    }

    fun routeDisconnects(id: String, requestedId: String, reason: Int) {
        val route = routes.getValue(id)
        dispatch(route) { it.onRouteDisconnected(requestedId, id, route.extras, reason) }
    }

    private fun select(route: Route?, reason: Int, requestedId: String? = route?.id) {
        val previous = selected
        if (previous == route) return
        selected = route
        if (previous != null) dispatch(previous) { it.onRouteUnselected(previous.id, previous.extras, reason) }
        if (route != null) dispatch(route) {
            if (it.supportedVersion >= 220400000) it.onRouteSelectedWithRequestedRoute(requestedId, route.id, route.extras) else it.onRouteSelected(route.id, route.extras)
        }
    }

    private fun dispatch(route: Route, call: (IMediaRouterCallback) -> Unit) {
        handler.post {
            for (registration in registrations.toList()) {
                if (registration.flags != null && registration.selector.controlCategories.any { it in route.categories }) call(registration.callback)
            }
        }
    }

    private fun registrations(selector: Bundle) = registrations.filter { it.selector == MediaRouteSelector.fromBundle(selector) }

    private fun <T> onMainThread(result: T): T {
        check(Looper.myLooper() == Looper.getMainLooper()) { "MediaRouter must only be used on the main thread" }
        return result
    }

    override fun registerMediaRouterCallbackImpl(selector: Bundle, callback: IMediaRouterCallback) {
        registrations += Registration(MediaRouteSelector.fromBundle(selector)!!, callback)
    }

    override fun addCallback(selector: Bundle, flags: Int) = postToMain {
        // Flags are never taken away
        registrations(selector).forEach { it.flags = (it.flags ?: 0) or flags }
    }

    override fun removeCallback(selector: Bundle) = postToMain {
        registrations(selector).forEach { it.flags = null }
    }

    private fun postToMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else handler.post(block)
    }

    override fun isRouteAvailable(selector: Bundle, flags: Int): Boolean = onMainThread(
        routes.values.any { route -> MediaRouteSelector.fromBundle(selector)!!.controlCategories.any { it in route.categories } }
    )

    override fun selectRouteById(routeId: String) {
        calls += onMainThread("selectRouteById($routeId)")
        select(routes[routeId] ?: return, MediaRouter.UNSELECT_REASON_ROUTE_CHANGED)
    }

    override fun selectDefaultRoute() {
        calls += onMainThread("selectDefaultRoute")
        select(null, MediaRouter.UNSELECT_REASON_ROUTE_CHANGED)
    }

    override fun isDefaultRouteSelected(): Boolean = onMainThread(selected == null)
    override fun getRouteInfoExtrasById(routeId: String): Bundle? = onMainThread(routes[routeId]?.extras)
    override fun getSelectedRouteId(): String = onMainThread(selected?.id ?: "DEFAULT_ROUTE")
    override fun getSupportedVersion(): Int = 12451000
    override fun isBluetoothRouteSelected(): Boolean = onMainThread(false)

    override fun clearCallbacks() {
        if (registrations.isNotEmpty()) onMainThread(Unit)
        registrations.clear()
    }

    override fun unselect(reason: Int) {
        calls += onMainThread("unselect($reason)")
        select(null, reason)
    }

    override fun disconnectRoute(routeId: String) {
        calls += onMainThread("disconnectRoute($routeId)")
    }
}

/**
 * The `CastSession` of the Cast SDK with a connection to a Cast device that only does what the test tells.
 */
internal class FakeCastSession(module: CastDynamiteModuleImpl, options: CastOptions, category: String, sessionId: String?) {
    val calls = mutableListOf<String>()
    var remainingTimeMs = 0L

    /** Like a custom session that takes its time to end. */
    var endsAsynchronously = false

    private val proxy = object : ISessionProxy.Stub() {
        override fun getWrappedSession(): IObjectWrapper = ObjectWrapper.wrap(this@FakeCastSession)
        override fun onStarting(routeInfoExtra: Bundle?) = call("onStarting(${device(routeInfoExtra)})")
        override fun onResuming(routeInfoExtra: Bundle?) = call("onResuming(${device(routeInfoExtra)})")
        override fun onRouteInfoUpdated(routeInfoExtra: Bundle?) = call("onRouteInfoUpdated(${device(routeInfoExtra)})")

        override fun start(extras: Bundle?) {
            call("start(${device(extras)})")
            if (device(extras) == null) session.notifyFailedToStartSession(2151)
        }

        override fun resume(extras: Bundle?) {
            call("resume(${device(extras)})")
            if (device(extras) == null) session.notifyFailedToResumeSession(2153)
        }

        override fun end(stopCasting: Boolean) {
            call("end($stopCasting)")
            if (endsAsynchronously) return
            castSession.disconnectFromDevice(stopCasting, 0)
            session.notifySessionEnded(0)
        }

        override fun getSessionRemainingTimeMs(): Long = remainingTimeMs
        override fun getSupportedVersion(): Int = 12451000
    }

    private val controller = object : ICastConnectionController.Stub() {
        override fun joinApplication(applicationId: String?, sessionId: String?) = call("joinApplication($applicationId, $sessionId)")
        override fun launchApplication(applicationId: String?, launchOptions: LaunchOptions?) = call("launchApplication($applicationId)")
        override fun stopApplication(sessionId: String?) = call("stopApplication($sessionId)")
        override fun closeConnection(reason: Int) = call("closeConnection($reason)")
        override fun getSupportedVersion(): Int = 12451000
    }

    val session: ISession = module.newSessionImpl(category, sessionId, proxy)
    val castSession: ICastSession = module.newCastSessionImpl(options, session.wrappedObject, controller)
    val impl: SessionImpl = ObjectWrapper.unwrap(session.wrappedObject) as SessionImpl

    private fun call(call: String) {
        calls += call
    }

    private fun device(extras: Bundle?): String? = extras?.getString("com.google.android.gms.cast.EXTRA_CAST_DEVICE")

    fun deviceConnects(extras: Bundle? = null) = castSession.onConnected(extras)
    fun applicationStarts(sessionId: String, wasLaunched: Boolean = true) = castSession.onApplicationConnectionSuccess(null, "", sessionId, wasLaunched)

    /** What `CastSession` does once it is told that the receiver application stopped. */
    fun applicationStops(statusCode: Int) {
        castSession.disconnectFromDevice(false, statusCode)
        session.notifySessionEnded(statusCode)
    }

    /** The whole way to a session that is connected. */
    fun connect(sessionId: String) {
        deviceConnects()
        applicationStarts(sessionId)
    }

    fun takeCalls(): List<String> = calls.toList().also { calls.clear() }
}

internal class FakeSessionProvider(private val module: CastDynamiteModuleImpl, private val options: CastOptions, private val category: String) : ISessionProvider.Stub() {
    val sessions = mutableListOf<FakeCastSession>()

    override fun getSession(sessionId: String?): IObjectWrapper = FakeCastSession(module, options, category, sessionId).also { sessions += it }.session.wrappedObject
    override fun isSessionRecoverable(): Boolean = options.resumeSavedSession
    override fun getCategory(): String = category
    override fun getSupportedVersion(): Int = 12451000
}

/**
 * Wraps a listener of the app, like the Cast SDK does for every call that adds or removes it.
 */
internal class SessionManagerListenerBinder(private val listener: Any, private val onEvent: (String) -> Unit = {}) : ISessionManagerListener.Stub() {
    override fun getWrappedThis(): IObjectWrapper = ObjectWrapper.wrap(listener)
    override fun onSessionStarting(session: IObjectWrapper) = onEvent("starting")
    override fun onSessionStarted(session: IObjectWrapper, sessionId: String?) = onEvent("started $sessionId")
    override fun onSessionStartFailed(session: IObjectWrapper, error: Int) = onEvent("startFailed $error")
    override fun onSessionEnding(session: IObjectWrapper) = onEvent("ending")
    override fun onSessionEnded(session: IObjectWrapper, error: Int) = onEvent("ended $error")
    override fun onSessionResuming(session: IObjectWrapper, sessionId: String?) = onEvent("resuming $sessionId")
    override fun onSessionResumed(session: IObjectWrapper, wasSuspended: Boolean) = onEvent("resumed $wasSuspended")
    override fun onSessionResumeFailed(session: IObjectWrapper, error: Int) = onEvent("resumeFailed $error")
    override fun onSessionSuspended(session: IObjectWrapper, reason: Int) = onEvent("suspended $reason")
    override fun getSupportedVersion(): Int = 12451000
}

internal class CastStateListenerBinder(private val listener: Any, private val onEvent: (Int) -> Unit = {}) : ICastStateListener.Stub() {
    override fun getWrappedThis(): IObjectWrapper = ObjectWrapper.wrap(listener)
    override fun onCastStateChanged(newState: Int) = onEvent(newState)
    override fun getSupportedVersion(): Int = 12451000
}

internal class AppVisibilityListenerBinder(private val listener: Any, private val onEvent: (String) -> Unit = {}) : IAppVisibilityListener.Stub() {
    override fun getThisObject(): IObjectWrapper = ObjectWrapper.wrap(listener)
    override fun onAppEnteredForeground() = onEvent("foreground")
    override fun onAppEnteredBackground() = onEvent("background")
    override fun getSupportedVersion(): Int = 12451000
}

internal class DiscoveryManagerListenerBinder(private val listener: Any, private val onEvent: (Boolean) -> Unit = {}) : IDiscoveryManagerListener.Stub() {
    override fun getWrappedThis(): IObjectWrapper = ObjectWrapper.wrap(listener)
    override fun onDeviceAvailabilityChanged(deviceAvailable: Boolean) = onEvent(deviceAvailable)
}

/**
 * A process of an app that uses the Cast SDK. It is in foreground, just like the app of the test.
 *
 * Events are the calls of an `ISessionManagerListener`, as well as changes of the cast state in upper case.
 */
internal class CastClient(
    val options: CastOptions = castOptions(),
    categories: List<String> = listOf(CATEGORY),
    val router: FakeMediaRouter = FakeMediaRouter(),
) {
    val module = CastDynamiteModuleImpl()
    val providers = categories.associateWith { FakeSessionProvider(module, options, it) }
    val events = mutableListOf<String>()
    val castContext = module.newCastContextImpl(ObjectWrapper.wrap(RuntimeEnvironment.getApplication()), options, router, binders()) as CastContextImpl
    val sessionManager: SessionManagerImpl = castContext.sessionManagerImpl
    val discoveryManager: DiscoveryManagerImpl = castContext.discoveryManagerImpl

    init {
        sessionManager.addSessionManagerListener(SessionManagerListenerBinder(this) { events += it })
        sessionManager.addCastStateListener(CastStateListenerBinder(this) { events += CastState.toString(it) })
        idle()
    }

    /** All the sessions which were ever created by the app. */
    val sessions: List<FakeCastSession>
        get() = providers.values.flatMap { it.sessions }
    val session: FakeCastSession
        get() = sessions.last()
    val currentSession: FakeCastSession?
        get() = ObjectWrapper.unwrap(sessionManager.wrappedCurrentSession) as FakeCastSession?
    val castState: String
        get() = CastState.toString(sessionManager.castState)

    private fun binders(): Map<String, IBinder> = providers.mapValues { it.value.asBinder() }

    fun takeEvents(): List<String> = events.toList().also { events.clear() }

    /** The way to a session that is connected on a route that the user selected. */
    fun startSession(sessionId: String, routeId: String = ROUTE): FakeCastSession {
        router.addRoute(routeId)
        router.userSelects(routeId)
        idle()
        return session.apply {
            connect(sessionId)
            takeCalls()
            takeEvents()
        }
    }

    /**
     * The process dies and the app is started again. Only the preferences remain.
     */
    fun killAndRestart(router: FakeMediaRouter = FakeMediaRouter()): CastClient {
        // Not what happens if a process dies, but the application of the test stays alive
        castContext.destroy()
        return CastClient(options, providers.keys.toList(), router)
    }
}
