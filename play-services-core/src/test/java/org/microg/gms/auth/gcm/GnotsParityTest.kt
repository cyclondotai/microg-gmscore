/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.auth.gcm

import google.internal.notifications.v1.AppBlockState
import google.internal.notifications.v1.GmsDeviceContext
import google.internal.notifications.v1.GmsDeviceProfile
import google.internal.notifications.v1.NotificationChannel
import google.internal.notifications.v1.NotificationImportance
import google.internal.notifications.v1.RegistrationStatus
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.microg.gms.gcm.ActionIntent
import org.microg.gms.gcm.ActionMetadata
import org.microg.gms.gcm.IntentActions
import org.microg.gms.gcm.IntentExtra
import org.microg.gms.gcm.IntentPayload
import org.microg.gms.gcm.NotificationAction
import org.microg.gms.gcm.NotificationContent
import org.microg.gms.gcm.NotificationData
import org.microg.gms.gcm.NotificationIdentifier
import org.microg.gms.gcm.UserInfo
import org.microg.gms.gcm.registeration.ChimeGmsAccount
import org.microg.gms.gcm.registeration.computeChimeRequestFingerprint
import org.microg.gms.gcm.registeration.needsChimeRegistration

/**
 * Parity tests for GNOTS field-5 (`action`) / inline-content handling and Chime fingerprint re-registration,
 * modeled directly on real stock GMS `gms.notifications.db` payloads and `GunsIntentOperation`.
 */
class GnotsParityTest {

    @Test
    fun field5OctarineIntentNotificationResolvesWithoutField8() {
        // Exact wire shape observed in live stock GMS gms.notifications.db (_id=3, _id=5):
        // no field 8 (intentActions), target in field 5.2 (action.intent.intentPayload) + field 5.1 (action.metadata).
        val securityAlert = NotificationData(
            userInfo = UserInfo(userId = "1234567890"),
            identifier = NotificationIdentifier(uniqueId = "sec-alert-1"),
            content = NotificationContent(
                title = "Security alert",
                accountName = "owner@example.com",
                description = "New sign-in on Linux",
            ),
            action = NotificationAction(
                metadata = ActionMetadata(actionUrl = "https://myaccount.google.com/notifications", value_ = true),
                intent = ActionIntent(
                    intentPayload = IntentPayload(
                        className = "com.google.android.gms.octarine.ui.OctarineWebviewActivity",
                        action = "com.google.android.gms.octarine.VIEW",
                        launchType = 1,
                        extras = listOf(
                            IntentExtra(key = "extra.accountName", value_ = "owner@example.com"),
                            IntentExtra(key = "extra.url", value_ = "https://myaccount.google.com/notifications"),
                        ),
                    )
                ),
            ),
        )

        val target = resolveGnotsTarget(securityAlert)
        assertTrue(target is GnotsTarget.PromptIntent)
        target as GnotsTarget.PromptIntent
        assertFalse("Field-5 security alerts must not auto-steal foreground focus", target.autoOpen)
        assertEquals(
            listOf(
                "extra.accountName" to "owner@example.com",
                "extra.url" to "https://myaccount.google.com/notifications",
            ),
            target.extras,
        )
    }

    @Test
    fun field5UrlOnlyNotificationResolvesToUrlTarget() {
        val urlAlert = NotificationData(
            content = NotificationContent(title = "Review activity", description = "Check recent sign-in"),
            action = NotificationAction(
                metadata = ActionMetadata(actionUrl = "https://security.google.com/settings", value_ = true),
            ),
        )
        val target = resolveGnotsTarget(urlAlert)
        assertEquals(GnotsTarget.Url("https://security.google.com/settings", useWebView = true), target)
        assertEquals("Review activity" to "Check recent sign-in", resolveNotificationText(urlAlert.content!!))
    }

