/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast

import android.annotation.SuppressLint
import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build.VERSION.SDK_INT
import android.os.Handler
import android.util.Log
import com.google.android.gms.cast.CastDevice

private const val TAG = "GmsCastDiscovery"

/**
 * Finds Cast devices on the local network with DNS-SD.
 *
 * [NsdManager] calls its listeners on a thread of its own. All they do there is to parse what they are given. Everything else,
 * including all state below, is confined to the thread of [handler], where also all methods have to be called.
 */
internal class CastDeviceDiscovery(context: Context, private val handler: Handler, private val callback: Callback) {
    interface Callback {
        /** Everything that still exists is going to be found again, even if it was found before. */
        fun onDiscoveryStarted()
        fun onDiscoveryStopped()

        /** Found a device, or found that it changed. */
        fun onDeviceFound(serviceName: String, device: CastDevice)
        fun onServiceLost(serviceName: String)
    }

    private enum class State { NOT_DISCOVERING, DISCOVERY_REQUESTED, DISCOVERING, DISCOVERY_STOP_REQUESTED }

    private val nsdManager = context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager

    /** Without it, some devices ignore the answers while their screen is off or to save power. */
    private val multicastLock: WifiManager.MulticastLock? by lazy {
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        wifiManager?.createMulticastLock(TAG)?.apply { setReferenceCounted(false) }
    }

    private var isWanted = false
    private var state = State.NOT_DISCOVERING
    private var session: Session? = null

    /** The names of the services to resolve next. [NsdManager] only resolves one at a time and fails for all others. */
    private val queue = LinkedHashSet<String>()
    private var resolving: Resolve? = null

    private val retry = Runnable { update() }
    private val refresh = object : Runnable {
        override fun run() {
            val session = session ?: return
            session.attempts.clear()
            queue.addAll(session.services.keys)
            resolveNext()
            handler.postDelayed(this, REFRESH_INTERVAL_MS)
        }
    }

    fun setWanted(wanted: Boolean) {
        isWanted = wanted
        update()
    }

    /** Takes one step towards [isWanted], the listener takes the next one. */
    private fun update() {
        val nsdManager = nsdManager ?: return
        handler.removeCallbacks(retry)
        if (isWanted && state == State.NOT_DISCOVERING) {
            val session = Session()
            this.session = session
            state = State.DISCOVERY_REQUESTED
            callback.onDiscoveryStarted()
            updateMulticastLock()
            try {
                nsdManager.discoverServices(CastMediaRouteProvider.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, session)
            } catch (e: RuntimeException) {
                Log.w(TAG, "Failed to start discovery", e)
                onEnded(failed = true)
            }
        } else if (!isWanted && state == State.DISCOVERING) {
            state = State.DISCOVERY_STOP_REQUESTED
            try {
                nsdManager.stopServiceDiscovery(session)
            } catch (e: RuntimeException) {
                Log.w(TAG, "Failed to stop discovery", e)
                onEnded(failed = false)
            }
        }
        updateMulticastLock()
    }

    private fun onEnded(failed: Boolean) {
        session = null
        state = State.NOT_DISCOVERING
        queue.clear()
        resolving?.let { abandon(it) }
        handler.removeCallbacks(refresh)
        callback.onDiscoveryStopped()
        if (!failed) {
            // It may be wanted again meanwhile
            update()
        } else if (isWanted) {
            handler.postDelayed(retry, START_RETRY_DELAY_MS)
        }
        updateMulticastLock()
    }

    private fun updateMulticastLock() {
        val needed = isWanted && state != State.NOT_DISCOVERING
        try {
            val lock = multicastLock ?: return
            if (needed && !lock.isHeld) lock.acquire() else if (!needed && lock.isHeld) lock.release()
        } catch (e: RuntimeException) {
            // Not permitted or there are too many locks already. Discovery works without as well, but less reliable.
            Log.w(TAG, "Failed to change multicast lock", e)
        }
    }

    private fun resolveNext() {
        val nsdManager = nsdManager ?: return
        while (resolving == null) {
            val session = session ?: return
            val name = queue.firstOrNull() ?: return
            queue.remove(name)
            val info = session.services[name] ?: continue
            val resolve = Resolve(session, name)
            resolving = resolve
            handler.postDelayed(resolve, RESOLVE_TIMEOUT_MS)
            try {
                nsdManager.resolveService(info, resolve)
            } catch (e: RuntimeException) {
                Log.w(TAG, "Failed to resolve $name", e)
                finish(resolve)
                retryLater(resolve)
            }
        }
    }

    /** Returns whether this was the one that is being resolved. */
    private fun finish(resolve: Resolve): Boolean {
        if (resolving !== resolve) return false
        resolving = null
        handler.removeCallbacks(resolve)
        return true
    }

