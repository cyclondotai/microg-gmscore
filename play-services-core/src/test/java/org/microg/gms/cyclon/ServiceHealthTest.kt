/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.cyclon

import org.junit.Assert.*
import org.junit.Test

class ServiceHealthTest {
    @Test fun disabledPushDominatesUnreadableConnection() {
        assertEquals(HealthState.OFF, pushHealth(false, null).state)
        assertEquals(unknownHealth, pushHealth(null, true))
    }
    @Test fun enabledPushNeedsAnObservedConnection() {
        assertEquals(HealthState.ATTENTION, pushHealth(true, false).state)
        assertEquals(HealthState.CONNECTED, pushHealth(true, true).state)
        assertEquals(unknownHealth, pushHealth(true, null))
    }
    @Test fun optionalContactsAreOffAndFailuresAreUnknown() {
        assertEquals(HealthReason.NO_ACCOUNTS, contactsHealth(emptyList(), true).reason)
        assertEquals(HealthState.OFF, contactsHealth(listOf(account(false, "authorization", 123)), true).state)
        assertEquals(unknownHealth, contactsHealth(null, true))
    }
    @Test fun oneSuccessfulAccountDoesNotHideAnotherFirstSync() {
        val reading = contactsHealth(listOf(account(true, "success", 123), account(true, "", 0)), true)
        assertEquals(HealthReason.SYNC_PENDING, reading.reason)
        assertNull(reading.lastSuccessAt)
    }
    @Test fun oldestSuccessAndAnyActiveFailureWin() {
        val accounts = listOf(account(true, "success", 456), account(true, "success", 123))
        assertEquals(123L, contactsHealth(accounts, true).lastSuccessAt)
        assertEquals(HealthReason.AUTHORIZATION, contactsHealth(accounts + account(true, "authorization", 999), true).reason)
        assertEquals(123L, contactsHealth(accounts + account(true, "authorization", 999), true).lastSuccessAt)
    }
    @Test fun pausedSchedulingIsNotAnAuthFailure() {
        assertEquals(HealthReason.SYNC_PAUSED, contactsHealth(listOf(account(true, "authorization", 123)), false).reason)
        assertEquals(123L, contactsHealth(listOf(account(true, "authorization", 123)), false).lastSuccessAt)
        assertEquals(HealthState.PAUSED, contactsHealth(listOf(account(true, "success", 123).copy(scheduled = false)), true).state)
        assertEquals(unknownHealth, contactsHealth(listOf(account(true, "success", 123).copy(scheduled = null)), true))
    }
    @Test fun enabledContactsNeedPermissionButDisabledContactsDoNot() {
        assertEquals(HealthReason.CONTACT_PERMISSION, contactsHealth(listOf(account(true, "success", 123)), true, false).reason)
        assertEquals(HealthState.OFF, contactsHealth(listOf(account(false, "", 0)), true, false).state)
    }
    // CYC-2073: the Google Calendar app's own adapter keeps the calendar in sync; ours' permission and status do not apply.
    @Test fun calendarSyncedByGoogleCalendarIsReadyNotOffOrFailing() {
        val reading = calendarHealth(listOf(account(true, "authorization", 0)), true, false, googleSyncing = true)
        assertEquals(HealthReading(HealthState.READY, HealthReason.GOOGLE_CALENDAR), reading)
        assertEquals(HealthReason.NO_ACCOUNTS, calendarHealth(emptyList(), true, true, googleSyncing = true).reason)
        // Android's switch per account is that adapter's too: every account off is off, and master sync off pauses it.
        assertEquals(HealthReading(HealthState.OFF, HealthReason.DISABLED),
            calendarHealth(listOf(account(false, "success", 1), account(false, "", 0)), true, true, googleSyncing = true))
        assertEquals(HealthState.PAUSED, calendarHealth(listOf(account(true, "success", 1)), false, true, googleSyncing = true).state)
        assertEquals(HealthReason.CALENDAR_PERMISSION, calendarHealth(listOf(account(true, "success", 1)), true, false, googleSyncing = false).reason)
        assertTrue(ServiceHealthSnapshot(calendar = reading, servicesVersionCode = 1, androidApi = 35).diagnosticReport()
            .contains("calendar=ready; code=google_calendar"))
    }
    // Aside is not yet "kept in sync by Google Calendar": until its adapter has written every account with sync on (or the
    // hand-over is unfinished) the calendar is pending; unreadable evidence keeps the Google Calendar reading.
    @Test fun calendarAsideIsPendingUntilGoogleCalendarHasSynced() {
        val accounts = listOf(account(true, "success", 1))
        assertEquals(HealthReading(HealthState.READY, HealthReason.SYNC_PENDING),
            calendarHealth(accounts, true, true, googleSyncing = true, googleSynced = false))
        assertEquals(HealthReason.GOOGLE_CALENDAR, calendarHealth(accounts, true, true, googleSyncing = true, googleSynced = true).reason)
        assertEquals(HealthReason.GOOGLE_CALENDAR, calendarHealth(accounts, true, true, googleSyncing = true, googleSynced = null).reason)
        assertEquals(HealthState.PAUSED, calendarHealth(accounts, false, true, googleSyncing = true, googleSynced = false).state)
        assertEquals(HealthState.OFF, calendarHealth(listOf(account(false, "", 0)), true, true, googleSyncing = true, googleSynced = false).state)
    }
    @Test fun locationReadyDoesNotClaimAMeasuredPosition() {
        assertEquals(HealthState.OFF, locationHealth(false, true, true).state)
        assertEquals(HealthState.OFF, locationHealth(true, false, null).state)
        assertEquals(HealthReason.LOCATION_PERMISSION, locationHealth(true, true, false).reason)
        assertEquals(HealthReason.LOCATION_READY, locationHealth(true, true, true).reason)
        assertEquals(unknownHealth, locationHealth(true, null, true))
    }
    @Test fun registrationIsARecordedCheckinNotCertification() {
        assertEquals(HealthState.OFF, registrationHealth(false, 123).state)
        assertEquals(HealthReason.REGISTRATION_PENDING, registrationHealth(true, 0).reason)
        assertEquals(123L, registrationHealth(true, 123).lastSuccessAt)
        assertEquals(unknownHealth, registrationHealth(true, null))
    }
    @Test fun serverTextCannotEnterDiagnosticReport() {
        val privateError = "user@example.com token=secret latitude=37.4 https://private.endpoint/?key=secret"
        val reading = contactsHealth(listOf(account(true, privateError, 123)), true)
        val report = ServiceHealthSnapshot(contacts = reading, observedAt = 456,
            servicesVersionCode = 252432038, androidApi = 36).diagnosticReport()
        assertEquals(unknownHealth, reading)
        assertFalse(report.contains(privateError))
        assertFalse(report.contains("secret"))
        assertFalse(report.contains("@"))
        assertFalse(report.contains("https://"))
        assertTrue(report.contains("contacts=unknown; code=unreadable"))
        assertTrue(report.length < 2048)
    }
    private fun account(enabled: Boolean, status: String, success: Long) =
        ContactHealthObservation(enabled, true, contactHealthReason(status), success)
    @Test fun optionalCalendarHasSeparatePermissionAndPrivateReport() {
        assertEquals(HealthState.OFF, calendarHealth(emptyList(),true,false).state)
        // A partial calendar sync (skipped unreadable events) needs attention, keeps its last success and ranks below errors.
        assertEquals(HealthReason.SYNC_PARTIAL, contactHealthReason("partial"))
        val partial = calendarHealth(listOf(account(true,"partial",123)),true,true)
        assertEquals(HealthState.ATTENTION, partial.state); assertEquals(HealthReason.SYNC_PARTIAL, partial.reason); assertEquals(123L, partial.lastSuccessAt)
        assertEquals(HealthReason.NETWORK, calendarHealth(listOf(account(true,"partial",123), account(true,"network",123)),true,true).reason)
        assertEquals(HealthReason.CALENDAR_PERMISSION, calendarHealth(listOf(account(true,"success",123)),true,false).reason)
        assertEquals(HealthState.PAUSED, calendarHealth(listOf(account(true,"success",123)),false,true).state)
        assertTrue(ServiceHealthSnapshot(servicesVersionCode=252432039,androidApi=36,
            calendar=calendarHealth(listOf(account(true,"success",123)),true,true)).diagnosticReport().contains("calendar=ready; code=sync_success"))
    }
}
