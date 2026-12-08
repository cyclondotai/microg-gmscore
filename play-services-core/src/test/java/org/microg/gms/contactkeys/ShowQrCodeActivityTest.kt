/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.contactkeys

import android.graphics.drawable.BitmapDrawable
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import com.google.android.gms.R
import org.junit.After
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
class ShowQrCodeActivityTest {
    private val environment = KeyVerifierTestEnvironment()
    private val app = RuntimeEnvironment.getApplication()

    @After
    fun close() = environment.close()

    private fun launch(packageName: String? = MESSAGES) =
        Robolectric.buildActivity(ShowQrCodeActivity::class.java, KeyVerifierRoutes.showIntent(app, packageName)).setup()

    @Test
    fun showsTheCodeOfTheSelfKeys() {
        environment.store.upsertSelfKey(MESSAGES, DEVICE, ALICE, ContactKeyQrCodecTest.IDENTITY_A)
        val activity = launch().get()
        val qr = activity.viewWithTag<ImageView>(KeyVerifierTags.QR)
        assertEquals(View.VISIBLE, qr.visibility)
        assertTrue((qr.drawable as BitmapDrawable).bitmap.width >= 240)
        assertEquals(ContactKeyQrCodecTest.VECTOR_ONE_KEY, activity.currentPage!!.text)
        val apps = activity.viewWithTag<TextView>(KeyVerifierTags.APPS).text.toString()
        assertTrue(apps, apps.contains(MESSAGES) && apps.contains(ALICE)) // Messages is not installed here, so its package name
        assertEquals(View.GONE, activity.viewWithTag<View>(KeyVerifierTags.PAGE).visibility)
        assertEquals(View.GONE, activity.viewWithTag<View>(KeyVerifierTags.NEXT_CODE).visibility)
        assertEquals(View.GONE, activity.viewWithTag<View>(KeyVerifierTags.NO_KEYS).visibility)
    }

    @Test
    fun theRequestedAppsKeysComeFirst() {
        environment.store.upsertSelfKey(MESSAGES, DEVICE, ALICE, key(1))
        environment.store.upsertSelfKey(OTHER_APP, "phone", "alice@example.org", key(2))
        assertEquals(OTHER_APP, launch(OTHER_APP).get().currentPage!!.keys.first().ownerPackageName)
        assertEquals(MESSAGES, launch(MESSAGES).get().currentPage!!.keys.first().ownerPackageName)
        assertEquals(2, launch(null).get().currentPage!!.keys.size) // every app's keys either way
    }

    @Test
    fun severalCodesOneAfterAnother() {
        (1..12).forEach { environment.store.upsertSelfKey(MESSAGES, "device$it", ALICE, key(it)) }
        val controller = launch()
        val activity = controller.get()
        val page = activity.viewWithTag<TextView>(KeyVerifierTags.PAGE)
        assertEquals(View.VISIBLE, page.visibility)
        assertEquals(app.getString(R.string.contactkeys_verifier_show_page, 1, 2), page.text.toString())
        assertEquals(10, activity.currentPage!!.keys.size)
        activity.viewWithTag<Button>(KeyVerifierTags.NEXT_CODE).performClick()
        assertEquals(2, activity.currentPage!!.index)
        assertEquals(app.getString(R.string.contactkeys_verifier_show_page, 2, 2), page.text.toString())
        controller.recreate()
        assertEquals(2, controller.get().currentPage!!.index) // kept across a configuration change
        controller.get().viewWithTag<Button>(KeyVerifierTags.NEXT_CODE).performClick()
        assertEquals(1, controller.get().currentPage!!.index)
    }

    @Test
    fun withoutKeysItSaysSo() {
        val activity = launch().get()
        assertEquals(View.VISIBLE, activity.viewWithTag<View>(KeyVerifierTags.NO_KEYS).visibility)
        assertEquals(View.GONE, activity.viewWithTag<View>(KeyVerifierTags.QR).visibility)
        assertNull(activity.currentPage)
    }

    @Test
    fun buttonsScanAndFinish() {
        val activity = launch().get()
        activity.viewWithTag<Button>(KeyVerifierTags.SCAN_A_CODE).performClick()
        val started = shadowOf(activity).nextStartedActivity
        assertEquals(ScanQrCodeActivity::class.java.name, started.component?.className)
        assertEquals("contactkeys://scan?lookupKey=&packageName=&account=", started.dataString)
        activity.viewWithTag<Button>(KeyVerifierTags.DONE).performClick()
        assertTrue(activity.isFinishing)
    }
}
