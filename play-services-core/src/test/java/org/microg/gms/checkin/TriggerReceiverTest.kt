/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.checkin

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.MatrixCursor
import android.net.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.gservices.DatabaseHelper
import org.microg.gms.settings.SettingsContract
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowNetworkInfo

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [TriggerReceiverTest.Connectivity::class])
class TriggerReceiverTest {
    @Implements(ConnectivityManager::class)
    class Connectivity {
        companion object {
            var connected = false
            var physicalInternet = false
            val registered = mutableSetOf<PendingIntent>()
            var registrations = 0
        }
        @Implementation fun getActiveNetworkInfo(): NetworkInfo? =
            if (connected) ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED, ConnectivityManager.TYPE_WIFI, 0, true, NetworkInfo.State.CONNECTED)
            else null // UID blocked / offline
        @Implementation fun getActiveNetwork(): Network? = if (physicalInternet) Network::class.java.getDeclaredConstructor(Int::class.javaPrimitiveType).apply { isAccessible = true }.newInstance(100) else null
        @Implementation fun getNetworkCapabilities(network: Network?): NetworkCapabilities? =
            if (network == null) null else NetworkCapabilities().apply { NetworkCapabilities::class.java.getMethod("addCapability", Int::class.javaPrimitiveType).invoke(this, NetworkCapabilities.NET_CAPABILITY_INTERNET) }
        @Implementation fun registerNetworkCallback(request: NetworkRequest, intent: PendingIntent) {
            registrations++; registered.add(intent)
        }
        @Implementation fun unregisterNetworkCallback(intent: PendingIntent) { registered.remove(intent) }
    }
    class Preferences : ContentProvider() {
        var enabled = 1
        var androidId = 0L
        var lastCheckin = 0L
        var digest = SettingsContract.CheckIn.INITIAL_DIGEST
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?) =
            MatrixCursor(projection!!).apply {
                addRow(projection.map {
                    when (it) {
                        SettingsContract.CheckIn.ENABLED -> enabled
                        SettingsContract.CheckIn.ANDROID_ID -> androidId
                        SettingsContract.CheckIn.LAST_CHECK_IN -> lastCheckin
                        SettingsContract.CheckIn.DIGEST -> digest
                        else -> "0"
                    }
                })
            }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
    }
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var prefs: Preferences
    @Before fun setup() {
        prefs = Preferences()
        ShadowContentResolver.registerProviderInternal(SettingsContract.getAuthority(context), prefs)
        Connectivity.connected = false
        Connectivity.registered.clear(); Connectivity.registrations = 0; Connectivity.physicalInternet = false
        TriggerReceiver.networkRetry.reset()
    }
    @Test fun immediateAvailabilityRetiresWaitInsteadOfRegisteringAgain() {
        val receiver = TriggerReceiver()
        receiver.onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertEquals(1, Connectivity.registrations)
        assertEquals(1, Connectivity.registered.size)
        repeat(20) { receiver.onReceive(context, Intent(TriggerReceiver.ACTION_NETWORK)) }
        assertEquals(1, Connectivity.registrations)
        assertTrue(Connectivity.registered.isEmpty())
        val alarms = shadowOf(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager).scheduledAlarms
        assertEquals(1, alarms.size)
        assertEquals(TriggerReceiver.ACTION_RETRY, shadowOf(alarms.single().operation).savedIntent.action)
    }
    @Test fun physicalNetworkBlockedByUidPolicyUsesAlarmWithoutNetworkWait() {
        Connectivity.physicalInternet = true
        repeat(20) { TriggerReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED)) }
        assertEquals(0, Connectivity.registrations)
        assertEquals(1, shadowOf(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager).scheduledAlarms.size)
    }

    @Test fun packageUpdateAndBootForceImmediateResyncForAlreadyAffectedPhone() {
        prefs.androidId = 1234567890123456789L
        prefs.lastCheckin = System.currentTimeMillis() - 60_000L
        prefs.digest = "1-already-synced"
        Connectivity.connected = true

        for (action in listOf(Intent.ACTION_MY_PACKAGE_REPLACED, Intent.ACTION_BOOT_COMPLETED)) {
            TriggerReceiver().onReceive(context, Intent(action))
            val started = shadowOf(RuntimeEnvironment.getApplication()).nextStartedService
            assertNotNull("Expected CheckinService start for $action", started)
            assertEquals(CheckinService::class.java.name, started.component?.className)
            assertTrue("Expected force=true for $action", started.getBooleanExtra(CheckinService.EXTRA_FORCE_CHECKIN, false))
        }
    }

    @Test fun healthyPhoneSkipsImmediateCheckinOnPackageUpdate() {
        prefs.androidId = 1234567890123456789L
        prefs.lastCheckin = System.currentTimeMillis() - 60_000L
        prefs.digest = "1-already-synced"
        Connectivity.connected = true
        val db = DatabaseHelper(context)
        try {
            db.put("main", ContentValues().apply {
                put("name", "android_id")
                put("value", prefs.androidId.toString())
            })
        } finally {
            db.close()
        }

        TriggerReceiver().onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        assertNull(shadowOf(RuntimeEnvironment.getApplication()).nextStartedService)
    }

    @Test fun offlinePackageUpdateWaitsForNetworkWithoutForcingOfflineCheckin() {
        prefs.androidId = 1234567890123456789L
        prefs.lastCheckin = System.currentTimeMillis() - 60_000L
        prefs.digest = "1-already-synced"
        Connectivity.connected = false

        TriggerReceiver().onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        assertNull(shadowOf(RuntimeEnvironment.getApplication()).nextStartedService)
        assertEquals(1, Connectivity.registrations)
    }

    @Test fun resyncDoesNotBypassDisabledCheckin() {
        prefs.enabled = 0
        prefs.androidId = 1234567890123456789L
        prefs.lastCheckin = System.currentTimeMillis() - 60_000L
        prefs.digest = "1-already-synced"
        Connectivity.connected = true

        TriggerReceiver().onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        assertNull(shadowOf(RuntimeEnvironment.getApplication()).nextStartedService)
    }

    @Test fun nonUpdateTriggerUsesMinCheckinIntervalWhileResyncIsPending() {
        prefs.androidId = 1234567890123456789L
        prefs.digest = "1-already-synced"
        Connectivity.connected = true

        // Within 3h MIN_CHECKIN_INTERVAL: skipped to avoid retry storms, and reschedules a broadcast alarm for TriggerReceiver.
        prefs.lastCheckin = System.currentTimeMillis() - 60_000L
        TriggerReceiver().onReceive(context, Intent(TriggerReceiver.ACTION_NETWORK))
        assertNull(shadowOf(RuntimeEnvironment.getApplication()).nextStartedService)
        val alarms = shadowOf(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager).scheduledAlarms
        assertEquals(1, alarms.size)
        val pending = shadowOf(alarms.single().operation)
        assertTrue("Scheduled checkin alarm must deliver a broadcast to TriggerReceiver", pending.isBroadcastIntent)
        assertEquals(TriggerReceiver::class.java.name, pending.savedIntent.component?.className)
        assertTrue(
            "Expected reschedule within resync window (~3h), got ${alarms.single().triggerAtTime - System.currentTimeMillis()}ms",
            alarms.single().triggerAtTime <= System.currentTimeMillis() + CheckinService.BACKUP_CHECKIN_DELAY + 60_000L,
        )

        // Past 3h MIN_CHECKIN_INTERVAL (still within 12h REGULAR_CHECKIN_INTERVAL): starts CheckinService.
        prefs.lastCheckin = System.currentTimeMillis() - CheckinManager.MIN_CHECKIN_INTERVAL - 60_000L
        TriggerReceiver().onReceive(context, Intent(TriggerReceiver.ACTION_NETWORK))
        val started = shadowOf(RuntimeEnvironment.getApplication()).nextStartedService
        assertNotNull(started)
        assertEquals(CheckinService::class.java.name, started.component?.className)
        assertFalse(started.getBooleanExtra(CheckinService.EXTRA_FORCE_CHECKIN, true))
    }
}
