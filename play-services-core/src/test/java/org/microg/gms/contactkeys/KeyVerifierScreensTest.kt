/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.contactkeys

import android.app.PendingIntent
import android.content.Intent
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The four screen calls of service 382 and the PendingIntents they answer with. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class KeyVerifierScreensTest {
    private val database = memoryDatabase()
    private val store = ContactKeyStore(database)
    private val messages = ContactKeyServiceImpl(store, AccountKeyListeners(store), MESSAGES, false, screens())
    private val app = RuntimeEnvironment.getApplication()

    @After
    fun close() = database.close()

    private fun answer(call: (IntentCallback) -> Unit): Pair<Status, PendingIntent> =
        IntentCallback().also(call).results.single().let { (status, intent) -> status to intent!! }

    private fun screen(call: (IntentCallback) -> Unit): Intent {
        val (status, pendingIntent) = answer(call)
        assertTrue(status.isSuccess)
        val shadow = shadowOf(pendingIntent)
        assertTrue(shadow.isActivity)
        assertTrue(shadow.isImmutable)
        assertEquals(PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT, shadow.flags)
        val intent = shadow.savedIntent
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(app.packageName, intent.component?.packageName)
        assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS, intent.flags)
        assertEquals(MESSAGES, intent.getStringExtra(KeyVerifierRoutes.EXTRA_CALLING_PACKAGE))
        return intent
    }

    @Test
    fun scanForAContact() {
        val intent = screen { messages.getScanQrCodeIntent(it, "0r1-2B3D/lk 4", false) }
        assertEquals(ScanQrCodeActivity::class.java.name, intent.component?.className)
        assertEquals("contactkeys://scan?lookupKey=0r1-2B3D%2Flk%204&packageName=&account=", intent.dataString)
        assertEquals("0r1-2B3D/lk 4", intent.data?.getQueryParameter("lookupKey"))
        assertFalse(intent.getBooleanExtra(KeyVerifierRoutes.EXTRA_SKIP_ONBOARDING, true))
        assertEquals(KeyVerifierIntents.REQUEST_SCAN, shadowOf(answer { messages.getScanQrCodeIntent(it, "lk", false) }.second).requestCode)
    }

    @Test
    fun scanWithoutALookupKeyIsForWhoeverTheCodeMatches() {
        for (lookupKey in listOf(null, "")) {
            val intent = screen { messages.getScanQrCodeIntent(it, lookupKey, true) }
            assertEquals("contactkeys://scan?lookupKey=&packageName=&account=", intent.dataString)
            assertTrue(intent.getBooleanExtra(KeyVerifierRoutes.EXTRA_SKIP_ONBOARDING, false))
        }
    }

    @Test
    fun scanForAnAccount() {
        val intent = screen { messages.getScanQrCodeIntentForAccount(it, MESSAGES, ALICE) }
        assertEquals(ScanQrCodeActivity::class.java.name, intent.component?.className)
        assertEquals("contactkeys://scan?lookupKey=&packageName=$MESSAGES&account=%2B15550100001", intent.dataString)
        val ofCaller = screen { messages.getScanQrCodeIntentForAccount(it, null, BOB) }
        assertEquals(MESSAGES, ofCaller.data?.getQueryParameter("packageName"))
        assertEquals(BOB, ofCaller.data?.getQueryParameter("account"))
        val ofOtherApp = screen { messages.getScanQrCodeIntentForAccount(it, OTHER_APP, BOB) }
        assertEquals(OTHER_APP, ofOtherApp.data?.getQueryParameter("packageName"))
    }

    @Test
    fun showOwnCode() {
        val intent = screen { messages.getShowQrCodeIntent(it, OTHER_APP, false) }
        assertEquals(ShowQrCodeActivity::class.java.name, intent.component?.className)
        assertEquals("contactkeys://show?packageName=$OTHER_APP", intent.dataString)
        assertFalse(intent.getBooleanExtra(KeyVerifierRoutes.EXTRA_SKIP_ONBOARDING, true))
        val ofCaller = screen { messages.getShowQrCodeIntent(it, "", true) }
        assertEquals("contactkeys://show?packageName=$MESSAGES", ofCaller.dataString)
        assertEquals(KeyVerifierIntents.REQUEST_SHOW, shadowOf(answer { messages.getShowQrCodeIntent(it, null, true) }.second).requestCode)
    }

    @Test
    fun onboardingThenTheNextScreen() {
        val intent = screen { messages.getOnboardingIntent(it, "show", "lk1", MESSAGES) }
        assertEquals(KeyVerifierOnboardingActivity::class.java.name, intent.component?.className)
        assertEquals("contactkeys://onboarding?nextActivity=show&lookupKey=lk1&packageName=$MESSAGES", intent.dataString)
        assertFalse(intent.hasExtra(KeyVerifierRoutes.EXTRA_SKIP_ONBOARDING))
        val alone = screen { messages.getOnboardingIntent(it, null, null, null) }
        assertEquals("contactkeys://onboarding?nextActivity=&lookupKey=&packageName=", alone.dataString)
        assertEquals("scan", screen { messages.getOnboardingIntent(it, "scan", null, null) }.data?.getQueryParameter("nextActivity"))
        assertEquals(KeyVerifierIntents.REQUEST_ONBOARDING, shadowOf(answer { messages.getOnboardingIntent(it, "", "", "") }.second).requestCode)
    }

    @Test
    fun onboardingToAnUnknownScreenAnswersWithAnIntentThatDoesNothing() {
        for (next in listOf("settings", "SHOW", "debug")) {
            val (status, pendingIntent) = answer { messages.getOnboardingIntent(it, next, null, null) }
            assertEquals(CommonStatusCodes.DEVELOPER_ERROR, status.statusCode)
            assertTrue(shadowOf(pendingIntent).isBroadcast)
            assertEquals(KeyVerifierIntents.ACTION_UNAVAILABLE, shadowOf(pendingIntent).savedIntent.action)
        }
    }

    @Test
    fun eachTargetHasItsOwnIntent() {
        val bob = answer { messages.getScanQrCodeIntent(it, "lk-bob", false) }.second
        val carol = answer { messages.getScanQrCodeIntent(it, "lk-carol", false) }.second
        val bobAgain = answer { messages.getScanQrCodeIntent(it, "lk-bob", false) }.second
        val show = answer { messages.getShowQrCodeIntent(it, null, false) }.second
        assertNotEquals(bob, carol)
        assertNotEquals(bob, show)
        assertEquals(bob, bobAgain)
        assertEquals("lk-bob", shadowOf(bob).savedIntent.data?.getQueryParameter("lookupKey"))
        assertEquals("lk-carol", shadowOf(carol).savedIntent.data?.getQueryParameter("lookupKey"))
    }

    @Test
    fun anyAppGetsTheScreens() {
        // Opening a screen changes nothing; only the user does, there. So no caller check, as in Key Verifier.
        val other = ContactKeyServiceImpl(store, AccountKeyListeners(store), OTHER_APP, false, screens())
        val (status, pendingIntent) = IntentCallback().also { other.getScanQrCodeIntentForAccount(it, MESSAGES, BOB) }.results.single()
        assertTrue(status.isSuccess)
        assertEquals(OTHER_APP, shadowOf(pendingIntent).savedIntent.getStringExtra(KeyVerifierRoutes.EXTRA_CALLING_PACKAGE))
    }
}
