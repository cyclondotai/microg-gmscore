/*
 * SPDX-FileCopyrightText: 2023 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.location.network.wifi

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.net.wifi.ScanResult
import android.net.wifi.WifiManager
import android.net.wifi.WifiScanner
import android.os.Build.VERSION.SDK_INT
import android.os.SystemClock
import android.os.WorkSource
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import org.microg.gms.location.network.TAG

@SuppressLint("WrongConstant")
class WifiScannerSource(private val context: Context, private val callback: WifiDetailsCallback) : WifiDetailsSource {
    private val stateLock = Any()
    private var passiveListenerRegistered = false
    private var activeScanListener: WifiScanner.ScanListener? = null
    private var activeScanStartedElapsedMs = 0L
    private var lastActiveDeliveryElapsedMs = 0L
    private var lastActiveScanMaxTimestampMs = 0L

    private val passiveScanListener = object : WifiScanner.ScanListener {
        override fun onSuccess() {
            Log.d(TAG, "Passive WifiScanner listener registered")
        }

        override fun onFailure(reason: Int, description: String?) {
            Log.d(TAG, "Passive WifiScanner listener failed: $reason $description")
            synchronized(stateLock) {
                passiveListenerRegistered = false
            }
        }

        @Deprecated("Not supported on all devices")
        override fun onPeriodChanged(periodInMs: Int) = Unit

        override fun onResults(results: Array<out WifiScanner.ScanData>) {
            val wifis = results.flatMap { it.results.toList() }
                .filter { it.BSSID != null }
                .map(ScanResult::toWifiDetails)
            if (wifis.isEmpty()) return
            val maxScanElapsed = wifis.maxOfOrNull { it.elapsedRealtimeMillis ?: 0L } ?: 0L
            val now = SystemClock.elapsedRealtime()
            val duplicateOfActive = synchronized(stateLock) {
                val activeInFlight = activeScanListener != null && now - activeScanStartedElapsedMs < ACTIVE_SCAN_GRACE_MS
                val recentlyDeliveredActive = now - lastActiveDeliveryElapsedMs < ACTIVE_DEDUP_WINDOW_MS &&
                    (maxScanElapsed == 0L || maxScanElapsed == lastActiveScanMaxTimestampMs)
                activeInFlight || recentlyDeliveredActive
            }
            if (duplicateOfActive) return
            callback.onWifiDetailsAvailable(wifis, passive = true)
        }

        override fun onFullResult(fullScanResult: ScanResult) = Unit
    }

    override fun enable() {
        val scanner = context.getSystemService("wifiscanner") as? WifiScanner ?: return
        synchronized(stateLock) {
            if (passiveListenerRegistered) return
            val registered = runCatching {
                if (SDK_INT >= 30) {
                    scanner.registerScanListener(context.mainExecutor, passiveScanListener)
                } else {
                    scanner.registerScanListener(passiveScanListener)
                }
                true
            }.onFailure {
                Log.d(TAG, "Unable to register passive WifiScanner listener: ${it.message}")
            }.getOrDefault(false)
            passiveListenerRegistered = registered
        }
    }

    override fun disable() {
        val scanner = context.getSystemService("wifiscanner") as? WifiScanner
        val listenerToStop: WifiScanner.ScanListener?
        val unregisterPassive: Boolean
        synchronized(stateLock) {
            listenerToStop = activeScanListener
            activeScanListener = null
            activeScanStartedElapsedMs = 0L
            unregisterPassive = passiveListenerRegistered
            passiveListenerRegistered = false
        }
        if (scanner != null) {
            if (unregisterPassive) {
                runCatching { scanner.unregisterScanListener(passiveScanListener) }
            }
            if (listenerToStop != null) {
                runCatching { scanner.stopScan(listenerToStop) }
            }
        }
    }

    @SuppressLint("MissingPermission")
    override fun getCachedScanResults(): List<WifiDetails> {
        val scannerResults = runCatching {
            (context.getSystemService("wifiscanner") as? WifiScanner)?.getSingleScanResults()
        }.getOrNull()
        val rawResults = if (!scannerResults.isNullOrEmpty()) {
            scannerResults
        } else {
            runCatching {
                context.getSystemService<WifiManager>()?.scanResults
            }.getOrNull().orEmpty()
        }
        // Preserve authentic hardware scan timestamps without fabricating a current-time entry.
        return rawResults.filter { it.BSSID != null }.map(ScanResult::toWifiDetails)
    }

    override fun startScan(workSource: WorkSource?) {
        val scanner = context.getSystemService("wifiscanner") as? WifiScanner
        if (scanner == null) {
            failed = true
            callback.onWifiSourceFailed()
            return
        }
        val listener = object : WifiScanner.ScanListener {
            override fun onSuccess() {
                Log.d(TAG, "WifiScanner active scan started")
                failed = false
            }

            override fun onFailure(reason: Int, description: String?) {
                Log.d(TAG, "WifiScanner active scan failed $reason $description")
                synchronized(stateLock) {
                    if (activeScanListener === this) {
                        activeScanListener = null
                        activeScanStartedElapsedMs = 0L
                    }
                }
                failed = true
                callback.onWifiSourceFailed()
            }

            @Deprecated("Not supported on all devices")
            override fun onPeriodChanged(periodInMs: Int) {
                Log.d(TAG, "WifiScanner onPeriodChanged $periodInMs")
            }

            override fun onResults(results: Array<out WifiScanner.ScanData>) {
                val wifis = results.flatMap { it.results.toList() }
                    .filter { it.BSSID != null }
                    .map(ScanResult::toWifiDetails)
                    .toMutableList()

                // Some devices may have incomplete scan data to preserve battery. Ironically, this may even result
                // in the actively connected wifi being missing from the results. Add them manually to ensure local
                // moving wifi location works properly
                if (SDK_INT >= 31) {
                    @Suppress("DEPRECATION")
                    val connectedWifi = context.getSystemService<WifiManager>()?.connectionInfo?.toWifiDetails()
                    if (connectedWifi != null && wifis.none { it.macClean == connectedWifi.macClean }) {
                        wifis += connectedWifi
                    }
                }

                val maxScanElapsed = wifis.maxOfOrNull { it.elapsedRealtimeMillis ?: 0L } ?: 0L
                synchronized(stateLock) {
                    if (activeScanListener === this) {
                        activeScanListener = null
                        activeScanStartedElapsedMs = 0L
                    }
                    lastActiveDeliveryElapsedMs = SystemClock.elapsedRealtime()
                    lastActiveScanMaxTimestampMs = maxScanElapsed
                }

                callback.onWifiDetailsAvailable(wifis, passive = false)
            }

            override fun onFullResult(fullScanResult: ScanResult) = Unit
        }
        synchronized(stateLock) {
            activeScanListener = listener
            activeScanStartedElapsedMs = SystemClock.elapsedRealtime()
        }
        try {
            scanner.startScan(WifiScanner.ScanSettings().apply {
                band = WifiScanner.WIFI_BAND_BOTH
            }, listener, workSource)
        } catch (e: Exception) {
            synchronized(stateLock) {
                if (activeScanListener === listener) {
                    activeScanListener = null
                    activeScanStartedElapsedMs = 0L
                }
            }
            Log.w(TAG, "WifiScanner.startScan failed", e)
            failed = true
            callback.onWifiSourceFailed()
        }
    }

    companion object {
        private const val ACTIVE_SCAN_GRACE_MS = 10_000L
        private const val ACTIVE_DEDUP_WINDOW_MS = 1_500L

        private var failed = false
        fun isSupported(context: Context): Boolean {
            return SDK_INT >= 26 && !failed && (context.getSystemService("wifiscanner") as? WifiScanner) != null && ContextCompat.checkSelfPermission(context, Manifest.permission.LOCATION_HARDWARE) == PERMISSION_GRANTED
        }
    }
}
