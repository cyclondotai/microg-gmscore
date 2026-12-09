/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.time

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.google.android.gms.common.internal.safeparcel.SafeParcelableSerializer
import com.google.android.gms.time.dto.ParcelableDuration
import com.google.android.gms.time.dto.ParcelableInstant
import com.google.android.gms.time.trustedtime.dto.GlobalState
import com.google.android.gms.time.trustedtime.dto.ParcelableTicks
import com.google.android.gms.time.trustedtime.dto.TimeSignalResult
import java.net.InetAddress
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "GmsTrustedTime"

/** Unix epoch time that was true at an elapsed realtime, with an error bound. */
internal data class TimeAnchor(
    val unixEpochMillis: Long,
    val elapsedRealtimeMillis: Long,
    val errorMillis: Long,
    val source: String,
) {
    fun toSignal(): TimeSignalResult = TimeSignalResult(
        ParcelableDuration.ofMillis(errorMillis),
        ParcelableInstant.ofEpochMilli(unixEpochMillis),
        ParcelableTicks.elapsedRealtime(elapsedRealtimeMillis),
        LeapSmears.past(unixEpochMillis),
        LeapSmears.future(unixEpochMillis),
    )

    companion object {
        const val SOURCE_SNTP = "sntp"
        const val SOURCE_NETWORK_CLOCK = "network_clock"
        const val SOURCE_AUTO_SYSTEM_CLOCK = "auto_system_clock"
    }
}

/** Something that can tell the time now; null when it cannot. */
internal fun interface TimeSource {
    fun read(): TimeAnchor?
}

