/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.auth.gcm

import android.Manifest
import android.accounts.Account
import android.accounts.AccountManager
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ProviderInfo
import android.content.res.Resources
import android.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.auth.AuthConstants
import org.microg.gms.auth.AuthManager
import org.microg.gms.common.Constants
import org.microg.gms.cyclon.DeviceAccount
import org.microg.gms.gcm.DEFAULT_FLAGS
import org.microg.gms.gcm.GMS_NOTS_OAUTH_SERVICE
import org.microg.gms.gcm.GcmConstants
import org.microg.gms.gcm.IntentActions
import org.microg.gms.gcm.IntentExtra
import org.microg.gms.gcm.IntentPayload
import org.microg.gms.gcm.NotificationContent
import org.microg.gms.gcm.NotificationData
import org.microg.gms.gcm.NotificationIdentifier
import org.microg.gms.gcm.UserInfo
import org.microg.gms.gcm.registeration.ChimeGmsRegistrationHelper
import org.microg.gms.settings.SettingsProvider
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/**
 * Google's "Is it you trying to sign in?" for Cyclon's own device account must never reach an owner (CYC-6246): the
 * account is not registered for prompts, gets no token to fetch one, and a prompt that arrives anyway is dropped.
 * Each check runs for an owner's account too, so it fails if prompts stop working altogether.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class DeviceAccountPromptTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val manager = AccountManager.get(context)
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private val device = Account(DeviceAccount.ADDRESSES.first(), AuthConstants.DEFAULT_ACCOUNT_TYPE)
    private val owner = Account("owner@example.com", AuthConstants.DEFAULT_ACCOUNT_TYPE)

    @Before
    fun bothAccountsAreOnThePhone() {
        val settings = "${context.packageName}.microg.settings"
        ShadowContentResolver.registerProviderInternal(settings, Robolectric.buildContentProvider(SettingsProvider::class.java)
            .create(ProviderInfo().apply { authority = settings }).get())
        shadowOf(context.packageManager).installPackage(PackageInfo().apply {
            packageName = Constants.GMS_PACKAGE_NAME
            versionName = "test"
            applicationInfo = ApplicationInfo().apply { packageName = Constants.GMS_PACKAGE_NAME }
        })
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        // The device account comes first, as on a phone set up by Cyclon, and is not marked yet.
        for ((account, id) in listOf(device to DEVICE_ID, owner to OWNER_ID)) {
            assertTrue(manager.addAccountExplicitly(account, "master-token", null))
            manager.setUserData(account, AuthConstants.GOOGLE_USER_ID, id)
        }
    }

    /** The real service, with placeholder text: host tests run without microG's compiled resources. */
    private fun receiver(): GcmReceiverService {
        @Suppress("DEPRECATION")
        val texts = object : Resources(context.assets, context.resources.displayMetrics, context.resources.configuration) {
            override fun getText(id: Int): CharSequence = "text"
        }
        val service = GcmReceiverService()
        ReflectionHelpers.callInstanceMethod<Unit>(ContextWrapper::class.java, service, "attachBaseContext",
            ClassParameter.from(Context::class.java, object : ContextWrapper(context) {
                override fun getResources(): Resources = texts
            }))
        service.registerTwoStepNotificationChannel()
        return service
    }

    /** Hands microG a prompt that carries everything needed to show it, so no token or request stands in the way. */
    private fun receivePrompt(userId: String) {
        val prompt = NotificationData(
            userInfo = UserInfo(userId = userId),
            identifier = NotificationIdentifier(uniqueId = "prompt-$userId"),
            content = NotificationContent(title = "Is it you trying to sign in?", description = "Tap to answer"),
            intentActions = IntentActions(primaryPayload = IntentPayload(extras = listOf(
                IntentExtra(key = "extra.url", value_ = "https://accounts.google.com/x")))),
        )
        receiver().receiver(
            Intent("org.microg.gms.gcm.MESSAGE_RECEIVE")
                .putExtra(GcmConstants.EXTRA_GCM_BODY, GMS_GCM_NOTIFICATIONS)
                .putExtra(GcmConstants.EXTRA_GMS_GNOTS_PAYLOAD, Base64.encodeToString(prompt.encode(), DEFAULT_FLAGS)))
    }

    @Test
    fun aPromptForTheDeviceAccountShowsNothing() {
        receivePrompt(DEVICE_ID)
        assertEquals(0, shadowOf(notifications).size())
        assertEquals(null, shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity)
    }

    @Test
    fun theSamePromptForTheOwnersAccountIsShown() {
        receivePrompt(OWNER_ID)
        assertEquals(1, shadowOf(notifications).size())
    }

    @Test
    fun theDeviceAccountGetsNoTokenForPrompts() {
        fun manager(account: Account) = AuthManager(context, account.name, context.packageName, GMS_NOTS_OAUTH_SERVICE)
        fun refusal(account: Account) = runCatching { manager(account).requestAuth(true) }.exceptionOrNull()?.message
        assertFalse(manager(device).isPermitted)
        assertEquals("Account unavailable", refusal(device))
        assertNotEquals("Account unavailable", refusal(owner))
    }

    @Test
    fun onlyTheOwnersAccountIsRegisteredForPrompts() {
        runBlocking { ChimeGmsRegistrationHelper(context).handleRegistration("push-address") }
        val tried = context.getSharedPreferences("chime_gms_accounts", Context.MODE_PRIVATE).all.values.joinToString()
        assertTrue("the owner's account must be tried", owner.name in tried)
        assertFalse("the device account must not be tried", device.name in tried)
    }

    private companion object {
        const val DEVICE_ID = "100000000000000000001"
        const val OWNER_ID = "100000000000000000002"
    }
}
