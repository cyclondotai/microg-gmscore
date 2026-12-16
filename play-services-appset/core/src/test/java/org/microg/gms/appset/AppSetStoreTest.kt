/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package org.microg.gms.appset

import android.content.Intent
import android.net.Uri
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class AppSetStoreTest {
    private val app = RuntimeEnvironment.getApplication()

    private fun get(pkg: String, installed: Long = 1, date: String = "2024-01-31"): String =
        AppSetStore.get(app, pkg, installed, 12000, Instant.parse("${date}T00:00:00Z").toEpochMilli())

    @Test fun applicationAndInstallationBoundaries() {
        val id = get("a.test")
        assertTrue(id != get("b.test"))
        assertTrue(id == get("a.test"))
        assertTrue(id != get("a.test", installed = 2))
    }

    @Test fun thirteenMonthsOfInactivityAreMeasuredFromMostRecentAccess() {
        val active = get("active.test")
        assertTrue(active == get("active.test", date = "2025-02-24"))
        assertTrue(active == get("active.test", date = "2025-02-25"))
        val inactive = get("inactive.test")
        assertTrue(inactive != get("inactive.test", date = "2025-02-25"))
    }

    @Test fun uninstallRemovesOnlyTheUninstalledAppAndReplacementKeepsItsId() {
        val receiver = AppSetPackageRemovedReceiver()
        val id = get("removed.test")
        val other = get("other.test")
        val intent = Intent(Intent.ACTION_PACKAGE_FULLY_REMOVED, Uri.parse("package:removed.test"))
        receiver.onReceive(app, intent.putExtra(Intent.EXTRA_REPLACING, true))
        assertTrue(id == get("removed.test"))
        receiver.onReceive(app, intent.putExtra(Intent.EXTRA_REPLACING, false))
        assertTrue(id != get("removed.test"))
        assertTrue(other == get("other.test"))
    }

    @Test fun accessThrottleAndClockRollbackDoNotShortenTheLifetime() {
        val day = TimeUnit.DAYS.toMillis(1)
        fun at(time: Long) = AppSetStore.get(app, "daily.test", 12, 12000, time)
        val first = at(day)
        assertTrue(first == at(0))
        assertTrue(first == at(2 * day - 1))
        assertTrue(first != at(391 * day + 1))
        val replacement = at(392 * day + 1)
        assertTrue(replacement == at(782 * day + 1))
        assertTrue(replacement != AppSetStore.get(app, "daily.test", 12, 12001, 782 * day + 1))
    }

    @Test fun concurrentFirstAccessAgreesAndTruncatedStateRecovers() {
        val workers = Executors.newFixedThreadPool(4)
        val ids = try {
            List(12) { workers.submit<String> { get("concurrent.test") } }
                .map { it.get(10, TimeUnit.SECONDS) }
        } finally {
            workers.shutdownNow()
        }
        assertEquals(1, ids.toSet().size)
        File(app.noBackupFilesDir, "appset-concurrent.test").writeBytes(byteArrayOf(1))
        val replacement = get("concurrent.test")
        assertTrue(replacement != ids.first())
        assertTrue(replacement == get("concurrent.test"))
    }
}