/** Asks each NTP server in turn, Play services' default first, then the one the system uses. */
internal class SntpTimeSource(
    private val servers: () -> List<String>,
    private val client: SntpClient = SntpClient(),
    private val resolve: (String) -> InetAddress = InetAddress::getByName,
    private val port: Int = SntpClient.NTP_PORT,
) : TimeSource {
    override fun read(): TimeAnchor? {
        for (server in servers().distinct()) {
            try {
                client.requestTime(resolve(server), port)?.let { return it }
                Log.w(TAG, "Unusable answer from $server")
            } catch (e: Exception) {
                Log.w(TAG, "No time from $server: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
        return null
    }

    companion object {
        /** Play services' default (flag-configurable there); it smears leap seconds like [LeapSmears] expects. */
        const val PLAY_SERVICES_NTP_SERVER = "time.google.com"
        private const val SYSTEM_NTP_SERVER_SETTING = "ntp_server" // Settings.Global.NTP_SERVER, hidden
        private const val SYSTEM_NTP_SERVER_DEFAULT = "time.android.com"

        fun create(context: Context) = SntpTimeSource({
            val system = runCatching { Settings.Global.getString(context.contentResolver, SYSTEM_NTP_SERVER_SETTING) }.getOrNull()
            listOf(PLAY_SERVICES_NTP_SERVER, system?.takeIf { it.isNotBlank() } ?: SYSTEM_NTP_SERVER_DEFAULT)
        })
    }
}

/**
 * The time Android's own network time detection last fixed, carried forward on the elapsed realtime clock. The
 * platform refreshes it about daily, so the bound allows for a day of drift on top of the fix's own error.
 */
internal class NetworkClockSource(private val elapsedRealtime: () -> Long = SystemClock::elapsedRealtime) : TimeSource {
    @SuppressLint("NewApi") // play-services-core's minSdk is 33
    override fun read(): TimeAnchor? = try {
        val clock = SystemClock.currentNetworkTimeClock()
        val ticks = elapsedRealtime()
        TimeAnchor(clock.millis(), ticks, ERROR_MILLIS, TimeAnchor.SOURCE_NETWORK_CLOCK)
    } catch (e: Exception) { // DateTimeException until the platform has a network time
        null
    }

    companion object {
        const val ERROR_MILLIS = 5_000L
    }
}

/**
 * The system clock, only while automatic time is on (the platform then sets it from the network, the carrier or
 * GNSS). A clock the owner set by hand is never offered as trusted time.
 */
internal class AutoSystemClockSource(
    private val autoTimeEnabled: () -> Boolean,
    private val currentTimeMillis: () -> Long = System::currentTimeMillis,
    private val elapsedRealtime: () -> Long = SystemClock::elapsedRealtime,
) : TimeSource {
    override fun read(): TimeAnchor? {
        if (!autoTimeEnabled()) return null
        val ticks = elapsedRealtime()
        return TimeAnchor(currentTimeMillis(), ticks, ERROR_MILLIS, TimeAnchor.SOURCE_AUTO_SYSTEM_CLOCK)
    }

    companion object {
        const val ERROR_MILLIS = 10_000L

        fun create(context: Context) = AutoSystemClockSource({
            runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.AUTO_TIME, 0) == 1 }.getOrDefault(false)
        })
    }
}

/** The last network fix of this boot. Ticks of another boot mean nothing, so a reboot drops it. */
internal class AnchorCache(private val prefs: SharedPreferences, private val bootCount: () -> Int) {
    fun load(): TimeAnchor? {
        if (!prefs.contains(KEY_UNIX) || prefs.getInt(KEY_BOOT_COUNT, -1) != bootCount()) return null
        return TimeAnchor(
            prefs.getLong(KEY_UNIX, 0), prefs.getLong(KEY_ELAPSED, 0), prefs.getLong(KEY_ERROR, 0),
            prefs.getString(KEY_SOURCE, null) ?: TimeAnchor.SOURCE_SNTP
        )
    }

    fun store(anchor: TimeAnchor) {
        prefs.edit()
            .putInt(KEY_BOOT_COUNT, bootCount())
            .putLong(KEY_UNIX, anchor.unixEpochMillis)
            .putLong(KEY_ELAPSED, anchor.elapsedRealtimeMillis)
            .putLong(KEY_ERROR, anchor.errorMillis)
            .putString(KEY_SOURCE, anchor.source)
            .apply()
    }

    companion object {
        private const val KEY_BOOT_COUNT = "boot_count"
        private const val KEY_UNIX = "unix_epoch_millis"
        private const val KEY_ELAPSED = "elapsed_realtime_millis"
        private const val KEY_ERROR = "error_millis"
        private const val KEY_SOURCE = "source"

        fun create(context: Context) = AnchorCache(context.getSharedPreferences("trusted_time", Context.MODE_PRIVATE)) {
            runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1) }.getOrDefault(-1)
        }
    }
}

/**
 * Sends a new signal to the apps that registered for it, like Play services: registered receivers only, the
 * serialized signal under Play services' extra key (its first letter is missing there too, and clients read exactly
 * this key). Clients register with the send permission, so only Play services (here: microG) can reach them.
 */
internal class TimeSignalBroadcaster(private val context: Context) : (TimeSignalResult) -> Unit {
    override fun invoke(signal: TimeSignalResult) {
        val intent = Intent(GlobalState.ACTION_NEW_TIME_SIGNAL)
            .addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY)
            .putExtra(EXTRA_TIME_SIGNAL_RESULT, SafeParcelableSerializer.serializeToBytes(signal))
        context.sendBroadcast(intent)
    }

    companion object {
        const val EXTRA_TIME_SIGNAL_RESULT = "om.google.android.gms.time.TIME_SIGNAL_RESULT"
        const val PERMISSION_SEND_TRUSTED_TIME_SIGNAL = "com.google.android.gms.time.permission.SEND_TRUSTED_TIME_SIGNAL"
    }
}

/**
 * The time signal behind TrustedTime. A network fix from our own SNTP client is the signal; until there is one, the
 * platform's network time and then the automatically set system clock answer with larger error bounds. Answers never
 * wait for the network: a missing or old fix is refreshed in the background, and the new signal is broadcast.
 */
