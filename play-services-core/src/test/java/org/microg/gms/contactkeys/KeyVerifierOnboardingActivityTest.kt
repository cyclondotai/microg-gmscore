/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.contactkeys

import android.view.View
import android.widget.Button
import android.widget.TextView
import com.google.android.gms.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [KeyVerifierResourcesShadow::class])
class KeyVerifierOnboardingActivityTest {
    private val app = RuntimeEnvironment.getApplication()

    private fun launch(next: String?, lookupKey: String? = null, packageName: String? = null) =
        Robolectric.buildActivity(KeyVerifierOnboardingActivity::class.java, KeyVerifierRoutes.onboardingIntent(app, next, lookupKey, packageName)).setup()

    private fun KeyVerifierOnboardingActivity.heading() = viewWithTag<TextView>(KeyVerifierTags.TITLE).text.toString()
    private fun KeyVerifierOnboardingActivity.next() = viewWithTag<Button>(KeyVerifierTags.NEXT)

    @Test
    fun threePagesThenTheScanScreen() {
        val activity = launch("scan", "lk-bob", MESSAGES).get()
        assertEquals(app.getString(R.string.contactkeys_verifier_onboarding_1_title), activity.heading())
        assertEquals(app.getString(R.string.contactkeys_verifier_onboarding_1_body), activity.viewWithTag<TextView>(KeyVerifierTags.BODY).text.toString())
        assertEquals(View.GONE, activity.viewWithTag<View>(KeyVerifierTags.BACK).visibility)
        activity.next().performClick()
        assertEquals(app.getString(R.string.contactkeys_verifier_onboarding_2_title), activity.heading())
        assertEquals(View.VISIBLE, activity.viewWithTag<View>(KeyVerifierTags.BACK).visibility)
        activity.viewWithTag<Button>(KeyVerifierTags.BACK).performClick()
        assertEquals(app.getString(R.string.contactkeys_verifier_onboarding_1_title), activity.heading())
        activity.next().performClick()
        activity.next().performClick()
        assertEquals(app.getString(R.string.contactkeys_verifier_onboarding_3_title), activity.heading())
        assertEquals(app.getString(R.string.contactkeys_verifier_continue), activity.next().text.toString())
        activity.next().performClick()
        val started = shadowOf(activity).nextStartedActivity
        assertEquals(ScanQrCodeActivity::class.java.name, started.component?.className)
        assertEquals("contactkeys://scan?lookupKey=lk-bob&packageName=$MESSAGES&account=", started.dataString)
        assertTrue(activity.isFinishing)
    }

    @Test
    fun thenTheShowScreen() {
        val activity = launch("show", packageName = OTHER_APP).get()
        repeat(3) { activity.next().performClick() }
        val started = shadowOf(activity).nextStartedActivity
        assertEquals(ShowQrCodeActivity::class.java.name, started.component?.className)
        assertEquals("contactkeys://show?packageName=$OTHER_APP", started.dataString)
    }

    @Test
    fun withoutANextScreenItJustEnds() {
        for (next in listOf(null, "", "debug")) {
            val activity = launch(next).get()
            repeat(2) { activity.next().performClick() }
            assertEquals(app.getString(R.string.contactkeys_verifier_done), activity.next().text.toString())
            activity.next().performClick()
            assertNull(shadowOf(activity).nextStartedActivity)
            assertTrue(activity.isFinishing)
        }
    }

    @Test
    fun keepsItsPageAcrossAConfigurationChange() {
        val controller = launch("scan")
        controller.get().next().performClick()
        controller.recreate()
        assertEquals(app.getString(R.string.contactkeys_verifier_onboarding_2_title), controller.get().heading())
    }
}
