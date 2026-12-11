/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.protocol

import android.os.SystemClock
import java.util.concurrent.TimeUnit

/** Remembers which apps receivers can run. */
class CastAppAvailabilityCache(
    private val maxAgeMs: Long = TimeUnit.HOURS.toMillis(1),
    private val clock: () -> Long = { SystemClock.elapsedRealtime() }
) {
    private class Entry(val available: Boolean, val time: Long)

    private val entries = HashMap<String, HashMap<String, Entry>>()

    /** Returns `null` if not known. */
    @Synchronized
    fun get(deviceId: String, appId: String): Boolean? =
        entries[deviceId]?.get(appId)?.takeIf { clock() - it.time in 0 until maxAgeMs }?.available

    @Synchronized
    fun getAll(deviceId: String, appIds: Collection<String>): Map<String, Boolean> {
        val result = LinkedHashMap<String, Boolean>()
        for (appId in appIds) get(deviceId, appId)?.let { result[appId] = it }
        return result
    }

    @Synchronized
    fun putAll(deviceId: String, availability: Map<String, Boolean>) {
        val now = clock()
        val device = entries.getOrPut(deviceId) { HashMap() }
        availability.forEach { (appId, available) -> device[appId] = Entry(available, now) }
    }

    @Synchronized
    fun remove(deviceId: String) {
        entries.remove(deviceId)
    }

    @Synchronized
    fun clear() = entries.clear()

    companion object {
        @JvmStatic
        val instance = CastAppAvailabilityCache()
    }
}
