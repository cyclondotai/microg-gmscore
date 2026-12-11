/*
 * SPDX-FileCopyrightText: 2017 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast

import android.content.Context
import android.content.IntentFilter
import android.net.nsd.NsdServiceInfo
import android.os.Build.VERSION.SDK_INT
import android.os.Bundle
import android.os.Handler
import android.util.Log
import androidx.mediarouter.media.MediaControlIntent
import androidx.mediarouter.media.MediaRouteDescriptor
import androidx.mediarouter.media.MediaRouteDiscoveryRequest
import androidx.mediarouter.media.MediaRouteProvider
import androidx.mediarouter.media.MediaRouteProviderDescriptor
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.CastDevice
import com.google.android.gms.cast.CastMediaControlIntent
import org.microg.gms.cast.protocol.CastAppAvailabilityCache
import org.microg.gms.cast.protocol.CastConnectionPool
import org.microg.gms.cast.protocol.CastExecutors
import org.microg.gms.cast.protocol.CastTcpProber
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

private const val TAG = "GmsCastMediaRoute"

/**
 * Publishes the Cast devices on the local network as media routes.
 *
 * Everything happens on the main thread, except for what [CastDeviceDiscovery] and [CastAppAvailability] do in background.
 */
class CastMediaRouteProvider internal constructor(
    context: Context,
    prober: CastAppAvailability.Prober,
    probeExecutor: Executor,
    availabilityCache: CastAppAvailabilityCache,
    private val connectionPool: () -> CastConnectionPool
) : MediaRouteProvider(context) {
    constructor(context: Context) : this(
        context,
        CastAppAvailability.Prober { deviceId, host, port, criteria ->
            CastTcpProber.create(context.applicationContext).probe(deviceId, host, port, criteria)
        },
        PROBE_EXECUTOR,
        CastAppAvailabilityCache.instance,
        { CastConnectionPool.getInstance(context.applicationContext) }
    )

    private class KnownDevice(var device: CastDevice) {
        /** What announces it right now. May be multiple, or none if it is only kept because it is in use. */
        val serviceNames = LinkedHashSet<String>()

        /** Whether it was found by an earlier discovery, but not yet by the current one. */
        var isOutdated = false
    }

    /** What there is to know about a route, to find out whether something changed. */
    private data class Route(
        val device: CastDevice,
        val categories: List<String>,
        val supportsRemotePlayback: Boolean,
        val connectionState: Int,
        val volumeHandling: Int,
        val volume: Int,
        val description: String
    )

    /** A volume that the receiver did not confirm yet. */
    private class PendingVolume(val volume: Int)

    private val mainHandler = Handler(context.mainLooper)
    private val devices = LinkedHashMap<String, KnownDevice>()
    private val pendingVolumes = HashMap<String, PendingVolume>()
    private val connectedControllers = LinkedHashSet<CastMediaRouteController>()

    /** What was asked for last. This is still relevant after the request ended, as there may be a route that is in use. */
    private var categories: List<CastControlCategory> = emptyList()
    private var isDiscoveryWanted = false
    private var publishedRoutes: List<Route>? = null
    private var isDestroyed = false

    private val availability = CastAppAvailability(mainHandler, probeExecutor, availabilityCache, prober) { publishRoutes() }

    private val discovery = CastDeviceDiscovery(context, mainHandler, object : CastDeviceDiscovery.Callback {
        override fun onDiscoveryStarted() {
            devices.values.forEach {
                it.serviceNames.clear()
                it.isOutdated = true
            }
            mainHandler.postDelayed(prune, PRUNE_DELAY_MS)
        }

        override fun onDiscoveryStopped() = mainHandler.removeCallbacks(prune)

        override fun onDeviceFound(serviceName: String, device: CastDevice) = this@CastMediaRouteProvider.onDeviceFound(serviceName, device)

        override fun onServiceLost(serviceName: String) {
            devices.values.forEach { it.serviceNames.remove(serviceName) }
            removeLostDevices()
        }
    })

    /** Removes devices that were not found again by a new discovery. */
    private val prune = Runnable {
        devices.values.forEach { it.isOutdated = false }
        removeLostDevices()
    }

    private val sessionListener = object : CastSessionRegistry.Listener {
        override fun onSessionChanged(session: CastSession) {
            if (isDestroyed) return
            val device = devices[session.deviceId]?.device ?: return
            if (pendingVolumes[session.deviceId]?.volume == volume(device, session)) pendingVolumes.remove(session.deviceId)
            publishRoutes()
        }

        override fun onSessionEnded(deviceId: String) {
            if (isDestroyed) return
            pendingVolumes.remove(deviceId)
            removeLostDevices()
        }
    }

    init {
        CastSessionRegistry.addListener(sessionListener, mainHandler)
    }

    override fun onDiscoveryRequestChanged(request: MediaRouteDiscoveryRequest?) {
        if (isDestroyed) return
        val requested = request?.takeIf { it.isValid }?.selector?.controlCategories.orEmpty().mapNotNull { CastControlCategory.parse(it) }
        // Even if it is not an active scan: A cast button has to know whether there are devices before it is clicked
        isDiscoveryWanted = requested.isNotEmpty()
        if (isDiscoveryWanted) categories = requested.distinctBy { it.name }
        updateAvailability()
        if (devices.isNotEmpty()) publishRoutes()
        discovery.setWanted(isDiscoveryWanted)
    }

    override fun onCreateRouteController(routeId: String): RouteController? {
        val device = devices[routeId]?.device ?: return null
        return CastMediaRouteController(this, device, connectionPool)
    }

    /** Must be called when this is not needed anymore. */
    fun destroy() {
        if (isDestroyed) return
        isDestroyed = true
        CastSessionRegistry.removeListener(sessionListener)
        discovery.setWanted(false)
        availability.clear()
        mainHandler.removeCallbacks(prune)
        pendingVolumes.clear()
        connectedControllers.toList().forEach { it.onRelease() }
    }

    private fun onDeviceFound(serviceName: String, device: CastDevice) {
        if (isDestroyed) return
        val known = devices.getOrPut(device.deviceId) { KnownDevice(device) }
        devices.values.forEach { if (it !== known) it.serviceNames.remove(serviceName) }
        val isOnlyName = known.serviceNames.all { it == serviceName }
        known.serviceNames.add(serviceName)
        known.isOutdated = false
        // If it is announced more than once, IPv4 is more likely to work
        if (isOnlyName || isIpv4(device) || !isIpv4(known.device)) known.device = device
        removeLostDevices()
    }

    private fun removeLostDevices() {
        if (isDestroyed) return
        devices.values.removeAll {
            it.serviceNames.isEmpty() && !it.isOutdated && CastSessionRegistry.getSession(it.device.deviceId) == null
        }
        updateAvailability()
        publishRoutes()
    }

    private fun updateAvailability() {
        val criteria = if (isDiscoveryWanted) categories.flatMapTo(LinkedHashSet()) { it.criteria } else emptySet()
        availability.update(devices.values.map { it.device }, criteria)
    }

    /** @return `null` if the device is not known anymore */
    internal fun getDevice(deviceId: String): CastDevice? = devices[deviceId]?.device

    internal fun getVolume(deviceId: String): Int =
        pendingVolumes[deviceId]?.volume ?: devices[deviceId]?.let { volume(it.device, CastSessionRegistry.getSession(deviceId)) } ?: 0

    /** Shows a volume that is about to be set, without waiting for the receiver. */
    internal fun showVolume(deviceId: String, volume: Int) {
        val pending = PendingVolume(volume)
        pendingVolumes[deviceId] = pending
        publishRoutes()
        mainHandler.postDelayed({
            if (pendingVolumes[deviceId] === pending) {
                pendingVolumes.remove(deviceId)
                publishRoutes()
            }
        }, PENDING_VOLUME_TIMEOUT_MS)
    }

    internal fun onControllerConnected(controller: CastMediaRouteController) {
        connectedControllers.add(controller)
    }

    internal fun onControllerDisconnected(controller: CastMediaRouteController) {
        connectedControllers.remove(controller)
        publishRoutes()
    }

    /**
     * MediaRouter2 only tells that a session was created when the routes are published the next time after the route was selected,
     * so this has to happen even if nothing changed.
     */
    internal fun onRouteSelected() = publishRoutes(force = true)

    private fun publishRoutes(force: Boolean = false) {
        if (isDestroyed) return
        val routes = devices.values.map { route(it.device) }
        if (routes == publishedRoutes && !force) return
        publishedRoutes = routes
        descriptor = MediaRouteProviderDescriptor.Builder().addRoutes(routes.map { it.toDescriptor() }).build()
    }

    private fun route(device: CastDevice): Route {
        fun isSupported(category: CastControlCategory) = category.criteria.all { availability.isSupported(device, it) == true }
        val session = CastSessionRegistry.getSession(device.deviceId)
        val state = session?.state ?: CastSession.State.CONNECTING.takeIf { connectedControllers.any { it.deviceId == device.deviceId } }
        return Route(
            device = device,
            categories = categories.filter { it.isAppSpecific && isSupported(it) }.map { it.name },
            // This does not necessarily have to be known, as long as nobody asked for it
            supportsRemotePlayback = availability.isSupported(device, CastControlCategory.REMOTE_PLAYBACK_APP_ID)
                ?: categories.none { CastControlCategory.REMOTE_PLAYBACK_APP_ID in it.criteria },
            connectionState = when (state) {
                CastSession.State.CONNECTED -> MediaRouter.RouteInfo.CONNECTION_STATE_CONNECTED
                CastSession.State.CONNECTING, CastSession.State.SUSPENDED -> MediaRouter.RouteInfo.CONNECTION_STATE_CONNECTING
                null -> MediaRouter.RouteInfo.CONNECTION_STATE_DISCONNECTED
            },
            // Also while connecting, whoever selects a route would otherwise consider the volume to be fixed
            volumeHandling = if (state != null && session?.isVolumeFixed != true) MediaRouter.RouteInfo.PLAYBACK_VOLUME_VARIABLE else MediaRouter.RouteInfo.PLAYBACK_VOLUME_FIXED,
            volume = getVolume(device.deviceId),
            description = session?.takeIf { it.isConnected }?.statusText?.takeIf { it.isNotBlank() } ?: device.modelName
        )
    }

    private fun Route.toDescriptor(): MediaRouteDescriptor {
        val isGroup = device.hasCapability(CastDevice.CAPABILITY_MULTIZONE_GROUP)
        val hasVideo = device.hasCapability(CastDevice.CAPABILITY_VIDEO_OUT)
        val hasAudio = device.hasCapability(CastDevice.CAPABILITY_AUDIO_OUT)
        val controlFilters = ArrayList<IntentFilter>()
        controlFilters.add(categoryFilter(CastMediaControlIntent.CATEGORY_CAST))
        if (supportsRemotePlayback) {
            controlFilters.addAll(REMOTE_PLAYBACK_FILTERS)
            if (hasVideo) controlFilters.add(categoryFilter(CastControlCategory.FEATURE_REMOTE_VIDEO_PLAYBACK))
            if (isGroup) {
                controlFilters.add(categoryFilter(CastControlCategory.FEATURE_REMOTE_GROUP_PLAYBACK))
            } else if (hasAudio) {
                controlFilters.add(categoryFilter(CastControlCategory.FEATURE_REMOTE_AUDIO_PLAYBACK))
            }
        }
        categories.mapTo(controlFilters) { categoryFilter(it) }
        return MediaRouteDescriptor.Builder(device.deviceId, device.friendlyName)
            .setDescription(description)
            .addControlFilters(controlFilters)
            .setDeviceType(
                when {
                    isGroup -> DEVICE_TYPE_GROUP
                    hasVideo -> MediaRouter.RouteInfo.DEVICE_TYPE_TV
                    hasAudio -> MediaRouter.RouteInfo.DEVICE_TYPE_SPEAKER
                    else -> DEVICE_TYPE_UNKNOWN
                }
            )
            .setPlaybackType(MediaRouter.RouteInfo.PLAYBACK_TYPE_REMOTE)
            .setConnectionState(connectionState)
            .setVolumeHandling(volumeHandling)
            .setVolumeMax(volumeMax(device))
            .setVolume(volume)
            .setEnabled(true)
            .setDeduplicationIds(setOf(device.deviceId))
            .setExtras(Bundle().apply { device.putInBundle(this) })
            .build()
    }

    companion object {
        internal const val SERVICE_TYPE = "_googlecast._tcp."

        /** How long a device that was known before may take to be found again by a new discovery. */
        internal const val PRUNE_DELAY_MS = 30_000L
        internal const val PENDING_VOLUME_TIMEOUT_MS = 3_000L

        // Not public in MediaRouter
        internal const val DEVICE_TYPE_UNKNOWN = 0
        internal const val DEVICE_TYPE_GROUP = 1000

        private const val VOLUME_MAX_VIDEO = 20
        private const val VOLUME_MAX_AUDIO = 50
        private const val DEFAULT_CAPABILITIES = CastDevice.CAPABILITY_VIDEO_OUT or CastDevice.CAPABILITY_AUDIO_OUT

        private const val PROBE_THREADS = 4
        private val PROBE_EXECUTOR: Executor by lazy {
            ThreadPoolExecutor(PROBE_THREADS, PROBE_THREADS, 10, TimeUnit.SECONDS, LinkedBlockingQueue(), CastExecutors.daemonThreads("CastProbe"))
                .apply { allowCoreThreadTimeOut(true) }
        }

        private val MEDIA_TYPES = listOf(
            "image/jpeg", "image/pjpeg", "image/jpg", "image/webp", "image/png", "image/gif", "image/bmp", "image/vnd.microsoft.icon",
            "image/x-icon", "image/x-xbitmap",
            "audio/wav", "audio/x-wav", "audio/mp3", "audio/x-mp3", "audio/x-m4a", "audio/mpeg", "audio/webm", "audio/ogg", "audio/x-matroska",
            "video/mp4", "video/x-m4v", "video/mp2t", "video/webm", "video/ogg", "video/x-matroska",
            "application/x-mpegurl", "application/vnd.apple.mpegurl", "application/dash+xml", "application/vnd.ms-sstr+xml"
        )

        private val REMOTE_PLAYBACK_FILTERS: List<IntentFilter> by lazy {
            val play = categoryFilter(MediaControlIntent.CATEGORY_REMOTE_PLAYBACK, MediaControlIntent.ACTION_PLAY).apply {
                addDataScheme("http")
                addDataScheme("https")
                for (type in MEDIA_TYPES) {
                    try {
                        addDataType(type)
                    } catch (e: IntentFilter.MalformedMimeTypeException) {
                        Log.w(TAG, "Failed to add $type", e)
                    }
                }
            }
            val others = listOf(
                MediaControlIntent.ACTION_PAUSE, MediaControlIntent.ACTION_RESUME, MediaControlIntent.ACTION_STOP, MediaControlIntent.ACTION_SEEK,
                MediaControlIntent.ACTION_GET_STATUS, MediaControlIntent.ACTION_START_SESSION, MediaControlIntent.ACTION_GET_SESSION_STATUS,
                MediaControlIntent.ACTION_END_SESSION
            ).map { categoryFilter(MediaControlIntent.CATEGORY_REMOTE_PLAYBACK, it) }
            listOf(play) + others + listOf(
                categoryFilter(CastMediaControlIntent.CATEGORY_CAST_REMOTE_PLAYBACK, CastMediaControlIntent.ACTION_SYNC_STATUS),
                categoryFilter(CastControlCategory.FEATURE_REMOTE_PLAYBACK)
            )
        }

        private fun categoryFilter(category: String, action: String? = null) = IntentFilter().apply {
            addCategory(category)
            if (action != null) addAction(action)
        }

        internal fun volumeMax(device: CastDevice): Int = when {
            device.hasCapability(CastDevice.CAPABILITY_MULTIZONE_GROUP) -> VOLUME_MAX_AUDIO
            device.hasCapability(CastDevice.CAPABILITY_VIDEO_OUT) -> VOLUME_MAX_VIDEO
            device.hasCapability(CastDevice.CAPABILITY_AUDIO_OUT) -> VOLUME_MAX_AUDIO
            else -> VOLUME_MAX_VIDEO
        }

        /** @param level between 0 and 1, or -1 if unknown */
        internal fun scaleVolume(device: CastDevice, level: Double): Int = (level * volumeMax(device)).roundToInt().coerceIn(0, volumeMax(device))

        private fun volume(device: CastDevice, session: CastSession?): Int =
            if (session == null || session.isMuted) 0 else scaleVolume(device, session.volume)

        private fun isIpv4(device: CastDevice) = ':' !in device.address

        /**
         * Returns the device that a resolved service is, or `null` if it has no id or no address. Everything else is optional, and
         * replaced by defaults if it is missing or malformed.
         */
        internal fun parseCastDevice(info: NsdServiceInfo): CastDevice? {
            val name = info.serviceName
            val attributes: Map<String, ByteArray?> = (if (SDK_INT >= 21) info.attributes else null) ?: return null

            fun attribute(key: String): String? = attributes[key]?.let { String(it, Charsets.UTF_8) }?.takeIf { it.isNotEmpty() }

            val id = attribute("id")
            val address = address(info)
            if (id == null || address == null) {
                Log.w(TAG, "Ignoring $name without id or address")
                return null
            }
            return CastDevice(
                id, name, address, info.port, attribute("ve").orEmpty(), attribute("fn") ?: name, attribute("md").orEmpty(),
                attribute("ic").orEmpty(), parseStatus(attribute("st")), parseCapabilities(attribute("ca"))
            )
        }

        private fun address(info: NsdServiceInfo): InetAddress? {
            val addresses = if (SDK_INT >= 34) info.hostAddresses else emptyList()
            @Suppress("DEPRECATION")
            return addresses.firstOrNull { it is Inet4Address } ?: addresses.firstOrNull() ?: info.host
        }

        /** Whether some app is running, 0 if unknown. */
        internal fun parseStatus(value: String?): Int = value?.trim()?.toIntOrNull() ?: 0

        /** See `CastDevice.CAPABILITY_*`. */
        internal fun parseCapabilities(value: String?): Int = value?.trim()?.toIntOrNull()?.takeIf { it >= 0 } ?: DEFAULT_CAPABILITIES
    }
}
