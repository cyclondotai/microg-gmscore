/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.contactkeys

import android.Manifest
import android.content.pm.PackageManager
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.TextView
import com.google.android.gms.R
import com.google.android.gms.contactkeys.E2eeContactKeyParcelable.VERIFICATION_STATE_UNVERIFIED
import com.google.android.gms.contactkeys.E2eeContactKeyParcelable.VERIFICATION_STATE_VERIFICATION_FAILED
import com.google.android.gms.contactkeys.E2eeContactKeyParcelable.VERIFICATION_STATE_VERIFIED
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Bob is the contact (lookup key lk-bob); the fake scanner sees the code his phone shows. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [KeyVerifierResourcesShadow::class])
class ScanQrCodeActivityTest {
    private val environment = KeyVerifierTestEnvironment()
    private val store = environment.store
    private val app = RuntimeEnvironment.getApplication()

    @Before
    fun camera() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_CAMERA_ANY, true)
        shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
    }

    @After
    fun close() = environment.close()

    private fun launch(lookupKey: String? = "lk-bob", packageName: String? = null, account: String? = null) =
        Robolectric.buildActivity(ScanQrCodeActivity::class.java, KeyVerifierRoutes.scanIntent(app, lookupKey, packageName, account)).setup()

    private fun storeBob(device: String = DEVICE, keyValue: ByteArray = key(1), lookupKey: String = "lk-bob") =
        store.upsertAccountKey(MESSAGES, device, BOB, keyValue, listOf(contact(lookupKey)))

    private fun state(device: String = DEVICE, account: String = BOB) =
        store.accountKeys(MESSAGES, listOf(account)).single { it.deviceId == device }.localVerificationState

    private fun ScanQrCodeActivity.status() = viewWithTag<TextView>(KeyVerifierTags.STATUS).text.toString()

    @Test
    fun scanningTheContactsCodeVerifiesTheirKeys() {
        storeBob()
        val listener = RecordingListener()
        environment.listeners.register(MESSAGES, listOf(BOB), listener)
        val activity = launch().get()
        val scanner = environment.scanners.single()
        assertTrue(scanner.started)
        assertEquals(View.VISIBLE, activity.viewWithTag<View>(KeyVerifierTags.SCANNER).visibility)
        scanner.sees(codeText(theirKey(DEVICE, BOB, key(1))))
        assertEquals(VERIFICATION_STATE_VERIFIED, state())
        assertEquals(app.getString(R.string.contactkeys_verifier_scan_verified), activity.status())
        assertEquals(2, listener.updates.size)
        assertEquals(VERIFICATION_STATE_VERIFIED, listener.updates.last().single().localVerificationState)
    }

    @Test
    fun aChangedKeyFails() {
        storeBob()
        val activity = launch().get()
        environment.scanners.single().sees(codeText(theirKey(DEVICE, BOB, key(2))))
        assertEquals(VERIFICATION_STATE_VERIFICATION_FAILED, state())
        assertEquals(app.getString(R.string.contactkeys_verifier_scan_failed), activity.status())
    }

    @Test
    fun someDevicesMatching() {
        storeBob("d1", key(1))
        storeBob("d2", key(2))
        val activity = launch().get()
        environment.scanners.single().sees(codeText(theirKey("d1", BOB, key(1))))
        assertEquals(app.getString(R.string.contactkeys_verifier_scan_partial), activity.status())
        assertEquals(VERIFICATION_STATE_VERIFIED, state("d1"))
        assertEquals(VERIFICATION_STATE_VERIFICATION_FAILED, state("d2"))
    }

    @Test
    fun anotherContactsCodeChangesNothing() {
        storeBob()
        store.upsertAccountKey(MESSAGES, DEVICE, "+15550100003", key(3), listOf(contact("lk-carol")))
        val activity = launch().get()
        environment.scanners.single().sees(codeText(theirKey(DEVICE, "+15550100003", key(3))))
        assertEquals(app.getString(R.string.contactkeys_verifier_scan_no_matching_keys), activity.status())
        assertEquals(VERIFICATION_STATE_UNVERIFIED, state(account = "+15550100003"))
    }

    @Test
    fun otherQrCodesChangeNothing() {
        storeBob()
        store.setContactKeyLocalState(MESSAGES, DEVICE, BOB, VERIFICATION_STATE_VERIFIED)
        val listener = RecordingListener()
        environment.listeners.register(MESSAGES, listOf(BOB), listener)
        val before = store.accountKeys(null)
        val activity = launch().get()
        val scanner = environment.scanners.single()
        val prefix = ContactKeyQrCodec.PREFIX
        for (text in listOf("https://example.org", "", "${prefix}NOT-BASE36", prefix + ContactKeyQrCodec.toBase36(byteArrayOf(2, 1, 1, 1)),
            prefix + ContactKeyQrCodec.toBase36(byteArrayOf(1, 1, 1, 1) + ByteArray(100)))) {
            scanner.sees(text)
            assertEquals(text, app.getString(R.string.contactkeys_verifier_scan_invalid), activity.status())
        }
        assertEquals(before, store.accountKeys(null))
        assertEquals(1, listener.updates.size)
    }

    @Test
    fun theSameCodeIsCheckedOnce() {
        storeBob()
        val listener = RecordingListener()
        environment.listeners.register(MESSAGES, listOf(BOB), listener)
        launch()
        val code = codeText(theirKey(DEVICE, BOB, key(9)))
        repeat(5) { environment.scanners.single().sees(code) }
        assertEquals(2, listener.updates.size)
    }

    @Test
    fun codesOfSeveralPagesCountTogether() {
        val theirs = (1..12).map { theirKey("d$it", BOB, key(it)) }
        theirs.forEach { storeBob(it.deviceId, it.keyValue) }
        val pages = ContactKeyQrCodec.encode(theirs)
        val activity = launch().get()
        val scanner = environment.scanners.single()
        scanner.sees(pages[0].text)
        assertEquals(app.getString(R.string.contactkeys_verifier_scan_progress, 1, 2), activity.status())
        assertEquals(VERIFICATION_STATE_VERIFIED, state("d1"))
        assertEquals("page 2 keys must not be prematurely marked FAILED", VERIFICATION_STATE_UNVERIFIED, state("d11"))
        scanner.sees(pages[1].text)
        assertEquals(app.getString(R.string.contactkeys_verifier_scan_verified), activity.status())
        theirs.forEach { assertEquals(VERIFICATION_STATE_VERIFIED, state(it.deviceId)) }
    }

    @Test
    fun freshSinglePageScanDoesNotReuseStaleEvidence() {
        storeBob("d1", key(1))
        storeBob("d2", key(2))
        val activity = launch().get()
        val scanner = environment.scanners.single()
        // First scan verifies both keys.
        scanner.sees(codeText(theirKey("d1", BOB, key(1)), theirKey("d2", BOB, key(2))))
        assertEquals(app.getString(R.string.contactkeys_verifier_scan_verified), activity.status())
        // Fresh single-page scan only lists d1: d2 must fail, not inherit stale verification from the prior scan.
        scanner.sees(codeText(theirKey("d1", BOB, key(1))))
        assertEquals(app.getString(R.string.contactkeys_verifier_scan_partial), activity.status())
        assertEquals(VERIFICATION_STATE_VERIFIED, state("d1"))
        assertEquals(VERIFICATION_STATE_VERIFICATION_FAILED, state("d2"))
    }

    @Test
    fun refreshedKeysUpdateComparisonsAndAllowRescanningSameCode() {
        store.upsertSelfKey(MESSAGES, DEVICE, ALICE, key(10))
        val activity = launch().get()
        val scanner = environment.scanners.single()
        val code = codeText(theirKey(DEVICE, BOB, key(20)))
        // Before keys arrive: no keys to compare and scan has no matching keys.
        scanner.sees(code)
        assertEquals(app.getString(R.string.contactkeys_verifier_scan_no_matching_keys), activity.status())
        // App refreshes keys asynchronously in response to ACTION_LAUNCH.
        storeBob(DEVICE, key(20))
        environment.listeners.onChanged(MESSAGES, listOf(BOB))
        shadowOf(Looper.getMainLooper()).idle()
        val expected = ContactKeyNumbers.compute(listOf(ComparedKey(MESSAGES, DEVICE, ALICE, key(10))), listOf(ComparedKey(MESSAGES, DEVICE, BOB, key(20))))!!
        assertEquals(ContactKeyNumbers.format(expected), activity.viewWithTag<TextView>("${KeyVerifierTags.CODE}:0").text.toString())
        // Same QR can now be re-evaluated and verifies the newly arrived key.
        scanner.sees(code)
        assertEquals(app.getString(R.string.contactkeys_verifier_scan_verified), activity.status())
        assertEquals(VERIFICATION_STATE_VERIFIED, state(DEVICE))
    }

    @Test
    fun refreshedSelfKeysUpdateComparisonDigitsLive() {
        store.upsertSelfKey(MESSAGES, "", ALICE, key(10))
        storeBob(DEVICE, key(20))
        val activity = launch().get()
        val before = activity.viewWithTag<TextView>("${KeyVerifierTags.CODE}:0").text.toString()
        // Messages removes its stale blank-deviceId self key and adds the current device self key after ACTION_LAUNCH.
        store.removeSelfKey(MESSAGES, "", ALICE)
        store.upsertSelfKey(MESSAGES, "google_messages_v2", ALICE, key(11))
        environment.listeners.onSelfKeysChanged(MESSAGES)
        shadowOf(Looper.getMainLooper()).idle()
        val expected = ContactKeyNumbers.compute(
            listOf(ComparedKey(MESSAGES, "google_messages_v2", ALICE, key(11))),
            listOf(ComparedKey(MESSAGES, DEVICE, BOB, key(20))),
        )!!
        val after = activity.viewWithTag<TextView>("${KeyVerifierTags.CODE}:0").text.toString()
        assertEquals(ContactKeyNumbers.format(expected), after)
        assertFalse("comparison digits must refresh when self keys change", before == after)
    }

    @Test
    fun cameraInitFailureFallsBackWithoutCrashing() {
        val activity = launch().get()
        environment.scanners.single().fail(IllegalStateException("CameraX init failed"))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(View.GONE, activity.viewWithTag<View>(KeyVerifierTags.SCANNER).visibility)
        assertEquals(app.getString(R.string.contactkeys_verifier_scan_no_camera), activity.viewWithTag<TextView>(KeyVerifierTags.CAMERA_UNAVAILABLE).text.toString())
    }

    @Test
    fun scanForAnAccount() {
        store.upsertAccountKey(MESSAGES, DEVICE, BOB, key(1), emptyList())
        val activity = launch(lookupKey = null, packageName = MESSAGES, account = BOB).get()
        assertEquals(VerificationTarget.Account(MESSAGES, BOB), activity.currentTarget)
        environment.scanners.single().sees(codeText(theirKey(DEVICE, BOB, key(1))))
        assertEquals(VERIFICATION_STATE_VERIFIED, state())
    }

    @Test
    fun openedForNobodyItStaysWithTheFirstMatchingContact() {
        storeBob()
        store.upsertAccountKey(MESSAGES, DEVICE, "+15550100003", key(3), listOf(contact("lk-carol")))
        val activity = launch(lookupKey = null).get()
        assertEquals(VerificationTarget.Unknown, activity.currentTarget)
        val scanner = environment.scanners.single()
        scanner.sees(codeText(theirKey(DEVICE, BOB, key(1))))
        assertEquals(VerificationTarget.Contact("lk-bob"), activity.currentTarget)
        assertEquals(VERIFICATION_STATE_VERIFIED, state())
        scanner.sees(codeText(theirKey(DEVICE, "+15550100003", key(3))))
        assertEquals(app.getString(R.string.contactkeys_verifier_scan_no_matching_keys), activity.status())
        assertEquals(VERIFICATION_STATE_UNVERIFIED, state(account = "+15550100003"))
    }

    @Test
    fun matchingDigitsVerify() {
        store.upsertSelfKey(MESSAGES, DEVICE, ALICE, key(10))
        storeBob(keyValue = key(20))
        val activity = launch().get()
        val expected = ContactKeyNumbers.compute(listOf(ComparedKey(MESSAGES, DEVICE, ALICE, key(10))), listOf(ComparedKey(MESSAGES, DEVICE, BOB, key(20))))!!
        assertEquals(ContactKeyNumbers.format(expected), activity.viewWithTag<TextView>("${KeyVerifierTags.CODE}:0").text.toString())
        activity.viewWithTag<Button>("${KeyVerifierTags.MATCH}:0").performClick()
        assertEquals(VERIFICATION_STATE_VERIFIED, state())
        assertEquals(app.getString(R.string.contactkeys_verifier_scan_verified), activity.status())
    }

    @Test
    fun withoutCameraAccessItAsksAndOffersDigits() {
        shadowOf(app).denyPermissions(Manifest.permission.CAMERA)
        val activity = launch().get()
        val request = shadowOf(activity).lastRequestedPermission
        assertArrayEquals(arrayOf(Manifest.permission.CAMERA), request.requestedPermissions)
        @Suppress("DEPRECATION")
        activity.onRequestPermissionsResult(request.requestCode, arrayOf(Manifest.permission.CAMERA), intArrayOf(PackageManager.PERMISSION_DENIED))
        assertTrue(environment.scanners.isEmpty())
        assertEquals(app.getString(R.string.contactkeys_verifier_scan_no_permission), activity.viewWithTag<TextView>(KeyVerifierTags.CAMERA_UNAVAILABLE).text.toString())
        assertEquals(View.VISIBLE, activity.viewWithTag<View>(KeyVerifierTags.ALLOW_CAMERA).visibility)
        assertEquals(View.VISIBLE, activity.viewWithTag<View>(KeyVerifierTags.COMPARISONS).visibility)

        // Allowed in Settings meanwhile: the button starts the camera right away.
        shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
        activity.viewWithTag<Button>(KeyVerifierTags.ALLOW_CAMERA).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(environment.scanners.single().started)
        assertEquals(View.GONE, activity.viewWithTag<View>(KeyVerifierTags.CAMERA_UNAVAILABLE).visibility)
    }

    @Test
    fun withoutACameraItOffersDigits() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_CAMERA_ANY, false)
        val activity = launch().get()
        assertNull(shadowOf(activity).lastRequestedPermission)
        assertTrue(environment.scanners.isEmpty())
        assertEquals(app.getString(R.string.contactkeys_verifier_scan_no_camera), activity.viewWithTag<TextView>(KeyVerifierTags.CAMERA_UNAVAILABLE).text.toString())
        assertEquals(View.GONE, activity.viewWithTag<View>(KeyVerifierTags.ALLOW_CAMERA).visibility)
    }

    @Test
    fun appsHearThatTheScreenOpenedForAContact() {
        store.upsertSelfKey(OTHER_APP, "phone", "alice@example.org", key(5))
        launch()
        val first = shadowOf(app).broadcastIntents.filter { it.action == ScanQrCodeActivity.ACTION_LAUNCH }
        assertEquals(setOf(MESSAGES, OTHER_APP), first.map { it.`package` }.toSet())
        first.forEach {
            assertEquals("lk-bob", it.getStringExtra(ScanQrCodeActivity.EXTRA_LOOKUP_KEY))
            assertTrue(it.getBooleanExtra(ScanQrCodeActivity.EXTRA_FIRST_LAUNCH, false))
        }
        shadowOf(app).clearBroadcastIntents()
        launch()
        val second = shadowOf(app).broadcastIntents.filter { it.action == ScanQrCodeActivity.ACTION_LAUNCH }
        assertEquals(2, second.size)
        second.forEach { assertFalse(it.hasExtra(ScanQrCodeActivity.EXTRA_FIRST_LAUNCH)) }
    }

    @Test
    fun theAccountsAppHearsThatTheScreenOpenedForAnAccount() {
        launch(lookupKey = null, packageName = OTHER_APP, account = BOB)
        val sent = shadowOf(app).broadcastIntents.single { it.action == ScanQrCodeActivity.ACTION_LAUNCH }
        assertEquals(OTHER_APP, sent.`package`)
        assertEquals(BOB, sent.getStringExtra(ScanQrCodeActivity.EXTRA_ACCOUNT_NAME))
        assertFalse(sent.hasExtra(ScanQrCodeActivity.EXTRA_LOOKUP_KEY))
    }

    @Test
    fun openedForNobodyNoAppIsTold() {
        launch(lookupKey = null)
        assertTrue(shadowOf(app).broadcastIntents.none { it.action == ScanQrCodeActivity.ACTION_LAUNCH })
    }

    @Test
    fun buttonsShowTheOwnCodeAndFinish() {
        val activity = launch(lookupKey = null, packageName = OTHER_APP, account = BOB).get()
        activity.viewWithTag<Button>(KeyVerifierTags.SHOW_MY_CODE).performClick()
        val started = shadowOf(activity).nextStartedActivity
        assertEquals(ShowQrCodeActivity::class.java.name, started.component?.className)
        assertEquals("contactkeys://show?packageName=$OTHER_APP", started.dataString)
        activity.viewWithTag<Button>(KeyVerifierTags.DONE).performClick()
        assertTrue(activity.isFinishing)
    }
}