    @Test
    fun field8PrimaryPayloadPromptKeepsAutoOpenTrue() {
        val signInPrompt = NotificationData(
            content = NotificationContent(accountName = "Trying to sign in?", description = "Tap to confirm"),
            intentActions = IntentActions(
                primaryPayload = IntentPayload(
                    extras = listOf(IntentExtra(key = "extra.url", value_ = "https://accounts.google.com/prompt")),
                )
            ),
        )
        val target = resolveGnotsTarget(signInPrompt)
        assertTrue(target is GnotsTarget.PromptIntent)
        assertTrue((target as GnotsTarget.PromptIntent).autoOpen)
    }

    @Test
    fun emptyTargetNotificationReturnsNull() {
        val empty = NotificationData(content = NotificationContent(title = "Nothing"))
        assertNull(resolveGnotsTarget(empty))
    }

    @Test
    fun inlineContentPushShowsDirectlyWithoutFetchRoundTrip() {
        val inlinePush = NotificationData(
            userInfo = UserInfo(userId = "u-1"),
            identifier = NotificationIdentifier(uniqueId = "inline-1"),
            content = NotificationContent(accountName = "Trying to sign in?", description = "Confirm"),
            intentActions = IntentActions(
                primaryPayload = IntentPayload(extras = listOf(IntentExtra(key = "k", value_ = "v")))
            ),
        )
        var fetchCalls = 0
        var shownCount = 0
        val events = mutableListOf<String>()
        val route = TwoStepRoute<String>(
            diagnostics = TwoStepDiagnostics { events.add(it) },
            enabled = { true },
            accounts = { listOf("owner@example.com" to "u-1") },
            fetch = { _, _ -> fetchCalls++; GnotsFetch(emptyList(), null) },
            setReadState = { _, _, _ -> },
            show = { _, _, _ -> shownCount++; ShowOutcome(ShowResult.SHOWN) },
            dismiss = { 0 },
            retireOlder = { 0 },
            decodeBase64 = { it.decodeBase64()!!.toByteArray() },
        )
        route.route(
            gcmBody = GMS_GCM_NOTIFICATIONS,
            payload = inlinePush.encode().toByteString().base64Url(),
            pushTimeMillis = 1_797_000_000_000L,
        )
        assertEquals(0, fetchCalls)
        assertEquals(1, shownCount)
        assertTrue(events.any { it.startsWith("event=shown ") })
    }

    @Test
    fun chimeFingerprintChangeTriggersReRegistrationForRegisteredAccount() {
        val ctx1 = GmsDeviceContext(
            languageTag = "en-US",
            timeZoneId = "America/Los_Angeles",
            gmsDeviceProfile = GmsDeviceProfile(
                versionName = "26.45.31",
                appBlockState = AppBlockState.ALLOWED,
                channels = listOf(
                    NotificationChannel(channelId = "gcm_notification", importance = NotificationImportance.IMPORTANCE_HIGH)
                ),
            ),
        )
        val ctx2 = ctx1.copy(
            gmsDeviceProfile = ctx1.gmsDeviceProfile!!.copy(
                channels = listOf(
                    NotificationChannel(channelId = "gcm_notification", importance = NotificationImportance.IMPORTANCE_NONE)
                )
            )
        )
        val fp1 = computeChimeRequestFingerprint("iid:reg1", ctx1, 0L)
        val fp2 = computeChimeRequestFingerprint("iid:reg1", ctx2, 0L)
        val fpRegChanged = computeChimeRequestFingerprint("iid:reg2", ctx1, 0L)
        assertNotEquals(fp1, fp2)
        assertNotEquals(fp1, fpRegChanged)

        val stored = ChimeGmsAccount(
            id = "1",
            accountName = "owner@example.com",
            representativeTargetId = "target-1",
            registrationStatus = RegistrationStatus.STATUS_REGISTERED,
            obfuscatedGaiaId = "gaia-1",
            updatedAt = 1000L,
            requestHash = fp1,
        )
        assertFalse(needsChimeRegistration(stored, now = 2000L, explicit = false, currentRequestHash = fp1))
        assertTrue(needsChimeRegistration(stored, now = 2000L, explicit = false, currentRequestHash = fp2))
        assertTrue(needsChimeRegistration(stored, now = 2000L, explicit = false, currentRequestHash = fpRegChanged))
    }
}
