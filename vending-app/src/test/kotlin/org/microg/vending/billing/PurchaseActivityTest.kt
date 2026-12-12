/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.vending.billing

import android.accounts.Account
import android.accounts.AccountManager
import android.app.Activity
import android.content.Intent
import android.content.IntentFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.auth.AuthConstants
import org.microg.vending.MarketIntentRedirect
import org.microg.vending.billing.ui.PlayWebViewActivity
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class PurchaseActivityTest {

    private fun gearheadInstallIntent(docId: String): Intent =
        Intent("com.android.vending.billing.PURCHASE").apply {
            addCategory(Intent.CATEGORY_DEFAULT)
            setPackage("com.android.vending")
            putExtra("backend", 3)
            putExtra("document_type", 1)
            putExtra("full_docid", docId)
            putExtra("backend_docid", docId)
            putExtra("offer_type", 1)
        }

    private fun registerAuroraStore() {
        val app = RuntimeEnvironment.getApplication()
        val pm = shadowOf(app.packageManager)
        val component = android.content.ComponentName(
            PurchaseActivity.AURORA_STORE_PACKAGE,
            "${PurchaseActivity.AURORA_STORE_PACKAGE}.DetailsActivity",
        )
        pm.addActivityIfNotPresent(component)
        val filter = IntentFilter(Intent.ACTION_VIEW).apply {
            addCategory(Intent.CATEGORY_DEFAULT)
            addDataScheme("market")
        }
        pm.addIntentFilterForActivity(component, filter)
    }

    @Test
    fun redirectsGearheadAppInstallPurchaseToAuroraStoreWithResultOk() {
        registerAuroraStore()
        val controller = Robolectric.buildActivity(
            PurchaseActivity::class.java,
            gearheadInstallIntent("com.google.android.apps.maps"),
        ).create()
        val activity = controller.get()

        val started = shadowOf(activity).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, started.action)
        assertEquals(PurchaseActivity.AURORA_STORE_PACKAGE, started.`package`)
        assertEquals("market://details?id=com.google.android.apps.maps", started.dataString)
        assertEquals(Activity.RESULT_OK, shadowOf(activity).resultCode)
        assertTrue(activity.isFinishing)
    }

    @Test
    fun fallsBackToMarketIntentRedirectWithResultCanceledWhenAuroraIsAbsent() {
        val controller = Robolectric.buildActivity(
            PurchaseActivity::class.java,
            gearheadInstallIntent("com.google.android.apps.maps"),
        ).create()
        val activity = controller.get()

        val started = shadowOf(activity).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, started.action)
        assertEquals(MarketIntentRedirect::class.java.name, started.component?.className)
        assertEquals("market://details?id=com.google.android.apps.maps", started.dataString)
        assertEquals(Activity.RESULT_CANCELED, shadowOf(activity).resultCode)
        assertTrue(activity.isFinishing)
    }

    @Test
    fun preservesPlayWebViewReferralPathWhenAuroraIsAbsentAndAccountPresent() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(AccountManager.get(app)).addAccount(Account("user@example.com", AuthConstants.DEFAULT_ACCOUNT_TYPE))
        val intent = gearheadInstallIntent("com.google.android.apps.maps").apply {
            putExtra("authAccount", "user@example.com")
            putExtra("referral_url", "https://play.google.com/store/apps/details?id=com.google.android.apps.maps")
        }
        val controller = Robolectric.buildActivity(PurchaseActivity::class.java, intent).create()
        val activity = controller.get()

        val started = shadowOf(activity).nextStartedActivity
        assertEquals(PlayWebViewActivity::class.java.name, started.component?.className)
        assertTrue(activity.isFinishing)
    }

    @Test
    fun extractsAppPrefixAndBackendDocIdWhileRejectingNonAppsAndIapSkus() {
        assertEquals(
            "com.google.android.tts",
            PurchaseActivity.extractAppInstallPackageName(
                Intent().putExtra("full_docid", "app:com.google.android.tts"),
            ),
        )
        assertEquals(
            "com.waze",
            PurchaseActivity.extractAppInstallPackageName(
                Intent().putExtra("backend_docid", "com.waze"),
            ),
        )
        assertNull(
            PurchaseActivity.extractAppInstallPackageName(
                Intent().putExtra("backend", 1).putExtra("document_type", 1).putExtra("full_docid", "com.example.book"),
            ),
        )
        assertNull(
            PurchaseActivity.extractAppInstallPackageName(
                Intent().putExtra("backend", 3).putExtra("document_type", 11).putExtra("full_docid", "com.example.inapp"),
            ),
        )
        assertNull(
            PurchaseActivity.extractAppInstallPackageName(
                Intent().putExtra("full_docid", "inapp:com.example.app:premium_upgrade"),
            ),
        )
        assertNull(
            PurchaseActivity.extractAppInstallPackageName(
                Intent().putExtra("full_docid", "subs:com.example.app:monthly"),
            ),
        )
        assertNull(
            PurchaseActivity.extractAppInstallPackageName(
                Intent().putExtra("full_docid", "not-a-package"),
            ),
        )
    }

    @Test
    fun inAppBillingSkuDoesNotRedirectToAuroraStoreAndPreservesReferralPath() {
        registerAuroraStore()
        val app = RuntimeEnvironment.getApplication()
        shadowOf(AccountManager.get(app)).addAccount(Account("user@example.com", AuthConstants.DEFAULT_ACCOUNT_TYPE))
        val intent = gearheadInstallIntent("inapp:com.example.app:pro").apply {
            putExtra("authAccount", "user@example.com")
            putExtra("referral_url", "https://play.google.com/store/apps/details?id=com.example.app")
        }
        val controller = Robolectric.buildActivity(PurchaseActivity::class.java, intent).create()
        val activity = controller.get()

        val started = shadowOf(activity).nextStartedActivity
        assertEquals(PlayWebViewActivity::class.java.name, started.component?.className)
        assertTrue(activity.isFinishing)
    }
}
