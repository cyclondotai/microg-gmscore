/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Looper
import androidx.mediarouter.media.MediaRouteDescriptor
import androidx.mediarouter.media.MediaRouteDiscoveryRequest
import androidx.mediarouter.media.MediaRouteSelector
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.CastStatusCodes
import org.microg.gms.cast.protocol.CastProbeResult
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowNsdManager
import java.net.InetAddress
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

internal const val CAST_SERVICE_TYPE = "_googlecast._tcp"
internal val CAST_HOST: InetAddress = InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 1, 20))
internal val CAST_HOST_IPV6: InetAddress = InetAddress.getByName("2001:db8::20")

internal fun idleMain() = shadowOf(Looper.getMainLooper()).idle()

internal fun idleMainFor(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

/** Runs [block] on another thread, as NsdManager runs its callbacks, and rethrows what it threw. */
internal fun onNsdThread(block: () -> Unit) {
    var error: Throwable? = null
    val thread = Thread({
        try {
            block()
        } catch (t: Throwable) {
            error = t
        }
    }, "NsdManager")
    thread.start()
    thread.join(TimeUnit.SECONDS.toMillis(10))
    error?.let { throw AssertionError("NSD callback threw", it) }
}

internal fun castRecords(id: String, friendlyName: String = "Living Room TV", status: String? = "0", model: String = "Chromecast Ultra") = mapOf(
    "id" to id,
    "ve" to "1.2.3",
    "md" to model,
    "ic" to "/setup/icon.png",
    "fn" to friendlyName,
    "st" to status,
)

internal fun castService(name: String, records: Map<String, String?>, host: InetAddress? = CAST_HOST, port: Int = 8009) = NsdServiceInfo().apply {
    serviceName = name
    serviceType = CAST_SERVICE_TYPE
    if (host != null) this.host = host
    this.port = port
    for ((key, value) in records) setAttribute(key, value)
}

internal fun castSelector(vararg appIds: String): MediaRouteSelector = MediaRouteSelector.Builder().apply {
    addControlCategory(CastMediaControlIntent.CATEGORY_CAST)
    for (appId in appIds) addControlCategory(CastMediaControlIntent.categoryForCast(appId))
}.build()

internal fun castRequest(vararg appIds: String, isActiveScan: Boolean = true) = MediaRouteDiscoveryRequest(castSelector(*appIds), isActiveScan)

/** Whether an app that looks for receivers for [appId] is going to see the route. */
internal fun MediaRouteDescriptor.matches(appId: String): Boolean {
    val selector = MediaRouteSelector.Builder().addControlCategory(CastMediaControlIntent.categoryForCast(appId)).build()
    return selector.matchesControlFilters(controlFilters)
}

internal val MediaRouteDescriptor.categories: Set<String>
    get() = controlFilters.flatMapTo(LinkedHashSet()) { filter -> (0 until filter.countCategories()).map { filter.getCategory(it) } }

/** The network, as the test wants it to be. */
internal class FakeNetwork {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val shadowNsd: ShadowNsdManager = Shadow.extract(context.getSystemService(Context.NSD_SERVICE) as NsdManager)
    private val wifiManager = context.getSystemService(Context.WIFI_SERVICE) as WifiManager

    val isMulticastLockHeld: Boolean
        get() = shadowOf(wifiManager).activeLockCount > 0

    val discoveryListeners: List<NsdManager.DiscoveryListener>
        get() = shadowNsd.getDiscoveryListeners(CastMediaRouteProvider.SERVICE_TYPE).orEmpty()

    /** The only discovery there is. */
    val discovery: NsdManager.DiscoveryListener
        get() = discoveryListeners.single()

    /** Everyone who ever wanted to resolve the service. */
    fun resolveListeners(info: NsdServiceInfo): List<NsdManager.ResolveListener> = shadowNsd.getResolveListeners(info).orEmpty()

    /** Lets the service be found, without resolving it. */
    fun find(vararg services: NsdServiceInfo) {
        services.forEach { discovery.onServiceFound(it) }
        idleMain()
    }

    /** Answers the last one who wanted to resolve the service. */
    fun resolve(info: NsdServiceInfo, resolved: NsdServiceInfo = info) {
        resolveListeners(info).last().onServiceResolved(resolved)
        idleMain()
    }

    /** Lets the services be found and resolves them. */
    fun announce(vararg services: NsdServiceInfo) = services.forEach {
        find(it)
        resolve(it)
    }

    fun lose(info: NsdServiceInfo) {
        discovery.onServiceLost(info)
        idleMain()
    }
}

/** Tells which apps the receivers can run, without asking them. */
internal class FakeProber : CastAppAvailability.Prober {
    class Probe(val deviceId: String, val host: String, val port: Int, val criteria: Set<String>)

    val probes = CopyOnWriteArrayList<Probe>()

    /** The apps each receiver can't run. */
    val unavailable = HashMap<String, Set<String>>()

    /** The receivers that don't answer. */
    val unreachable = HashSet<String>()

    override fun probe(deviceId: String, host: String, port: Int, criteria: Collection<String>): CastProbeResult {
        probes.add(Probe(deviceId, host, port, criteria.toSet()))
        if (deviceId in unreachable) return CastProbeResult(CastStatusCodes.NETWORK_ERROR)
        return CastProbeResult(CastStatusCodes.SUCCESS, appAvailability = criteria.associateWith { it !in unavailable[deviceId].orEmpty() })
    }
}