    @SuppressLint("NewApi")
    private fun abandon(resolve: Resolve) {
        if (!finish(resolve) || SDK_INT < 34) return
        try {
            nsdManager?.stopServiceResolution(resolve)
        } catch (e: RuntimeException) {
            // Is not being resolved anymore
            Log.d(TAG, "Failed to stop resolving ${resolve.name}: $e")
        }
    }

    private fun mayRetry(resolve: Resolve): Boolean {
        val attempt = (resolve.session.attempts[resolve.name] ?: 0) + 1
        resolve.session.attempts[resolve.name] = attempt
        return attempt < MAX_RESOLVE_ATTEMPTS
    }

    private fun retryLater(resolve: Resolve) {
        if (!mayRetry(resolve)) return
        handler.postDelayed({
            if (resolve.isRelevant) {
                queue.add(resolve.name)
                resolveNext()
            }
        }, RESOLVE_RETRY_DELAY_MS)
    }

    /** Listeners must not be used again, hence there is a new one each time discovery is started. */
    private inner class Session : NsdManager.DiscoveryListener {
        /** The services that were found and not lost since, by their name. */
        val services = LinkedHashMap<String, NsdServiceInfo>()

        /** How often resolving a service failed in a row. */
        val attempts = HashMap<String, Int>()

        override fun onDiscoveryStarted(serviceType: String?) = post {
            if (state == State.DISCOVERY_REQUESTED) {
                state = State.DISCOVERING
                handler.postDelayed(refresh, REFRESH_INTERVAL_MS)
                // It may not be wanted anymore
                update()
            }
        }

        override fun onServiceFound(service: NsdServiceInfo?) {
            val name = service?.serviceName ?: return
            post {
                services[name] = service
                attempts.remove(name)
                queue.add(name)
                resolveNext()
            }
        }

        override fun onServiceLost(service: NsdServiceInfo?) {
            val name = service?.serviceName ?: return
            post {
                services.remove(name)
                queue.remove(name)
                // Can't be stopped before API 34, and then the next one would fail
                if (SDK_INT >= 34) resolving?.takeIf { it.name == name }?.let { abandon(it) }
                callback.onServiceLost(name)
                resolveNext()
            }
        }

        override fun onDiscoveryStopped(serviceType: String?) = post {
            // If nobody asked for it then there is something wrong
            onEnded(failed = state != State.DISCOVERY_STOP_REQUESTED)
        }

        override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
            Log.w(TAG, "Failed to start discovery: $errorCode")
            post { onEnded(failed = true) }
        }

        override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {
            Log.w(TAG, "Failed to stop discovery: $errorCode")
            // NsdManager has already forgotten about the listener when it reports this, so it is as good as stopped.
            post { onEnded(failed = false) }
        }

        private fun post(block: () -> Unit) {
            handler.post { if (session === this) block() }
        }
    }

    /** Runs if resolving takes too long. */
    private inner class Resolve(val session: Session, val name: String) : NsdManager.ResolveListener, Runnable {
        val isRelevant: Boolean
            get() = session === this@CastDeviceDiscovery.session && name in session.services

        override fun onServiceResolved(info: NsdServiceInfo?) {
            val device = try {
                info?.let { CastMediaRouteProvider.parseCastDevice(it) }
            } catch (e: RuntimeException) {
                // Anything thrown here would crash the process
                Log.w(TAG, "Failed to parse $name", e)
                null
            }
            handler.post {
                finish(this)
                // Even if this is too late for the watchdog, it is still good to know
                if (isRelevant) {
                    session.attempts.remove(name)
                    if (device != null) callback.onDeviceFound(name, device)
                }
                resolveNext()
            }
        }

        override fun onResolveFailed(info: NsdServiceInfo?, errorCode: Int) {
            handler.post {
                if (finish(this) && isRelevant) {
                    Log.w(TAG, "Failed to resolve $name: $errorCode")
                    if (errorCode in TRANSIENT_FAILURES) retryLater(this)
                }
                resolveNext()
            }
        }

        override fun run() {
            if (resolving !== this) return
            Log.w(TAG, "Timeout when resolving $name")
            abandon(this)
            if (isRelevant && mayRetry(this)) queue.add(name)
            resolveNext()
        }
    }

    companion object {
        internal const val RESOLVE_TIMEOUT_MS = 15_000L
        internal const val RESOLVE_RETRY_DELAY_MS = 1_000L
        internal const val START_RETRY_DELAY_MS = 10_000L

        /** How often to look for changes of known services, as there are no events for this. */
        internal const val REFRESH_INTERVAL_MS = 60_000L

        /** After that, the service is only tried again with the next refresh. */
        internal const val MAX_RESOLVE_ATTEMPTS = 5

        private val TRANSIENT_FAILURES =
            listOf(NsdManager.FAILURE_INTERNAL_ERROR, NsdManager.FAILURE_ALREADY_ACTIVE, NsdManager.FAILURE_MAX_LIMIT)
    }
}
