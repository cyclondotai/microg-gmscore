/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.accountaction

import android.Manifest
import android.accounts.Account
import android.accounts.AccountManager
import android.app.Activity
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import androidx.core.app.NotificationCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.auth.AuthConstants
import org.microg.gms.auth.login.LoginActivity
import org.microg.gms.cryptauth.cryptAuthStateFile
import org.microg.gms.cyclon.BackgroundEnrollmentService
import org.microg.gms.cyclon.DeviceAccount
import org.microg.gms.cyclon.EnrollmentActivity
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Cyclon's hidden device account must never surface "Account action required" notifications,
 * error-resolution activities, enrollment chooser entries, or CryptAuth attempts to an owner.
 * Each check includes an owner account control so the tests fail if real account alerts break.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class DeviceAccountNotificationGuardTest {
    private val app = RuntimeEnvironment.getApplication()
    private val context: Context = withPlaceholderResources(app)
    private val manager = AccountManager.get(app)
    private val notifications = app.getSystemService(NotificationManager::class.java)
    private val device = Account(DeviceAccount.ADDRESSES.first(), AuthConstants.DEFAULT_ACCOUNT_TYPE)
    private val markedDevice = Account("custom-device@example.com", AuthConstants.DEFAULT_ACCOUNT_TYPE)
    private val owner = Account("owner@example.com", AuthConstants.DEFAULT_ACCOUNT_TYPE)

    /** Host unit tests run with manifest=NONE (without microG's compiled string resources). */
    private fun withPlaceholderResources(base: Context): Context {
        @Suppress("DEPRECATION")
        val texts = object : Resources(base.assets, base.resources.displayMetrics, base.resources.configuration) {
            override fun getText(id: Int): CharSequence = "text"
            override fun getString(id: Int): String = "text"
            override fun getString(id: Int, vararg formatArgs: Any?): String = "text"
        }
        return object : ContextWrapper(base) {
            override fun getResources(): Resources = texts
        }
    }

    @Before
    fun setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(manager.addAccountExplicitly(device, "device-token", null))
        assertTrue(manager.addAccountExplicitly(markedDevice, "marked-token", null))
        manager.setUserData(markedDevice, DeviceAccount.MARKER, "1")
        assertTrue(manager.addAccountExplicitly(owner, "owner-token", null))
    }

    @Test
    fun accountNotificationsAreSuppressedForDeviceAccountsAndPostedForOwners() {
        val action = UserSatisfyRequirements(setOf(Requirement.ENABLE_CHECKIN))

        for (hidden in listOf(device, markedDevice)) {
            context.sendAccountReAuthNotification(hidden)
            context.sendAccountActionNotification(hidden, action)
            context.sendAccountUnsupportedNotification(hidden)
        }
        assertTrue("hidden device accounts must never post notifications", shadowOf(notifications).allNotifications.isEmpty())

        context.sendAccountReAuthNotification(owner)
        assertNotNull("owner re-auth notification must still be posted", shadowOf(notifications).getNotification(owner.hashCode()))
        notifications.cancel(owner.hashCode())

        context.sendAccountActionNotification(owner, action)
        assertNotNull("owner action notification must still be posted", shadowOf(notifications).getNotification(owner.hashCode()))
        notifications.cancel(owner.hashCode())

        context.sendAccountUnsupportedNotification(owner)
        assertNotNull("owner unsupported-management notification must still be posted", shadowOf(notifications).getNotification(owner.hashCode()))
    }

    @Test
    fun backgroundResolutionDoesNothingForDeviceAccountsAndStillNotifiesOwners() {
        var retryCalls = 0
        val retry = object : RetryFunction<String> {
            override fun run(): String {
                retryCalls++
                return "retried"
            }
        }
        val resolutions = listOf(
            Reauthenticate,
            UserSatisfyRequirements(setOf(Requirement.ENABLE_CHECKIN)),
            NoResolution(NoResolutionReason.ADVANCED_DEVICE_MANAGEMENT_NOT_SUPPORTED),
            CryptAuthSyncKeys,
        )

        for (hidden in listOf(device, markedDevice)) {
            for (resolution in resolutions) {
                assertNull(resolution.initiateFromBackgroundBlocking(context, hidden, retry))
            }
            // Proves ErrorResolver itself returned before CryptAuth touched disk state.
            assertFalse(
                "CryptAuth must not attempt proof for hidden device account ${hidden.name}",
                app.cryptAuthStateFile("attempts", hidden.name).exists(),
            )
        }
        assertEquals(0, retryCalls)
        assertTrue(shadowOf(notifications).allNotifications.isEmpty())

        assertNull(Reauthenticate.initiateFromBackgroundBlocking(context, owner, retry))
        assertNotNull(shadowOf(notifications).getNotification(owner.hashCode()))
    }

    @Test
    fun foregroundResolutionNeverLaunchesActivitiesForDeviceAccountsAndStillLaunchesForOwners() {
        val activity = Robolectric.buildActivity(Activity::class.java).create().get()
        val activityContext = withPlaceholderResources(activity)
        val retry = object : RetryFunction<String> {
            override fun run(): String = "retried"
        }
        val resolutions = listOf(
            Reauthenticate,
            UserSatisfyRequirements(setOf(Requirement.ENABLE_CHECKIN)),
            NoResolution(NoResolutionReason.ADVANCED_DEVICE_MANAGEMENT_NOT_SUPPORTED),
            CryptAuthSyncKeys,
        )

        for (hidden in listOf(device, markedDevice)) {
            for (resolution in resolutions) {
                assertNull(resolution.initiateFromForegroundBlocking(activityContext, hidden, retry))
            }
            assertFalse(
                "CryptAuth must not attempt foreground proof for hidden device account ${hidden.name}",
                app.cryptAuthStateFile("attempts", hidden.name).exists(),
            )
        }
        assertNull("no activity should be started for hidden device accounts", shadowOf(activity).nextStartedActivity)
        assertTrue(shadowOf(notifications).allNotifications.isEmpty())

        assertNull(Reauthenticate.initiateFromForegroundBlocking(activityContext, owner, retry))
        val started = shadowOf(activity).nextStartedActivity
        assertNotNull("owner foreground re-auth must still launch LoginActivity", started)
        assertEquals(LoginActivity::class.java.name, started.component?.className)
    }

    @Test
    fun accountActionActivityImmediatelyFinishesForDeviceAccountAndStaysOpenForOwner() {
        val intent = AccountActionActivity.createIntent(
            app,
            device,
            UserSatisfyRequirements(setOf(Requirement.ENABLE_CHECKIN)),
        )
        val activity = Robolectric.buildActivity(AccountActionActivity::class.java, intent).create().get()
        assertTrue("AccountActionActivity must finish immediately for device account", activity.isFinishing)

        val markedIntent = AccountActionActivity.createIntent(
            app,
            markedDevice,
            UserSatisfyRequirements(setOf(Requirement.ENABLE_CHECKIN)),
        )
        val markedActivity = Robolectric.buildActivity(AccountActionActivity::class.java, markedIntent).create().get()
        assertTrue("AccountActionActivity must finish immediately for marked device account", markedActivity.isFinishing)

        val ownerIntent = AccountActionActivity.createIntent(
            app,
            owner,
            UserSatisfyRequirements(setOf(Requirement.ENABLE_CHECKIN)),
        )
        val ownerActivity = Robolectric.buildActivity(AccountActionActivity::class.java, ownerIntent).create().get()
        assertFalse("AccountActionActivity must stay open for owner account", ownerActivity.isFinishing)
    }

    @Test
    fun hideFromAppsCancelsStaleDeviceAccountNotificationWithoutTouchingOwners() {
        val stale: Notification = NotificationCompat.Builder(app, ACCOUNT_NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle("Account action required")
            .build()
        notifications.notify(device.hashCode(), stale)
        notifications.notify(BackgroundEnrollmentService.NOTIFICATION_HELP, stale)
        notifications.notify(owner.hashCode(), stale)

        DeviceAccount.hideFromApps(app)

        assertNull("stale device account notification must be cancelled", shadowOf(notifications).getNotification(device.hashCode()))
        assertNull("stale enrollment help notification must be cancelled", shadowOf(notifications).getNotification(BackgroundEnrollmentService.NOTIFICATION_HELP))
        assertNotNull("owner notification must remain", shadowOf(notifications).getNotification(owner.hashCode()))
        assertFalse(DeviceAccount.mayShow(app, device))
    }

    @Test
    fun enrollmentNeverShowsDeviceAccountInChooserOrHelpNotification() {
        val owner2 = Account("owner2@example.com", AuthConstants.DEFAULT_ACCOUNT_TYPE)

        // BackgroundEnrollmentService picks the device account even when an owner account is also present.
        assertEquals(device, BackgroundEnrollmentService.selectAccount(app, arrayOf(device, owner)))
        assertEquals(owner, BackgroundEnrollmentService.selectAccount(app, arrayOf(owner)))
        assertNull(BackgroundEnrollmentService.selectAccount(app, arrayOf(owner, owner2)))

        // Help notification is suppressed for hidden device accounts, kept for owner accounts.
        assertFalse(BackgroundEnrollmentService.shouldNotifyHelp(app, device.name))
        assertFalse(BackgroundEnrollmentService.shouldNotifyHelp(app, markedDevice.name))
        assertFalse("pre-selection failure on a phone with a hidden device account must not notify",
            BackgroundEnrollmentService.shouldNotifyHelp(app, ""))
        assertTrue(BackgroundEnrollmentService.shouldNotifyHelp(app, owner.name))

        // Owner Settings entry (allowHiddenDevice = false) never exposes or uses even a sole hidden device account.
        assertEquals(emptyList<Account>(), EnrollmentActivity.selectAccountsForUi(app, listOf(device), allowHiddenDevice = false))
        assertEquals(listOf(owner), EnrollmentActivity.selectAccountsForUi(app, listOf(device, owner), allowHiddenDevice = false))
        assertFalse(EnrollmentActivity.mayUseAccount(app, device, allowHiddenDevice = false))
        assertFalse(EnrollmentActivity.mayUseAccount(app, markedDevice, allowHiddenDevice = false))
        assertTrue(EnrollmentActivity.mayUseAccount(app, owner, allowHiddenDevice = false))

        // Core's first-run setup (allowHiddenDevice = true) keeps a sole factory device account,
        // but still never exposes it in a multi-account chooser.
        assertEquals(listOf(device), EnrollmentActivity.selectAccountsForUi(app, listOf(device), allowHiddenDevice = true))
        assertTrue(EnrollmentActivity.mayUseAccount(app, device, allowHiddenDevice = true))
        assertEquals(listOf(owner), EnrollmentActivity.selectAccountsForUi(app, listOf(device, owner), allowHiddenDevice = true))
        assertEquals(listOf(owner, owner2), EnrollmentActivity.selectAccountsForUi(app, listOf(device, owner, owner2), allowHiddenDevice = true))
    }
}
