// Modified by Cyclon in 2026: Unit tests for GMS-parity SmsCodeBrowser and SmsCodeAutofill (CYC-4427).
/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.auth.phone

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.google.android.gms.auth.api.phone.SmsCodeAutofillClient.PermissionState
import com.google.android.gms.auth.api.phone.SmsCodeRetriever
import com.google.android.gms.auth.api.phone.SmsRetrieverStatusCodes
import com.google.android.gms.auth.api.phone.internal.IAutofillPermissionStateCallback
import com.google.android.gms.auth.api.phone.internal.IOngoingSmsRequestCallback
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SmsCodeRetrieverTest {

    private class FakeEligibility(
        var browserPackages: MutableSet<String> = mutableSetOf("com.android.chrome"),
        var autofillPackages: MutableSet<String> = mutableSetOf("com.example.autofill"),
        var platformSupported: Boolean = true,
    ) : SmsCodeEligibility {
        override fun isEligibleBrowser(packageName: String) = packageName in browserPackages
        override fun isAutofillPlatformSupported() = platformSupported
        override fun isEligibleAutofillService(packageName: String) = platformSupported && packageName in autofillPackages
    }

    private fun testCore(
        eligibility: FakeEligibility = FakeEligibility(),
        clock: () -> Long = { 1_000_000L },
        inbox: List<InboxSmsMessage> = emptyList(),
        broadcasts: MutableList<Intent> = mutableListOf(),
    ): SmsRetrieverCore {
        val context: Context = RuntimeEnvironment.getApplication()
        return SmsRetrieverCore(
            context = context,
            eligibility = eligibility,
            clock = clock,
            inboxReader = { since -> inbox.filter { it.dateMs > since } },
            permissionChecker = { true },
            broadcastSender = { broadcasts.add(it) },
            registerPlatformReceivers = false,
        )
    }

    private fun testLifecycle(): Lifecycle {
        lateinit var registry: LifecycleRegistry
        val owner = object : LifecycleOwner {
            override val lifecycle: Lifecycle
                get() = registry
        }
        registry = LifecycleRegistry(owner)
        registry.currentState = Lifecycle.State.STARTED
        return registry
    }

    @Test
    fun featuresMatchGmsSmsCodeBrowserAndAutofillVersions() {
        val byName = SMS_RETRIEVER_FEATURES.associate { it.name to it.version }
        assertEquals(2L, byName["sms_code_autofill"])
        assertEquals(2L, byName["sms_code_browser"])
        assertEquals(1L, byName["sms_retrieve"])
        assertEquals(3L, byName["user_consent"])
    }

    @Test
    fun webOtpDetectorMatchesGmsPattern() {
        assertEquals(
            "@example.com #123456",
            SmsCodeDetectors.extractWebOtpLine("Your verification code is 123456.\n\n@example.com #123456"),
        )
        assertEquals(
            "@login.bank.co.uk #482913",
            SmsCodeDetectors.extractWebOtpLine("Use 482913\r\n@login.bank.co.uk #482913\r\n\r\n"),
        )
        assertEquals(
            "@top.example.com #991122 @iframe.pay.com",
            SmsCodeDetectors.extractWebOtpLine("Code: 991122\n@top.example.com #991122 @iframe.pay.com"),
        )
        assertEquals(
            "@app.io #AB12CD",
            SmsCodeDetectors.extractWebOtpLine("OTP: @app.io #AB12CD"),
        )
        assertNull(SmsCodeDetectors.extractWebOtpLine("Your verification code is 482913."))
        assertNull(SmsCodeDetectors.extractWebOtpLine("Email support@example.com for help"))
        assertNull(SmsCodeDetectors.extractWebOtpLine("@example.com without hash"))
        assertNull(SmsCodeDetectors.extractWebOtpLine("@example.com #123456\nDo not share this code"))
        assertNull(SmsCodeDetectors.extractWebOtpLine(""))
    }

    @Test
    fun autofillOtpDetectorMatchesGmsPattern() {
        assertEquals("482913", SmsCodeDetectors.extractAutofillOtp("Your verification code is 482913."))
        assertEquals("482913", SmsCodeDetectors.extractAutofillOtp("G-482913 is your Google verification code."))
        assertEquals("AB12CD", SmsCodeDetectors.extractAutofillOtp("Code: AB12CD"))
        assertEquals("482913", SmsCodeDetectors.extractAutofillOtp("認証コード：482913です"))
        assertNull(SmsCodeDetectors.extractAutofillOtp("See you at noon"))
        assertNull(SmsCodeDetectors.extractAutofillOtp("Short 123"))
        assertNull(SmsCodeDetectors.extractAutofillOtp("Too long 12345678901"))
    }

    @Test
    fun browserRejectsIneligibleCallerWithApiNotAvailable() = runBlocking {
        val broadcasts = mutableListOf<Intent>()
        val core = testCore(broadcasts = broadcasts)

        val status = core.startSmsCodeBrowser("com.untrusted.app")
        assertEquals(SmsRetrieverStatusCodes.API_NOT_AVAILABLE, status.statusCode)
        assertTrue(broadcasts.isEmpty())
        assertEquals(0, core.activeRequestCount())
    }

    @Test
    fun browserDeliversRecentInboxMatchImmediately() = runBlocking {
        val now = 1_000_000L
        val broadcasts = mutableListOf<Intent>()
        val core = testCore(
            clock = { now },
            inbox = listOf(
                InboxSmsMessage(now - 10_000L, "22395", "Your code is 482913\n@shop.example.com #482913"),
            ),
            broadcasts = broadcasts,
        )

        val status = core.startSmsCodeBrowser("com.android.chrome")
        assertEquals(CommonStatusCodes.SUCCESS, status.statusCode)
        assertEquals(0, core.activeRequestCount())
        assertEquals(1, broadcasts.size)
        val intent = broadcasts.single()
        assertEquals(SmsCodeRetriever.SMS_CODE_RETRIEVED_ACTION, intent.action)
        assertEquals("com.android.chrome", intent.`package`)
        assertEquals(CommonStatusCodes.SUCCESS, intent.getParcelableExtra<Status>(SmsCodeRetriever.EXTRA_STATUS)?.statusCode)
        assertEquals("@shop.example.com #482913", intent.getStringExtra(SmsCodeRetriever.EXTRA_SMS_CODE_LINE))
    }

    @Test
    fun browserIgnoresStaleInboxAndDeliversLiveWebOtpSms() = runBlocking {
        var now = 1_000_000L
        val broadcasts = mutableListOf<Intent>()
        val core = testCore(
            clock = { now },
            inbox = listOf(
                InboxSmsMessage(now - 90_000L, "22395", "Old code\n@old.example.com #111111"),
            ),
            broadcasts = broadcasts,
        )

        assertEquals(CommonStatusCodes.SUCCESS, core.startSmsCodeBrowser("com.android.chrome").statusCode)
        assertTrue(broadcasts.isEmpty())
        assertEquals(1, core.activeRequestCount())

        // Non-WebOTP SMS must not complete the browser request.
        now += 5_000L
        core.handleIncomingSmsMessage("22395", "Your verification code is 222222")
        assertTrue(broadcasts.isEmpty())
        assertEquals(1, core.activeRequestCount())

        // Origin-bound WebOTP SMS delivers the exact line and finishes the request.
        now += 5_000L
        core.handleIncomingSmsMessage("22395", "Your sign-in code is 654321\n@accounts.example.com #654321")
        assertEquals(0, core.activeRequestCount())
        assertEquals(1, broadcasts.size)
        assertEquals("@accounts.example.com #654321", broadcasts.single().getStringExtra(SmsCodeRetriever.EXTRA_SMS_CODE_LINE))
    }

    @Test
    fun browserRepeatedStartsExtendTimeoutAndDeliverOnce() = runBlocking {
        var now = 1_000_000L
        val broadcasts = mutableListOf<Intent>()
        val core = testCore(clock = { now }, broadcasts = broadcasts)

        assertEquals(CommonStatusCodes.SUCCESS, core.startSmsCodeBrowser("com.android.chrome").statusCode)
        now += 200_000L
        // Second call refreshes the 5-minute window and replaces the pending request.
        assertEquals(CommonStatusCodes.SUCCESS, core.startSmsCodeBrowser("com.android.chrome").statusCode)
        assertEquals(1, core.activeRequestCount())

        // Past the original 5-minute mark (t = 350s), the refreshed request is still alive.
        now += 150_000L
        core.handleIncomingSmsMessage("22395", "OTP\n@extend.example.com #777888")
        assertEquals(1, broadcasts.size)
        assertEquals(CommonStatusCodes.SUCCESS, broadcasts.single().getParcelableExtra<Status>(SmsCodeRetriever.EXTRA_STATUS)?.statusCode)
        assertEquals("@extend.example.com #777888", broadcasts.single().getStringExtra(SmsCodeRetriever.EXTRA_SMS_CODE_LINE))
        assertEquals(0, core.activeRequestCount())
    }

    @Test
    fun browserTimeoutSendsSmsCodeRetrievedTimeoutBroadcast() = runBlocking {
        var now = 1_000_000L
        val broadcasts = mutableListOf<Intent>()
        val core = testCore(clock = { now }, broadcasts = broadcasts)

        assertEquals(CommonStatusCodes.SUCCESS, core.startSmsCodeBrowser("com.android.chrome").statusCode)
        now += SmsCodeDetectors.REQUEST_TIMEOUT_MS + 1_000L
        // Trigger expiry sweep via an unrelated incoming message.
        core.handleIncomingSmsMessage("22395", "hello")
        assertEquals(1, broadcasts.size)
        val intent = broadcasts.single()
        assertEquals(SmsCodeRetriever.SMS_CODE_RETRIEVED_ACTION, intent.action)
        assertEquals(CommonStatusCodes.TIMEOUT, intent.getParcelableExtra<Status>(SmsCodeRetriever.EXTRA_STATUS)?.statusCode)
        assertNull(intent.getStringExtra(SmsCodeRetriever.EXTRA_SMS_CODE_LINE))
    }

    @Test
    fun browserRevokedMidFlightSendsApiNotAvailableBroadcast() = runBlocking {
        val eligibility = FakeEligibility()
        val broadcasts = mutableListOf<Intent>()
        val core = testCore(eligibility = eligibility, broadcasts = broadcasts)

        assertEquals(CommonStatusCodes.SUCCESS, core.startSmsCodeBrowser("com.android.chrome").statusCode)
        eligibility.browserPackages.clear()
        core.handleIncomingSmsMessage("22395", "Code\n@example.com #123456")
        assertEquals(1, broadcasts.size)
        assertEquals(
            SmsRetrieverStatusCodes.API_NOT_AVAILABLE,
            broadcasts.single().getParcelableExtra<Status>(SmsCodeRetriever.EXTRA_STATUS)?.statusCode,
        )
        assertNull(broadcasts.single().getStringExtra(SmsCodeRetriever.EXTRA_SMS_CODE_LINE))
    }

    @Test
    fun autofillInboxLiveDeliveryAndConcurrentBrowserDispatch() = runBlocking {
        val now = 2_000_000L
        val broadcasts = mutableListOf<Intent>()
        val eligibility = FakeEligibility()

        // Platform unsupported (< API 28) returns PLATFORM_NOT_SUPPORTED.
        eligibility.platformSupported = false
        val unsupportedCore = testCore(eligibility = eligibility, clock = { now }, broadcasts = broadcasts)
        assertEquals(
            SmsRetrieverStatusCodes.PLATFORM_NOT_SUPPORTED,
            unsupportedCore.startSmsCodeAutofill("com.example.autofill").statusCode,
        )

        // Eligible autofill hits recent inbox immediately with EXTRA_SMS_CODE.
        eligibility.platformSupported = true
        val inboxCore = testCore(
            eligibility = eligibility,
            clock = { now },
            inbox = listOf(InboxSmsMessage(now - 5_000L, "22395", "G-482913 is your code")),
            broadcasts = broadcasts,
        )
        assertEquals(CommonStatusCodes.SUCCESS, inboxCore.startSmsCodeAutofill("com.example.autofill").statusCode)
        assertEquals(1, broadcasts.size)
        assertEquals("482913", broadcasts.single().getStringExtra(SmsCodeRetriever.EXTRA_SMS_CODE))
        broadcasts.clear()

        // Concurrent Browser + Autofill both receive broadcasts from one incoming WebOTP SMS.
        val liveCore = testCore(eligibility = eligibility, clock = { now }, broadcasts = broadcasts)
        assertEquals(CommonStatusCodes.SUCCESS, liveCore.startSmsCodeBrowser("com.android.chrome").statusCode)
        assertEquals(CommonStatusCodes.SUCCESS, liveCore.startSmsCodeAutofill("com.example.autofill").statusCode)
        liveCore.handleIncomingSmsMessage("22395", "Your code is 819273\n@bank.example.com #819273")

        assertEquals(2, broadcasts.size)
        val byPkg = broadcasts.associateBy { it.`package` }
        assertEquals("@bank.example.com #819273", byPkg["com.android.chrome"]?.getStringExtra(SmsCodeRetriever.EXTRA_SMS_CODE_LINE))
        assertEquals("819273", byPkg["com.example.autofill"]?.getStringExtra(SmsCodeRetriever.EXTRA_SMS_CODE))
        assertEquals(0, liveCore.activeRequestCount())
    }

    @Test
    fun serviceChecksAutofillEligibilityAndOngoingRequests() {
        val core = testCore()
        val lifecycle = testLifecycle()

        // Ineligible caller gets API_NOT_AVAILABLE on both checkAutofillPermissionState and checkOngoingSmsRequest.
        val ineligibleService = SmsRetrieverServiceImpl(core, "com.random.app", lifecycle)
        var permStatus: Status? = null
        var permState = -1
        ineligibleService.checkAutofillPermissionState(object : IAutofillPermissionStateCallback.Stub() {
            override fun onCheckPermissionStateResult(status: Status, state: Int) {
                permStatus = status
                permState = state
            }
        })
        assertEquals(SmsRetrieverStatusCodes.API_NOT_AVAILABLE, permStatus?.statusCode)
        assertEquals(PermissionState.NONE, permState)

        var ongoingStatus: Status? = null
        var ongoingResult = true
        ineligibleService.checkOngoingSmsRequest("com.target.app", object : IOngoingSmsRequestCallback.Stub() {
            override fun onHasOngoingSmsRequestResult(status: Status, hasOngoing: Boolean) {
                ongoingStatus = status
                ongoingResult = hasOngoing
            }
        })
        assertEquals(SmsRetrieverStatusCodes.API_NOT_AVAILABLE, ongoingStatus?.statusCode)
        assertFalse(ongoingResult)

        // Eligible autofill service gets GRANTED and false when only browser/autofill requests are active.
        runBlocking {
            core.startSmsCodeBrowser("com.android.chrome")
            core.startSmsCodeAutofill("com.example.autofill")
        }
        val autofillService = SmsRetrieverServiceImpl(core, "com.example.autofill", lifecycle)
        autofillService.checkAutofillPermissionState(object : IAutofillPermissionStateCallback.Stub() {
            override fun onCheckPermissionStateResult(status: Status, state: Int) {
                permStatus = status
                permState = state
            }
        })
        assertEquals(CommonStatusCodes.SUCCESS, permStatus?.statusCode)
        assertEquals(PermissionState.GRANTED, permState)

        autofillService.checkOngoingSmsRequest("com.android.chrome", object : IOngoingSmsRequestCallback.Stub() {
            override fun onHasOngoingSmsRequestResult(status: Status, hasOngoing: Boolean) {
                ongoingStatus = status
                ongoingResult = hasOngoing
            }
        })
        assertEquals(CommonStatusCodes.SUCCESS, ongoingStatus?.statusCode)
        assertFalse(ongoingResult)
    }

    @Test
    fun browserRegistersBeforeInboxQueryAndDeliversOnceWhenLiveSmsRacesInbox() = runBlocking {
        val now = 3_000_000L
        val broadcasts = mutableListOf<Intent>()
        lateinit var core: SmsRetrieverCore
        var activeDuringInboxQuery = -1
        core = SmsRetrieverCore(
            context = RuntimeEnvironment.getApplication(),
            eligibility = FakeEligibility(),
            clock = { now },
            inboxReader = {
                activeDuringInboxQuery = core.activeRequestCount()
                // Live SMS arrives while the inbox query is still in flight.
                core.handleIncomingSmsMessage("22395", "Live\n@race.example.com #111222")
                listOf(InboxSmsMessage(now - 1_000L, "22395", "Inbox\n@race.example.com #333444"))
            },
            permissionChecker = { true },
            broadcastSender = { broadcasts.add(it) },
            registerPlatformReceivers = false,
        )

        assertEquals(CommonStatusCodes.SUCCESS, core.startSmsCodeBrowser("com.android.chrome").statusCode)
        assertEquals(1, activeDuringInboxQuery)
        assertEquals(1, broadcasts.size)
        assertEquals("@race.example.com #111222", broadcasts.single().getStringExtra(SmsCodeRetriever.EXTRA_SMS_CODE_LINE))
        assertEquals(0, core.activeRequestCount())
    }

    @Test
    fun androidBrowserEligibilityRejectsHostScopedDeepLinkHandler() {
        val app = RuntimeEnvironment.getApplication()
        val shadowPm = Shadows.shadowOf(app.packageManager)

        val generalFilter = IntentFilter(Intent.ACTION_VIEW).apply {
            addCategory(Intent.CATEGORY_DEFAULT)
            addCategory(Intent.CATEGORY_BROWSABLE)
            addDataScheme("http")
        }
        val browserResolve = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = "org.mozilla.firefox"
                name = "org.mozilla.firefox.BrowserActivity"
            }
            filter = generalFilter
        }
        val deepLinkFilter = IntentFilter(Intent.ACTION_VIEW).apply {
            addCategory(Intent.CATEGORY_DEFAULT)
            addCategory(Intent.CATEGORY_BROWSABLE)
            addDataScheme("http")
            addDataAuthority("example.com", null)
        }
        val deepLinkResolve = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = "com.evil.deeplink"
                name = "com.evil.deeplink.LinkActivity"
            }
            filter = deepLinkFilter
        }
        val resolverResolve = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = "android"
                name = "com.android.internal.app.ResolverActivity"
            }
        }
        val defaultProbe = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("http://"))
        shadowPm.addResolveInfoForIntent(defaultProbe, resolverResolve)
        val browsableProbe = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("http://")).addCategory(Intent.CATEGORY_BROWSABLE)
        shadowPm.addResolveInfoForIntent(browsableProbe, listOf(browserResolve, deepLinkResolve))

        val eligibility = AndroidSmsCodeEligibility(app)
        assertTrue(eligibility.isEligibleBrowser("org.mozilla.firefox"))
        assertFalse(eligibility.isEligibleBrowser("com.evil.deeplink"))
    }
}
