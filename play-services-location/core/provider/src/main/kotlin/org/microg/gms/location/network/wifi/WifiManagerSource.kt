/*
 * SPDX-FileCopyrightText: 2023 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.location.network.wifi

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.ScanResult
import android.net.wifi.WifiManager
import android.os.SystemClock
import android.os.WorkSource
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService

class WifiManagerSource(private val context: Context, private val callback: WifiDetailsCallback) : BroadcastReceiver(), WifiDetailsSource {
    private val stateLock = Any()
    private var registered = false
    private var activeScanStartedElapsedMs = 0L

    @SuppressLint("MissingPermission")
    override fun onReceive(context: Context, intent: Intent) {
        try {
            val now = SystemClock.elapsedRealtime()
            val passive = synchronized(stateLock) {
                val activeInFlight = activeScanStartedElapsedMs > 0L && now - activeScanStartedElapsedMs < ACTIVE_SCAN_GRACE_MS
                if (activeInFlight) {
                    activeScanStartedElapsedMs = 0L
                    false
                } else {
                    true
                }
            }
            val wifis = this.context.getSystemService<WifiManager>()?.scanResults
                .orEmpty()
                .filter { it.BSSID != null }
                .map(ScanResult::toWifiDetails)
            callback.onWifiDetailsAvailable(wifis, passive = passive)
        } catch (e: Exception) {
            Log.w(org.microg.gms.location.network.TAG, e)
        }
    }

    override fun enable() {
        synchronized(stateLock) {
            if (registered) return
            ContextCompat.registerReceiver(
                context,
                this,
                IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            registered = true
        }
    }

    override fun disable() {
        synchronized(stateLock) {
            if (!registered) return
            registered = false
            activeScanStartedElapsedMs = 0L
        }
        runCatching { context.unregisterReceiver(this) }
    }

    @SuppressLint("MissingPermission")
    override fun getCachedScanResults(): List<WifiDetails> {
        return runCatching {
            context.getSystemService<WifiManager>()?.scanResults
                .orEmpty()
                .filter { it.BSSID != null }
                .map(ScanResult::toWifiDetails)
        }.getOrDefault(emptyList())
    }

    @Suppress("DEPRECATION")
    override fun startScan(workSource: WorkSource?) {
        synchronized(stateLock) {
            activeScanStartedElapsedMs = SystemClock.elapsedRealtime()
        }
        val started = runCatching {
            context.getSystemService<WifiManager>()?.startScan() == true
        }.getOrDefault(false)
        if (!started) {
            synchronized(stateLock) {
                activeScanStartedElapsedMs = 0L
            }
            // There will be no completion broadcast to close the scan's wake lease.
            callback.onWifiDetailsAvailable(emptyList(), passive = false)
        }
    }

    companion object {
        private const val ACTIVE_SCAN_GRACE_MS = 10_000L
    }
}