internal class TrustedTimeEngine(
    private val elapsedRealtime: () -> Long,
    private val networkSource: TimeSource,
    private val fallbackSources: List<TimeSource>,
    private val cache: AnchorCache,
    private val executor: Executor,
    private val onNewSignal: (TimeSignalResult) -> Unit,
) {
    private val refreshing = AtomicBoolean(false)

    @Volatile
    private var lastAttemptTicks: Long? = null

    fun globalState() = GlobalState(TICKER_ERROR_RATE_MICROS_PER_SECOND, GlobalState.ACTION_NEW_TIME_SIGNAL, CLOCK_ERROR_CONFIDENCE)

    /** The best signal now, or null when no source knows the time yet. */
    fun latestSignal(): TimeSignalResult? {
        val network = currentNetworkAnchor()
        refreshIfStale(network)
        val anchor = network ?: fallbackSources.firstNotNullOfOrNull { source ->
            runCatching { source.read() }.onFailure { Log.w(TAG, "Time source failed", it) }.getOrNull()
        }
        return anchor?.toSignal()
    }

    fun refreshIfStale() = refreshIfStale(currentNetworkAnchor())

    private fun currentNetworkAnchor(): TimeAnchor? {
        val now = elapsedRealtime()
        return cache.load()?.takeIf {
            val age = now - it.elapsedRealtimeMillis
            age in 0 until MAX_ANCHOR_AGE_MILLIS
        }
    }

    private fun refreshIfStale(network: TimeAnchor?) {
        val now = elapsedRealtime()
        if (network != null && now - network.elapsedRealtimeMillis < REFRESH_AFTER_MILLIS) return
        val last = lastAttemptTicks
        if (last != null && now - last in 0 until RETRY_AFTER_MILLIS) return
        if (!refreshing.compareAndSet(false, true)) return
        lastAttemptTicks = now
        try {
            executor.execute {
                try {
                    refreshNow()
                } finally {
                    refreshing.set(false)
                }
            }
        } catch (e: Exception) {
            refreshing.set(false)
            Log.w(TAG, "Could not start a time refresh", e)
        }
    }

    /** Takes a network fix now (blocking); a usable one replaces the cached fix and is broadcast. */
    fun refreshNow(): TimeAnchor? {
        val anchor = runCatching { networkSource.read() }.onFailure { Log.w(TAG, "Network time failed", it) }.getOrNull() ?: return null
        cache.store(anchor)
        Log.d(TAG, "New time signal from ${anchor.source}, error ${anchor.errorMillis} ms")
        runCatching { onNewSignal(anchor.toSignal()) }.onFailure { Log.w(TAG, "Could not broadcast the time signal", it) }
        return anchor
    }

    companion object {
        /**
         * Drift bound of the elapsed realtime clock, in microseconds per second (50 ppm, about 4.3 s a day). Play
         * services learns it per phone from its signals and sends none until it has; a fixed bound lets clients give
         * an error estimate from the start. Confidence 0 tells them to drop the estimate after a day.
         */
        const val TICKER_ERROR_RATE_MICROS_PER_SECOND = 50L
        const val CLOCK_ERROR_CONFIDENCE = 0
        const val REFRESH_AFTER_MILLIS = 12 * 3_600_000L
        const val MAX_ANCHOR_AGE_MILLIS = 24 * 3_600_000L
        const val RETRY_AFTER_MILLIS = 60_000L

        @Volatile
        private var instance: TrustedTimeEngine? = null

        fun get(context: Context): TrustedTimeEngine = instance ?: synchronized(this) {
            instance ?: create(context.applicationContext).also { instance = it }
        }

        private fun create(context: Context) = TrustedTimeEngine(
            elapsedRealtime = SystemClock::elapsedRealtime,
            networkSource = SntpTimeSource.create(context),
            fallbackSources = listOf(NetworkClockSource(), AutoSystemClockSource.create(context)),
            cache = AnchorCache.create(context),
            executor = Executors.newSingleThreadExecutor { Thread(it, "TrustedTime").apply { isDaemon = true } },
            onNewSignal = TimeSignalBroadcaster(context),
        )
    }
}
