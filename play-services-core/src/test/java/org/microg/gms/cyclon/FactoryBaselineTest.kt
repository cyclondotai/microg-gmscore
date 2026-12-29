/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.cyclon

import android.accounts.Account
import android.accounts.AccountManager
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ProviderInfo
import android.os.Bundle
import android.os.Process
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.checkin.CheckinLock
import org.microg.gms.checkin.CheckinService
import org.microg.gms.checkin.LastCheckinInfo
import org.microg.gms.gservices.GServices
import org.microg.gms.gservices.GServicesProvider
import org.microg.gms.settings.SettingsContract
import org.microg.gms.settings.SettingsProvider
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowSystemProperties
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicBoolean

private const val DEVICE = "cyclondevice@gmail.com"
private const val OWNER = "owner@example.invalid"
private const val DEVICE_TOKEN = "synthetic-device-token"
private const val OWNER_TOKEN = "synthetic-owner-token"
private const val ANDROID_ID = 1234567890123456789L
private const val SECURITY_TOKEN = -987654321012345678L // gitleaks:allow synthetic test value
private const val NOW = 1_800_000_000_000L

private fun account(name: String) = Account(name, "com.google")

/** Stands for the process dying at that step: unlike an exception, restore cannot catch it and answer. */
private class ProcessDeath : Error()

private class FakeHost : FactoryBaselineHost {
    var info = LastCheckinInfo(NOW - 1000, ANDROID_ID, SECURITY_TOKEN, "1-synthetic", "version", "device-version")
    val accounts = mutableListOf(account(OWNER), account(DEVICE))
    val devices = mutableSetOf(DEVICE)
    val passwords = mutableMapOf(DEVICE to DEVICE_TOKEN, OWNER to OWNER_TOKEN)
    val data = mutableMapOf(
        DEVICE to mutableMapOf("GoogleUserId" to "1001", "services" to "mail,android", "flags" to "1", "firstName" to "Device"),
        OWNER to mutableMapOf("GoogleUserId" to "2002", "services" to "owner-service"),
    )
    var accepted = true
    var digest: String? = null
    var identity: String? = null
    var pin = CorePin.OK
    var coreReply: String? = "ok"
    var addResult = true
    var addFailure: Exception? = null
    var enrollmentResult = true
    val sealed = mutableListOf<ByteArray>()
    val calls = mutableListOf<String>()
    val readAccounts = mutableSetOf<String>()
    var added: Triple<Account, String, Map<String, String>>? = null
    var written: LastCheckinInfo? = null
    var restoredKey: String? = null
    var marker: String? = null
    var lockTaken = false
    var writeFailure: Throwable? = null
    var gcmFailure: Throwable? = null
    var enableFailure: Throwable? = null
    var clearFailure: Throwable? = null
    var gcmOn = false
    var checkinOn = false
    /** Runs once after the next identity, account or marker read has taken its value, like another thread between two reads. */
    var duringNextRead: (() -> Unit)? = null

    private fun <T> read(value: T): T {
        duringNextRead?.also { duringNextRead = null }?.invoke()
        return value
    }

    override fun now() = NOW
    override fun checkin() = read(info)
    override fun checkinEnabled() = true
    override fun googleAccounts() = read(accounts.toList())
    override fun isDevice(account: Account) = account.name in devices
    override fun password(account: Account): String? {
        readAccounts += account.name
        return passwords[account.name]
    }
    override fun userData(account: Account, key: String): String? {
        readAccounts += account.name
        return data[account.name]?.get(key)
    }
    override fun enrollmentAccepted(name: String, androidId: Long) = accepted
    override fun sealedDigest() = digest
    override fun sealedIdentity() = identity
    override fun storeSealed(digest: String, identity: String) { this.digest = digest; this.identity = identity }
    override fun corePin() = pin
    override fun sealToCore(payload: ByteArray): String? {
        sealed += payload.copyOf()
        return coreReply
    }
    override fun addAccount(account: Account, masterToken: String, userData: Map<String, String>): Boolean {
        calls += "addAccount"
        addFailure?.let { throw it }
        if (addResult) {
            accounts += account
            devices += account.name
            passwords[account.name] = masterToken
            data[account.name] = userData.toMutableMap()
            added = Triple(account, masterToken, userData)
        }
        return addResult
    }
    override fun hideFromApps() { calls += "hide" }
    override fun restoreEnrollment(key: String): Boolean {
        calls += "enrollment"
        restoredKey = key
        return enrollmentResult
    }
    override fun writeCheckin(info: LastCheckinInfo, restoreMarker: String) {
        calls += "checkin"
        writeFailure?.let { throw it }
        written = info
        this.info = info
        marker = restoreMarker
    }
    override fun restoreMarker() = read(marker)
    override fun clearRestoreMarker() {
        calls += "clearMarker"
        clearFailure?.let { throw it }
        marker = null
    }
    override fun tryCheckinLock(block: () -> String) = if (lockTaken) null else block()
    override fun enableGcm() {
        calls += "gcm"
        gcmFailure?.let { throw it }
        gcmOn = true
    }
    override fun enableCheckin() {
        calls += "enableCheckin"
        enableFailure?.let { throw it }
        checkinOn = true
    }
}

private fun wiped() = FakeHost().apply {
    info = LastCheckinInfo(0, 0, 0, SettingsContract.CheckIn.INITIAL_DIGEST, "", "")
    accounts.clear()
    devices.clear()
    passwords.clear()
    data.clear()
}

/** A Core that keeps the payload of every seal and answers [reply]. */
internal fun installSealingCore(context: Context, coreUid: Int, reply: () -> String = { "ok" }): List<ByteArray> {
    val received = mutableListOf<ByteArray>()
    val core = object : android.content.ContentProvider() {
        override fun onCreate() = true
        override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
            assertEquals("seal_microg", method)
            assertEquals(1, extras!!.getInt("schema"))
            received += extras.getByteArray("microg")!!.copyOf()
            return Bundle().apply { putString("result", reply()) }
        }
        override fun query(u: android.net.Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?) = null
        override fun getType(u: android.net.Uri): String? = null
        override fun insert(u: android.net.Uri, v: android.content.ContentValues?): android.net.Uri? = null
        override fun delete(u: android.net.Uri, s: String?, a: Array<out String>?) = 0
        override fun update(u: android.net.Uri, v: android.content.ContentValues?, s: String?, a: Array<out String>?) = 0
    }
    core.attachInfo(context, ProviderInfo().apply { authority = FactoryBaseline.CORE_AUTHORITY })
    ShadowContentResolver.registerProviderInternal(FactoryBaseline.CORE_AUTHORITY, core)
    val coreApp = ApplicationInfo().apply {
        packageName = "ai.cyclon.core"
        uid = coreUid
        flags = ApplicationInfo.FLAG_SYSTEM
    }
    shadowOf(context.packageManager).installPackage(PackageInfo().apply {
        packageName = "ai.cyclon.core"
        applicationInfo = coreApp
        providers = arrayOf(ProviderInfo().apply {
            packageName = "ai.cyclon.core"
            name = "ai.cyclon.core.setup.FactoryBaselineProvider"
            authority = FactoryBaseline.CORE_AUTHORITY
            applicationInfo = coreApp
        })
    })
    return received
}

/** A phone set up by invite: checked in, with at most its owner's own Google account. */
private fun withoutDeviceAccount() = FakeHost().apply {
    accounts.remove(account(DEVICE))
    devices.clear()
}

/** What such a phone seals, byte for byte. Core's FactoryBaselineSchemaTest accepts the same text. */
private const val CHECKIN_ONLY = """{"schema":2,"checkin":{"androidId":"1234567890123456789",""" +
    """"securityToken":"-987654321012345678","digest":"1-synthetic","lastCheckin":1799999999000,""" + // gitleaks:allow synthetic
    """"versionInfo":"version","deviceDataVersionInfo":"device-version","enabled":true}}"""

private fun checkinOnly(mutate: (JSONObject) -> Unit = {}): ByteArray =
    JSONObject(CHECKIN_ONLY).also(mutate).toString().toByteArray()

private fun payload(mutate: (JSONObject) -> Unit = {}): ByteArray {
    val host = FakeHost()
    val json = JSONObject(String(FactoryBaseline.encode(FactoryBaseline.buildBaseline(host)!!)))
    mutate(json)
    return json.toString().toByteArray()
}

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class FactoryBaselineTest {
    @After fun cleanup() {
        ShadowSystemProperties.override("cyclon.factory_baseline.microg_pending", "")
    }

    @Test fun sealHoldsTheDeviceAccountAndNeverReadsAnOwnerAccount() {
        val host = FakeHost()
        FactoryBaseline.seal(host)
        val bytes = host.sealed.single()
        val text = String(bytes)
        assertFalse(text.contains(OWNER))
        assertFalse(text.contains(OWNER_TOKEN))
        assertFalse(text.contains("owner-service"))
        assertEquals(setOf(DEVICE), host.readAccounts)

        val root = JSONObject(text)
        assertEquals(setOf("schema", "checkin", "enrollment", "deviceAccount"), root.keys().asSequence().toSet())
        val device = root.getJSONObject("deviceAccount")
        assertEquals(DEVICE, device.getString("name"))
        assertEquals(DEVICE_TOKEN, device.getString("masterToken"))
        val userData = device.getJSONObject("userData")
        assertEquals(setOf("cyclon_device_account", "GoogleUserId", "services"), userData.keys().asSequence().toSet())
        assertEquals("1", userData.getString("cyclon_device_account"))
        assertEquals(ANDROID_ID.toString(), root.getJSONObject("checkin").getString("androidId"))
        assertEquals(EnrollmentSession.keyFor(DEVICE, ANDROID_ID), root.getJSONObject("enrollment").getString("key"))
        assertNotNull(FactoryBaseline.parse(bytes))
    }

    @Test fun aPhoneWithoutTheDeviceAccountSealsItsCheckinAloneAndNothingOfItsOwner() {
        for (host in listOf(withoutDeviceAccount(), withoutDeviceAccount().apply { accounts.clear() })) {
            FactoryBaseline.seal(host)
            assertEquals(CHECKIN_ONLY, String(host.sealed.single()))
            assertTrue(host.readAccounts.isEmpty())
            assertNotNull(host.digest)
            FactoryBaseline.seal(host)
            assertEquals(1, host.sealed.size)
        }
    }

    @Test fun aCheckinOnlySealNeedsAnIdentityAndNoUnfinishedRestore() {
        for (incomplete in listOf(
            withoutDeviceAccount().apply { info = info.copy(androidId = 0) },
            withoutDeviceAccount().apply { info = info.copy(securityToken = 0) },
            withoutDeviceAccount().apply { marker = "unfinished" },
        )) {
            FactoryBaseline.seal(incomplete)
            assertTrue(incomplete.sealed.isEmpty())
        }
    }

    /** Both shapes from one phone: the account is added after its first check-in, registered, and later removed. */
    @Test fun aPhoneThatGetsTheDeviceAccountSealsItOnlyOnceRegistered() {
        val host = withoutDeviceAccount()
        FactoryBaseline.seal(host)
        host.accounts += account(DEVICE)
        host.devices += DEVICE
        host.accepted = false
        FactoryBaseline.seal(host)
        assertEquals("an unregistered device account is sealed as neither shape", 1, host.sealed.size)

        host.accepted = true
        FactoryBaseline.seal(host)
        assertEquals(2, host.sealed.size)
        assertEquals(DEVICE, FactoryBaseline.parse(host.sealed.last())!!.account!!.name)

        // Core refuses to put a check-in alone over a sealed account, so it stays unrecorded and nothing is lost.
        val accountDigest = host.digest
        host.accounts.remove(account(DEVICE))
        host.devices.clear()
        host.coreReply = "error"
        FactoryBaseline.seal(host)
        assertNull(FactoryBaseline.parse(host.sealed.last())!!.account)
        assertEquals(accountDigest, host.digest)
    }

    @Test fun aSealDuringAnAccountRestoreNeverSealsItsCheckinAlone() {
        val host = wiped()
        host.duringNextRead = { assertEquals(FactoryBaseline.APPLIED, FactoryBaseline.restore(host, payload())) }
        FactoryBaseline.seal(host)
        assertTrue(host.sealed.isEmpty())
        FactoryBaseline.seal(host)
        assertEquals(DEVICE, FactoryBaseline.parse(host.sealed.single())!!.account!!.name)
    }

    @Test fun aCheckinSealsOnlyAPhoneWithoutTheDeviceAccount() {
        assertTrue(FactoryBaseline.sealsAfterCheckin(withoutDeviceAccount()))
        for (accepted in listOf(true, false)) {
            assertFalse(FactoryBaseline.sealsAfterCheckin(FakeHost().apply { this.accepted = accepted }))
        }
    }

    /** Each check-in changes the payload, so what counts is whether Core has this ID and token. */
    @Test fun aCheckinOffersAChangedIdentityUntilCoreHasTakenIt() {
        val host = withoutDeviceAccount()
        fun checkin(change: LastCheckinInfo.() -> LastCheckinInfo): Boolean {
            host.info = host.info.copy(lastCheckin = host.info.lastCheckin + 1).change()
            return FactoryBaseline.sealsAfterCheckin(host).also { if (it) FactoryBaseline.seal(host) }
        }
        host.coreReply = "error"
        assertTrue(checkin { this })
        host.coreReply = "ok"
        assertTrue("the first seal failed", checkin { this })
        assertFalse(checkin { this })

        for (changed in listOf<LastCheckinInfo.() -> LastCheckinInfo>(
            { copy(androidId = androidId - 1) }, { copy(securityToken = securityToken + 1) },
        )) {
            host.coreReply = "error"
            assertTrue(checkin(changed))
            assertTrue("Core still has the one before", checkin { this })
            host.coreReply = "ok"
            assertTrue(checkin { this })
            assertFalse(checkin { this })
        }
        assertFalse(host.identity!!.contains(host.info.androidId.toString()))
    }

    @Test fun aCheckinOnlyRestoreWritesTheIdentityAndTouchesNoAccount() {
        val unregistered = wiped().apply {
            accounts += account(DEVICE)
            devices += DEVICE
        }
        for (host in listOf(wiped(), wiped().apply { accounts += account(OWNER) }, unregistered)) {
            val before = host.accounts.toList()
            assertEquals(FactoryBaseline.APPLIED, FactoryBaseline.restore(host, checkinOnly()))
            assertEquals(listOf("checkin", "gcm", "enableCheckin", "clearMarker"), host.calls)
            assertEquals(before, host.accounts)
            assertNull(host.restoredKey)
            val written = host.written!!
            assertEquals(ANDROID_ID, written.androidId)
            assertEquals(SECURITY_TOKEN, written.securityToken)
            // CYC-3890: the initial digest and an aged time make the next check-in run now and refill GServices.
            assertEquals(SettingsContract.CheckIn.INITIAL_DIGEST, written.digest)
            assertEquals(NOW - CheckinService.REGULAR_CHECKIN_INTERVAL - 60_000, written.lastCheckin)
            assertEquals("provisioned", FactoryBaseline.state(host))
        }
    }

    @Test fun aCheckinOnlyRestoreRefusesAPhoneThatAlreadyCheckedIn() {
        val host = wiped().apply { info = info.copy(androidId = 42) }
        assertEquals(FactoryBaseline.TARGET_PROVISIONED, FactoryBaseline.restore(host, checkinOnly()))
        assertTrue(host.calls.isEmpty())
    }

    @Test fun anInterruptedCheckinOnlyRestoreIsFinishedByTheNextAttempt() {
        val beforeCommit = wiped().apply { writeFailure = ProcessDeath() }
        assertThrows(ProcessDeath::class.java) { FactoryBaseline.restore(beforeCommit, checkinOnly()) }
        assertEquals("empty", FactoryBaseline.state(beforeCommit))
        beforeCommit.writeFailure = null
        assertEquals(FactoryBaseline.APPLIED, FactoryBaseline.restore(beforeCommit, checkinOnly()))

        val steps = listOf<(FakeHost, Throwable?) -> Unit>(
            { host, failure -> host.gcmFailure = failure },
            { host, failure -> host.enableFailure = failure },
            { host, failure -> host.clearFailure = failure },
        )
        for (arm in steps) for (failure in listOf(IllegalArgumentException("not saved"), ProcessDeath())) {
            val host = wiped()
            arm(host, failure)
            if (failure is ProcessDeath) assertThrows(ProcessDeath::class.java) { FactoryBaseline.restore(host, checkinOnly()) }
            else assertEquals(FactoryBaseline.BUSY, FactoryBaseline.restore(host, checkinOnly()))
            assertEquals(ANDROID_ID, host.info.androidId)
            assertEquals("partial", FactoryBaseline.state(host))

            arm(host, null)
            host.calls.clear()
            assertEquals(FactoryBaseline.APPLIED, FactoryBaseline.restore(host, checkinOnly()))
            assertEquals(listOf("gcm", "enableCheckin", "clearMarker"), host.calls)
            assertEquals("provisioned", FactoryBaseline.state(host))
        }
    }

    /** The marker names its shape: the same Android ID in the other shape finishes the restore but is not that baseline. */
    @Test fun theOtherShapeFinishesAnInterruptedRestoreWithoutCountingAsIt() {
        for ((first, second) in listOf(checkinOnly() to payload(), payload() to checkinOnly())) {
            val host = wiped().apply { gcmFailure = ProcessDeath() }
            assertThrows(ProcessDeath::class.java) { FactoryBaseline.restore(host, first) }
            val accounts = host.accounts.toList()
            host.gcmFailure = null
            assertEquals(FactoryBaseline.TARGET_PROVISIONED, FactoryBaseline.restore(host, second))
            assertEquals(accounts, host.accounts)
            assertEquals(ANDROID_ID, host.info.androidId)
            assertEquals("provisioned", FactoryBaseline.state(host))
        }
    }

    @Test fun parseNeverTakesOneShapeForTheOther() {
        assertNull(FactoryBaseline.parse(checkinOnly())!!.account)
        assertNotNull(FactoryBaseline.parse(payload())!!.account)
        val invalid = listOf(
            payload { it.remove("enrollment"); it.remove("deviceAccount") },
            payload { it.put("schema", 2) },
            checkinOnly { it.put("schema", 1) },
            checkinOnly { it.put("schema", 3) },
            checkinOnly { it.put("schema", "2") },
            checkinOnly { it.put("deviceAccount", JSONObject()) },
            checkinOnly { it.put("extra", 1) },
            checkinOnly { it.remove("checkin") },
            checkinOnly { it.getJSONObject("checkin").put("androidId", "0") },
            checkinOnly { it.getJSONObject("checkin").put("securityToken", "0") },
            checkinOnly { it.getJSONObject("checkin").put("extra", "x") },
            checkinOnly { it.getJSONObject("checkin").remove("digest") },
            // Core's FactoryBaselineSchema refuses these too.
            checkinOnly { it.getJSONObject("checkin").put("lastCheckin", -1L) },
            checkinOnly { it.getJSONObject("checkin").put("digest", "x".repeat(1_025)) },
            checkinOnly { it.getJSONObject("checkin").put("versionInfo", "a\u0000b") },
            checkinOnly { it.getJSONObject("checkin").put("deviceDataVersionInfo", "x".repeat(1_025)) },
            payload { it.getJSONObject("deviceAccount").getJSONObject("userData").put("services", "x".repeat(8_193)) },
        )
        for ((index, bytes) in invalid.withIndex()) assertNull("case $index", FactoryBaseline.parse(bytes))
    }

    @Test fun sealSkipsWhenTwoAccountsClaimToBeTheDevice() {
        val host = FakeHost().apply {
            accounts += account("second@example.invalid")
            devices += "second@example.invalid"
        }
        FactoryBaseline.seal(host)
        assertTrue(host.sealed.isEmpty())
        assertTrue(host.readAccounts.isEmpty())
    }

    @Test fun sealNeedsCheckinTokenAndAcceptedReceipt() {
        for (incomplete in listOf(
            FakeHost().apply { info = info.copy(androidId = 0) },
            FakeHost().apply { info = info.copy(securityToken = 0) },
            FakeHost().apply { accepted = false },
            FakeHost().apply { passwords.remove(DEVICE) },
        )) {
            FactoryBaseline.seal(incomplete)
            assertTrue(incomplete.sealed.isEmpty())
        }
    }

    @Test fun sealStoresTheDigestOnlyAfterCoreAcceptsAndDoesNotRepeat() {
        val host = FakeHost().apply { coreReply = "error" }
        FactoryBaseline.seal(host)
        assertNull(host.digest)
        host.coreReply = "ok"
        FactoryBaseline.seal(host)
        assertNotNull(host.digest)
        assertEquals(2, host.sealed.size)
        FactoryBaseline.seal(host)
        assertEquals(2, host.sealed.size)
        host.info = host.info.copy(lastCheckin = NOW)
        FactoryBaseline.seal(host)
        assertEquals(3, host.sealed.size)
    }

    @Test fun sealNeverCallsACoreAuthorityHeldByAnotherPackage() {
        for (pin in listOf(CorePin.MISMATCH, CorePin.ABSENT)) {
            val host = FakeHost().apply { this.pin = pin }
            FactoryBaseline.seal(host)
            assertTrue(host.sealed.isEmpty())
            assertNull(host.digest)
        }
    }

    @Test fun corePinNeedsTheSystemCorePackage() {
        fun provider(name: String, flags: Int) = ProviderInfo().apply {
            packageName = name
            applicationInfo = ApplicationInfo().apply { this.flags = flags }
        }
        assertEquals(CorePin.ABSENT, FactoryBaseline.pinCore(null))
        assertEquals(CorePin.OK, FactoryBaseline.pinCore(provider("ai.cyclon.core", ApplicationInfo.FLAG_SYSTEM)))
        assertEquals(CorePin.MISMATCH, FactoryBaseline.pinCore(provider("ai.cyclon.core", 0)))
        assertEquals(CorePin.MISMATCH, FactoryBaseline.pinCore(provider("com.example.other", ApplicationInfo.FLAG_SYSTEM)))
    }

    @Test fun restoreRunsInOrderWithIdentityLast() {
        val host = wiped()
        assertEquals(FactoryBaseline.APPLIED, FactoryBaseline.restore(host, payload()))
        assertEquals(listOf("addAccount", "hide", "enrollment", "checkin", "gcm", "enableCheckin", "clearMarker"), host.calls)
        val (account, token, userData) = host.added!!
        assertEquals(account(DEVICE), account)
        assertEquals(DEVICE_TOKEN, token)
        assertEquals(mapOf("cyclon_device_account" to "1", "GoogleUserId" to "1001", "services" to "mail,android"), userData)
        assertEquals(EnrollmentSession.keyFor(DEVICE, ANDROID_ID), host.restoredKey)
        val written = host.written!!
        assertEquals(ANDROID_ID, written.androidId)
        assertEquals(SECURITY_TOKEN, written.securityToken)
        assertEquals(SettingsContract.CheckIn.INITIAL_DIGEST, written.digest)
        assertEquals("version", written.versionInfo)
        assertEquals("device-version", written.deviceDataVersionInfo)
    }

    @Test fun restoreAgesARecentCheckinSoItRunsNow() {
        val limit = NOW - CheckinService.REGULAR_CHECKIN_INTERVAL - 60_000
        fun restoredTime(sealed: Long): Long {
            val host = wiped()
            FactoryBaseline.restore(host, payload { it.getJSONObject("checkin").put("lastCheckin", sealed) })
            return host.written!!.lastCheckin
        }
        assertEquals(limit, restoredTime(NOW - 1000))
        assertEquals(limit, restoredTime(NOW + 1000))
        assertEquals(limit - 5, restoredTime(limit - 5))
        assertEquals(0, restoredTime(0))
    }

    @Test fun restoreResumesFromPartialWithoutAddingTheAccountAgain() {
        val host = wiped().apply {
            accounts += account(DEVICE)
            devices += DEVICE
        }
        assertEquals("partial", FactoryBaseline.state(host))
        assertEquals(FactoryBaseline.APPLIED, FactoryBaseline.restore(host, payload()))
        assertEquals(listOf("hide", "enrollment", "checkin", "gcm", "enableCheckin", "clearMarker"), host.calls)
        assertEquals("provisioned", FactoryBaseline.state(host))
    }

    @Test fun failedIdentityWriteIsBusyAndARetryApplies() {
        val host = wiped().apply { writeFailure = IllegalArgumentException("not saved") }
        assertEquals(FactoryBaseline.BUSY, FactoryBaseline.restore(host, payload()))
        assertNull(host.written)
        assertNull(host.marker)
        assertFalse(host.gcmOn || host.checkinOn)
        assertEquals("partial", FactoryBaseline.state(host))

        host.writeFailure = null
        assertEquals(FactoryBaseline.APPLIED, FactoryBaseline.restore(host, payload()))
        assertEquals("provisioned", FactoryBaseline.state(host))
    }

    @Test fun deathBeforeTheMarkerCommitRestartsTheRestore() {
        val host = wiped().apply { writeFailure = ProcessDeath() }
        assertThrows(ProcessDeath::class.java) { FactoryBaseline.restore(host, payload()) }
        assertNull(host.marker)
        assertEquals(0L, host.info.androidId)
        assertEquals("partial", FactoryBaseline.state(host))

        host.writeFailure = null
        assertEquals(FactoryBaseline.APPLIED, FactoryBaseline.restore(host, payload()))
        assertEquals(ANDROID_ID, host.info.androidId)
        assertTrue(host.gcmOn && host.checkinOn)
        assertEquals("provisioned", FactoryBaseline.state(host))
    }

    /** Each step after the identity commit, failing with an exception and with the process dying there. */
    @Test fun anInterruptedRestoreIsNeverProvisionedAndTheRetryFinishesIt() {
        val steps = listOf<Pair<(FakeHost, Throwable?) -> Unit, List<String>>>(
            Pair({ host, failure -> host.gcmFailure = failure }, listOf("gcm", "enableCheckin", "clearMarker")),
            Pair({ host, failure -> host.enableFailure = failure }, listOf("gcm", "enableCheckin", "clearMarker")),
            Pair({ host, failure -> host.clearFailure = failure }, listOf("gcm", "enableCheckin", "clearMarker")),
        )
        for ((arm, resumed) in steps) for (failure in listOf(IllegalArgumentException("not saved"), ProcessDeath())) {
            val host = wiped()
            arm(host, failure)
            if (failure is ProcessDeath) assertThrows(ProcessDeath::class.java) { FactoryBaseline.restore(host, payload()) }
            else assertEquals(FactoryBaseline.BUSY, FactoryBaseline.restore(host, payload()))

            assertEquals(EnrollmentSession.keyFor(DEVICE, ANDROID_ID), host.marker)
            assertEquals(ANDROID_ID, host.info.androidId)
            assertEquals("partial", FactoryBaseline.state(host))

            arm(host, null)
            host.calls.clear()
            assertEquals(FactoryBaseline.APPLIED, FactoryBaseline.restore(host, payload()))
            assertEquals(resumed, host.calls)
            assertTrue(host.gcmOn && host.checkinOn)
            assertNull(host.marker)
            assertEquals("provisioned", FactoryBaseline.state(host))
            assertEquals(FactoryBaseline.TARGET_PROVISIONED, FactoryBaseline.restore(host, payload()))
        }
    }

    @Test fun aRestoreLandingBetweenTheStatusReadsIsNotProvisionedUntilItFinishes() {
        val host = wiped().apply { gcmFailure = IllegalArgumentException("not saved") }
        host.duringNextRead = { assertEquals(FactoryBaseline.BUSY, FactoryBaseline.restore(host, payload())) }
        assertEquals("partial", FactoryBaseline.state(host))
        assertEquals(ANDROID_ID, host.info.androidId)
        assertEquals(EnrollmentSession.keyFor(DEVICE, ANDROID_ID), host.marker)
        assertTrue(!host.gcmOn && !host.checkinOn)

        host.gcmFailure = null
        host.duringNextRead = { assertEquals(FactoryBaseline.APPLIED, FactoryBaseline.restore(host, payload())) }
        assertEquals("provisioned", FactoryBaseline.state(host))
        assertTrue(host.gcmOn && host.checkinOn)
        assertNull(host.marker)
    }

    @Test fun anotherBaselineFinishesTheInterruptedRestoreAndKeepsItsIdentity() {
        val host = wiped().apply { gcmFailure = ProcessDeath() }
        assertThrows(ProcessDeath::class.java) { FactoryBaseline.restore(host, payload()) }
        host.gcmFailure = null
        val other = payload {
            it.getJSONObject("checkin").put("androidId", "77")
            it.getJSONObject("enrollment").put("key", EnrollmentSession.keyFor(DEVICE, 77))
        }
        assertEquals(FactoryBaseline.TARGET_PROVISIONED, FactoryBaseline.restore(host, other))
        assertEquals(ANDROID_ID, host.info.androidId)
        assertTrue(host.gcmOn && host.checkinOn)
        assertNull(host.marker)
        assertEquals("provisioned", FactoryBaseline.state(host))
    }

    @Test fun aCheckinIdentityAfterAnInterruptedRestoreIsKept() {
        val host = wiped().apply {
            info = info.copy(androidId = 42)
            marker = EnrollmentSession.keyFor(DEVICE, ANDROID_ID)
        }
        assertEquals("partial", FactoryBaseline.state(host))
        assertEquals(FactoryBaseline.TARGET_PROVISIONED, FactoryBaseline.restore(host, payload()))
        assertEquals(42L, host.info.androidId)
        assertNull(host.written)
        assertNull(host.marker)
        assertEquals("provisioned", FactoryBaseline.state(host))
    }

    @Test fun aMarkerWithoutAnIdentityDoesNotStickOnARefusedRestore() {
        val host = wiped().apply {
            accounts += account("other-device@example.invalid")
            devices += "other-device@example.invalid"
            marker = EnrollmentSession.keyFor(DEVICE, ANDROID_ID)
        }
        assertEquals(FactoryBaseline.TARGET_PROVISIONED, FactoryBaseline.restore(host, payload()))
        assertNull(host.marker)
    }

    @Test fun aTakenLockIsBusyAndTouchesNothing() {
        val host = wiped().apply { lockTaken = true }
        assertEquals(FactoryBaseline.BUSY, FactoryBaseline.restore(host, payload()))
        assertTrue(host.calls.isEmpty())
    }

    @Test fun sealWaitsForAnUnfinishedRestore() {
        val host = FakeHost().apply { marker = EnrollmentSession.keyFor(DEVICE, ANDROID_ID) }
        FactoryBaseline.seal(host)
        assertTrue(host.sealed.isEmpty())
        host.marker = null
        FactoryBaseline.seal(host)
        assertEquals(1, host.sealed.size)
    }

    @Test fun restoreRefusesAPhoneThatAlreadyCheckedIn() {
        val host = wiped().apply { info = info.copy(androidId = 42) }
        assertEquals(FactoryBaseline.TARGET_PROVISIONED, FactoryBaseline.restore(host, payload()))
        assertTrue(host.calls.isEmpty())
    }

    @Test fun restoreRefusesADifferentDeviceAccount() {
        val host = wiped().apply {
            accounts += account("other-device@example.invalid")
            devices += "other-device@example.invalid"
        }
        assertEquals(FactoryBaseline.TARGET_PROVISIONED, FactoryBaseline.restore(host, payload()))
        assertTrue(host.calls.isEmpty())
    }

    @Test fun restoreNeverAdoptsAnOwnerAccountOfTheSameName() {
        val sealedName = "renamed-device@example.invalid"
        val bytes = payload {
            val device = it.getJSONObject("deviceAccount")
            device.put("name", sealedName)
            it.getJSONObject("enrollment").put("key", EnrollmentSession.keyFor(sealedName, ANDROID_ID))
        }
        val host = wiped().apply { accounts += account(sealedName) }
        assertEquals(FactoryBaseline.TARGET_PROVISIONED, FactoryBaseline.restore(host, bytes))
        assertTrue(host.calls.isEmpty())
    }

    @Test fun restoreKeepsAnOwnerAccountOfAnotherName() {
        val host = wiped().apply { accounts += account(OWNER) }
        assertEquals(FactoryBaseline.APPLIED, FactoryBaseline.restore(host, payload()))
        assertTrue(account(OWNER) in host.accounts)
    }

    @Test fun refusedAccountCreationIsBusyAndWritesNoIdentity() {
        for (host in listOf(wiped().apply { addResult = false }, wiped().apply { addFailure = SecurityException() })) {
            assertEquals(FactoryBaseline.BUSY, FactoryBaseline.restore(host, payload()))
            assertNull(host.written)
            assertEquals(listOf("addAccount"), host.calls)
        }
    }

    @Test fun failedReceiptWriteIsBusyAndWritesNoIdentity() {
        val host = wiped().apply { enrollmentResult = false }
        assertEquals(FactoryBaseline.BUSY, FactoryBaseline.restore(host, payload()))
        assertNull(host.written)
    }

    @Test fun stateReadsCheckinAndDeviceAccount() {
        assertEquals("empty", FactoryBaseline.state(wiped()))
        assertEquals("provisioned", FactoryBaseline.state(FakeHost()))
        val ownerOnly = wiped().apply { accounts += account(OWNER) }
        assertEquals("empty", FactoryBaseline.state(ownerOnly))
    }

    @Test fun parseRefusesAnythingOutsideTheSchema() {
        val invalid = listOf<(JSONObject) -> Unit>(
            { it.put("extra", 1) },
            { it.put("schema", 2) },
            { it.remove("enrollment") },
            { it.getJSONObject("checkin").put("androidId", "0") },
            { it.getJSONObject("checkin").put("androidId", "-5") },
            { it.getJSONObject("checkin").put("androidId", "0123") },
            { it.getJSONObject("checkin").put("androidId", ANDROID_ID) },
            { it.getJSONObject("checkin").put("securityToken", "0") },
            { it.getJSONObject("checkin").put("lastCheckin", "soon") },
            { it.getJSONObject("checkin").put("lastCheckin", -5) },
            { it.getJSONObject("checkin").put("enabled", "yes") },
            { it.getJSONObject("checkin").put("extra", "x") },
            { it.getJSONObject("enrollment").put("status", "attempted") },
            { it.getJSONObject("enrollment").put("key", "a".repeat(64)) },
            { it.getJSONObject("deviceAccount").getJSONObject("userData").put("firstName", "Owner") },
            { it.getJSONObject("deviceAccount").getJSONObject("userData").remove("cyclon_device_account") },
            { it.getJSONObject("deviceAccount").getJSONObject("userData").put("cyclon_device_account", "0") },
            { it.getJSONObject("deviceAccount").put("masterToken", "") },
            { it.getJSONObject("deviceAccount").put("masterToken", "x".repeat(4097)) },
            { it.getJSONObject("deviceAccount").put("masterToken", "bad\ntoken") },
            { it.getJSONObject("deviceAccount").put("name", "n".repeat(201)) },
            { it.getJSONObject("deviceAccount").put("extra", "x") },
        )
        assertNotNull(FactoryBaseline.parse(payload()))
        for ((index, mutate) in invalid.withIndex()) {
            assertNull("case $index", FactoryBaseline.parse(payload(mutate)))
        }
        assertNull(FactoryBaseline.parse(byteArrayOf(0xC3.toByte(), 0x28)))
        assertNull(FactoryBaseline.parse(ByteArray(32_769) { ' '.code.toByte() }))
    }

    @Test fun holdNeedsPendingPropertyNoIdentityAndTheFirstTenMinutes() {
        assertTrue(FactoryBaseline.holds(true, 599_999) { 0 })
        assertFalse(FactoryBaseline.holds(true, 600_000) { 0 })
        assertFalse(FactoryBaseline.holds(false, 1_000) { 0 })
        assertFalse(FactoryBaseline.holds(true, 1_000) { 7 })
    }
}

/** The real provider, AccountManager, settings and receipts together. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class FactoryBaselineProviderTest {
    private val coreUid = 12345
    private var permitted = true
    private lateinit var context: Context
    private lateinit var provider: FactoryBaselineProvider
    private val previousExecutor = FactoryBaseline.executor

    @Before fun setup() {
        val app: Context = RuntimeEnvironment.getApplication()
        context = object : ContextWrapper(app) {
            override fun getPackageName() = "com.google.android.gms"
            override fun getApplicationContext(): Context = this
            override fun enforceCallingPermission(permission: String, message: String?) {
                assertEquals("ai.cyclon.microg.permission.ENROLLMENT_CHALLENGE", permission)
                if (!permitted) throw SecurityException(message)
            }
        }
        val settings = Robolectric.buildContentProvider(SettingsProvider::class.java)
            .create(ProviderInfo().apply { authority = "com.google.android.gms.microg.settings" }).get()
        ShadowContentResolver.registerProviderInternal("com.google.android.gms.microg.settings", settings)
        installCore(system = true)
        ShadowBinder.setCallingUid(coreUid)
        FactoryBaseline.executor = Executor { it.run() }
        provider = FactoryBaselineProvider().also {
            it.attachInfo(context, ProviderInfo().apply {
                authority = FactoryBaselineProvider.AUTHORITY
                exported = true
            })
        }
    }

    @After fun cleanup() {
        ShadowBinder.reset()
        FactoryBaseline.executor = previousExecutor
        ShadowSystemProperties.override("cyclon.factory_baseline.microg_pending", "")
    }

    private fun installCore(system: Boolean, sharedWith: String? = null) {
        shadowOf(context.packageManager).installPackage(PackageInfo().apply {
            packageName = "ai.cyclon.core"
            applicationInfo = ApplicationInfo().apply {
                packageName = "ai.cyclon.core"
                uid = coreUid
                flags = if (system) ApplicationInfo.FLAG_SYSTEM else 0
            }
        })
        if (sharedWith != null) shadowOf(context.packageManager).setPackagesForUid(coreUid, "ai.cyclon.core", sharedWith)
        else shadowOf(context.packageManager).setPackagesForUid(coreUid, "ai.cyclon.core")
    }

    /** A SettingsProvider whose commits to [failing] files report failure, as a full disk would. */
    private fun useSettingsThatFail(failing: MutableSet<String>, keepInMemory: Boolean) =
        useSettingsThatFail(keepInMemory) { it in failing }

    private fun useSettingsThatFail(
        keepInMemory: Boolean,
        onFailedCommit: () -> Unit = {},
        fails: (String) -> Boolean,
    ) {
        val backed = object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                FailingPreferences(super.getSharedPreferences(name, mode), keepInMemory, onFailedCommit) { fails(name) }
        }
        val settings = SettingsProvider().also {
            it.attachInfo(backed, ProviderInfo().apply { authority = "com.google.android.gms.microg.settings" })
        }
        ShadowContentResolver.registerProviderInternal("com.google.android.gms.microg.settings", settings)
    }

    private fun restoreExtras(bytes: ByteArray = payload(), reason: String = "just_reset") = Bundle().apply {
        putInt("schema", 1)
        putString("reason", reason)
        putByteArray("microg", bytes)
    }

    @Test fun onlyTheSystemCoreMayCall() {
        permitted = false
        assertThrows(SecurityException::class.java) { provider.call("status", null, null) }
        permitted = true

        ShadowBinder.setCallingUid(coreUid + 1)
        assertThrows(SecurityException::class.java) { provider.call("status", null, null) }
        ShadowBinder.setCallingUid(coreUid)

        installCore(system = false)
        assertThrows(SecurityException::class.java) { provider.call("restore", null, restoreExtras()) }
        installCore(system = true, sharedWith = "com.example.other")
        assertThrows(SecurityException::class.java) { provider.call("restore", null, restoreExtras()) }

        installCore(system = true)
        assertThrows(SecurityException::class.java) { provider.call("export", null, null) }
        assertThrows(SecurityException::class.java) { provider.call("status", "arg", null) }
    }

    @Test fun statusAnswersTheContractAndNoSecret() {
        val status = provider.call("status", null, null)
        assertEquals(1, status.getInt("restoreContract"))
        assertEquals("empty", status.getString("state"))
        assertEquals(setOf("restoreContract", "state"), status.keySet())
    }

    @Test fun restoreBuildsTheMarkedHiddenAccountAndIdentity() {
        val manager = AccountManager.get(context)
        manager.addAccountExplicitly(account(OWNER), OWNER_TOKEN, null)

        assertEquals("applied", provider.call("restore", null, restoreExtras()).getString("outcome"))

        val device = account(DEVICE)
        assertEquals(DEVICE_TOKEN, manager.getPassword(device))
        assertEquals("1", manager.getUserData(device, DeviceAccount.MARKER))
        assertEquals("1001", manager.getUserData(device, "GoogleUserId"))
        assertEquals("mail,android", manager.getUserData(device, "services"))
        assertNull(manager.getUserData(device, "firstName"))
        assertEquals(OWNER_TOKEN, manager.getPassword(account(OWNER)))
        assertTrue(EnrollmentSession(context, DEVICE, ANDROID_ID).accepted)
        val info = LastCheckinInfo.read(context)
        assertEquals(ANDROID_ID, info.androidId)
        assertEquals(SECURITY_TOKEN, info.securityToken)
        assertEquals(SettingsContract.CheckIn.INITIAL_DIGEST, info.digest)
        assertEquals("provisioned", provider.call("status", null, null).getString("state"))
        assertEquals("target_provisioned", provider.call("restore", null, restoreExtras()).getString("outcome"))
    }

    @Test fun aRestoredPhoneAnswersAndroidIdBeforeItsFirstCheckin() {
        val gservices = GServicesProvider().also {
            it.attachInfo(context, ProviderInfo().apply { authority = "com.google.android.gsf.gservices" })
        }
        ShadowContentResolver.registerProviderInternal("com.google.android.gsf.gservices", gservices)

        assertEquals("applied", provider.call("restore", null, restoreExtras()).getString("outcome"))

        // gservices.db stays empty until the check-in with the initial digest refills it; until then Play reads the
        // restored identity instead of device ID 1 (CYC-3890).
        ShadowBinder.setCallingUid(Process.myUid())
        assertEquals(ANDROID_ID.toString(), GServices.getString(context.contentResolver, "android_id", "1"))
        assertEquals(SettingsContract.CheckIn.INITIAL_DIGEST, LastCheckinInfo.read(context).digest)
    }

    @Test fun aFailedIdentityCommitIsBusyLeaksNothingAndARetryApplies() {
        for (keepInMemory in listOf(false, true)) {
            val failing = mutableSetOf("checkin")
            useSettingsThatFail(failing, keepInMemory)
            val failure = assertThrows(IllegalArgumentException::class.java) {
                LastCheckinInfo(NOW, ANDROID_ID, SECURITY_TOKEN, "1-synthetic", "v", "d").write(context)
            }
            assertFalse(failure.message!!.contains(SECURITY_TOKEN.toString()))
            assertFalse(failure.message!!.contains(ANDROID_ID.toString()))
            failing.clear()
            LastCheckinInfo.clear(context)
            AccountManager.get(context).getAccountsByType("com.google")
                .forEach { AccountManager.get(context).removeAccountExplicitly(it) }

            failing += "checkin"
            assertEquals("busy", provider.call("restore", null, restoreExtras()).getString("outcome"))
            assertEquals("partial", provider.call("status", null, null).getString("state"))
            failing.clear()
            assertEquals("applied", provider.call("restore", null, restoreExtras()).getString("outcome"))
            assertEquals("provisioned", provider.call("status", null, null).getString("state"))
            assertEquals(ANDROID_ID, LastCheckinInfo.read(context).androidId)
            assertNull(LastCheckinInfo.restoreMarker(context))
            LastCheckinInfo.clear(context)
            AccountManager.get(context).getAccountsByType("com.google")
                .forEach { AccountManager.get(context).removeAccountExplicitly(it) }
        }
    }

    @Test fun aFailedEnableCommitStaysPartialAndARetryFinishes() {
        val defaults = "${context.packageName}_preferences"
        val failing = mutableSetOf(defaults)
        useSettingsThatFail(failing, keepInMemory = true)

        assertEquals("busy", provider.call("restore", null, restoreExtras()).getString("outcome"))
        assertEquals(ANDROID_ID, LastCheckinInfo.read(context).androidId)
        assertNotNull(LastCheckinInfo.restoreMarker(context))
        assertEquals("partial", provider.call("status", null, null).getString("state"))

        failing.clear()
        assertEquals("applied", provider.call("restore", null, restoreExtras()).getString("outcome"))
        assertNull(LastCheckinInfo.restoreMarker(context))
        assertEquals("provisioned", provider.call("status", null, null).getString("state"))
        assertTrue(org.microg.gms.checkin.CheckinPreferences.isEnabled(context))
        assertTrue(org.microg.gms.gcm.GcmPrefs.get(context).isEnabled)
    }

    @Test fun aCheckinFileThatKeepsFailingNeverReadsAsSaved() {
        val failing = mutableSetOf("checkin")
        useSettingsThatFail(failing, keepInMemory = true)

        repeat(2) {
            assertEquals("busy", provider.call("restore", null, restoreExtras()).getString("outcome"))
            assertEquals("partial", provider.call("status", null, null).getString("state"))
            assertEquals(0L, LastCheckinInfo.read(context).androidId)
            assertEquals(0L, LastCheckinInfo.read(context).securityToken)
            assertNull(LastCheckinInfo.restoreMarker(context))
        }

        failing.clear()
        assertEquals("applied", provider.call("restore", null, restoreExtras()).getString("outcome"))
        assertEquals("provisioned", provider.call("status", null, null).getString("state"))
        assertEquals(ANDROID_ID, LastCheckinInfo.read(context).androidId)
    }

    @Test fun aMarkerClearThatKeepsFailingStaysPartialUntilItIsSaved() {
        var commits = 0
        var clearFails = true
        // The identity commit is the first to this file; everything after it fails while clearFails holds.
        useSettingsThatFail(keepInMemory = true) { name -> name == "checkin" && clearFails && ++commits > 1 }

        repeat(2) {
            assertEquals("busy", provider.call("restore", null, restoreExtras()).getString("outcome"))
            assertEquals("partial", provider.call("status", null, null).getString("state"))
            assertNotNull(LastCheckinInfo.restoreMarker(context))
            assertEquals(ANDROID_ID, LastCheckinInfo.read(context).androidId)
        }

        clearFails = false
        assertEquals("applied", provider.call("restore", null, restoreExtras()).getString("outcome"))
        assertNull(LastCheckinInfo.restoreMarker(context))
        assertEquals("provisioned", provider.call("status", null, null).getString("state"))
    }

    @Test fun anUnsavedCheckinResponseIsNotTheStoredIdentity() {
        val failing = mutableSetOf("checkin")
        useSettingsThatFail(failing, keepInMemory = true)
        val unsaved = LastCheckinInfo(NOW, 555L, 666L, "1-unsaved", "v", "d")

        assertThrows(java.io.IOException::class.java) { FactoryBaseline.storeCheckinResponse(context, 0L, unsaved) }

        val visible = LastCheckinInfo.read(context)
        assertEquals(0L, visible.androidId)
        assertEquals(0L, visible.securityToken)
        assertEquals(0L, visible.lastCheckin)
        assertEquals(SettingsContract.CheckIn.INITIAL_DIGEST, visible.digest)
        assertEquals("empty", provider.call("status", null, null).getString("state"))

        failing.clear()
        assertEquals("applied", provider.call("restore", null, restoreExtras()).getString("outcome"))
        assertEquals(ANDROID_ID, LastCheckinInfo.read(context).androidId)
        assertEquals("provisioned", provider.call("status", null, null).getString("state"))
    }

    @Test fun anUnsavedResponseKeepsThePreviousIdentityVisible() {
        LastCheckinInfo(NOW - 1, ANDROID_ID, SECURITY_TOKEN, "1-saved", "v", "d").write(context)
        val failing = mutableSetOf("checkin")
        // A new provider over the same file: its first read loads what was saved above.
        useSettingsThatFail(failing, keepInMemory = true)
        val unsaved = LastCheckinInfo(NOW, ANDROID_ID, 666L, "1-unsaved", "v2", "d2")

        assertThrows(java.io.IOException::class.java) {
            FactoryBaseline.storeCheckinResponse(context, ANDROID_ID, unsaved)
        }

        val visible = LastCheckinInfo.read(context)
        assertEquals(SECURITY_TOKEN, visible.securityToken)
        assertEquals("1-saved", visible.digest)
        assertEquals(NOW - 1, visible.lastCheckin)
        assertEquals("v", visible.versionInfo)
    }

    @Test fun aReaderNeverSeesACommitThatThenFails() {
        val inCommit = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val first = AtomicBoolean(true)
        useSettingsThatFail(keepInMemory = true, onFailedCommit = {
            if (first.compareAndSet(true, false)) {
                inCommit.countDown()
                finish.await()
            }
        }) { it == "checkin" }
        val writer = Thread {
            runCatching { LastCheckinInfo(NOW, ANDROID_ID, SECURITY_TOKEN, "1-unsaved", "v", "d").write(context) }
        }.apply { start() }
        inCommit.await()

        val read = FutureTask { LastCheckinInfo.read(context).androidId }
        val reader = Thread(read).apply { start() }
        // Without the provider's lock the read returns the unsaved identity here and the thread ends.
        while (reader.state != Thread.State.BLOCKED && reader.state != Thread.State.TERMINATED) Thread.onSpinWait()
        finish.countDown()

        assertEquals(0L, read.get())
        reader.join()
        writer.join()
    }

    /** The real SharedPreferencesImpl, whose failed commit stays in memory: no fake can drift from it here. */
    @Test fun aRealFailedCommitLeavesTheSavedIdentityVisible() {
        assumeFalse("root ignores directory permissions", System.getProperty("user.name") == "root")
        LastCheckinInfo(NOW - 1, ANDROID_ID, SECURITY_TOKEN, "1-saved", "v", "d").write(context)
        val directory = File(context.dataDir, "shared_prefs")
        assertTrue(directory.setWritable(false))
        try {
            assertThrows(IllegalArgumentException::class.java) {
                LastCheckinInfo(NOW, 555L, 666L, "1-unsaved", "v2", "d2").write(context)
            }
            val visible = LastCheckinInfo.read(context)
            assertEquals(ANDROID_ID, visible.androidId)
            assertEquals(SECURITY_TOKEN, visible.securityToken)
            assertEquals("1-saved", visible.digest)
        } finally {
            directory.setWritable(true)
        }
        LastCheckinInfo(NOW, ANDROID_ID, SECURITY_TOKEN, "1-next", "v", "d").write(context)
        assertEquals("1-next", LastCheckinInfo.read(context).digest)
    }

    /**
     * The enable flags share a file with `apply()` writers, so a failed enable is not rolled back: the marker stays and the
     * retry commits the same value. The real SharedPreferencesImpl must still write that unchanged value to the disk.
     */
    @Test fun aRetriedEnableReachesTheDiskAfterAFailedCommit() {
        assumeFalse("root ignores directory permissions", System.getProperty("user.name") == "root")
        LastCheckinInfo(NOW, ANDROID_ID, SECURITY_TOKEN, "1-saved", "v", "d").write(context)
        val directory = File(context.dataDir, "shared_prefs")
        // The provider built in setup runs on the test application's context, so its defaults carry that package name.
        val defaults = File(directory, "${RuntimeEnvironment.getApplication().packageName}_preferences.xml")
        assertTrue(directory.setWritable(false))
        try {
            assertThrows(IllegalArgumentException::class.java) { org.microg.gms.gcm.GcmPrefs.enableDurably(context) }
            assertThrows(IllegalArgumentException::class.java) {
                org.microg.gms.checkin.CheckinPreferences.enableDurably(context)
            }
        } finally {
            directory.setWritable(true)
        }
        assertFalse(defaults.exists() && defaults.readText().contains(SettingsContract.Gcm.ENABLE_GCM))

        org.microg.gms.gcm.GcmPrefs.enableDurably(context)
        org.microg.gms.checkin.CheckinPreferences.enableDurably(context)

        val saved = defaults.readText()
        assertTrue(saved.contains("name=\"${SettingsContract.Gcm.ENABLE_GCM}\" value=\"true\""))
        assertTrue(saved.contains("name=\"${SettingsContract.CheckIn.ENABLED}\" value=\"true\""))
    }

    @Test fun restoreAnswersBusyAtOnceWhileAnotherThreadHoldsTheLock() {
        val taken = CountDownLatch(1)
        val done = CountDownLatch(1)
        val holder = Thread {
            val held = CheckinLock.acquire(FactoryBaseline.lockFile(context))
            taken.countDown()
            done.await()
            held.release()
        }.apply { start() }
        taken.await()
        assertEquals("busy", provider.call("restore", null, restoreExtras()).getString("outcome"))
        assertEquals(0L, LastCheckinInfo.read(context).androidId)
        done.countDown()
        holder.join()
        assertEquals("applied", provider.call("restore", null, restoreExtras()).getString("outcome"))
    }

    @Test fun restoreAnswersBusyWhileAnotherProcessHoldsTheLock() {
        val child = LockChild.hold(FactoryBaseline.lockFile(context))
        try {
            assertEquals("busy", provider.call("restore", null, restoreExtras()).getString("outcome"))
            assertEquals(0L, LastCheckinInfo.read(context).androidId)
        } finally {
            child.finish()
        }
        assertEquals("applied", provider.call("restore", null, restoreExtras()).getString("outcome"))
    }

    @Test fun aStaleEmptyIdentityResponseCannotReplaceTheRestoredOne() {
        assertEquals("applied", provider.call("restore", null, restoreExtras()).getString("outcome"))
        val stale = LastCheckinInfo(NOW, 555L, 666L, "1-stale", "v", "d")
        assertFalse(FactoryBaseline.storeCheckinResponse(context, 0L, stale))
        assertEquals(ANDROID_ID, LastCheckinInfo.read(context).androidId)
        assertEquals(SECURITY_TOKEN, LastCheckinInfo.read(context).securityToken)
        assertTrue(EnrollmentSession(context, DEVICE, ANDROID_ID).accepted)
    }

    @Test fun aResponseWaitingForTheLockSeesTheIdentityTheHolderSaved() {
        val held = CheckinLock.acquire(FactoryBaseline.lockFile(context))
        val stale = LastCheckinInfo(NOW, 555L, 666L, "1-stale", "v", "d")
        val store = FutureTask { FactoryBaseline.storeCheckinResponse(context, 0L, stale) }
        val thread = Thread(store).apply { start() }
        while (!CheckinLock.hasWaiters) Thread.onSpinWait()

        LastCheckinInfo(NOW, ANDROID_ID, SECURITY_TOKEN, "1-synthetic", "v", "d").write(context)
        held.release()

        assertFalse(store.get())
        thread.join()
        assertEquals(ANDROID_ID, LastCheckinInfo.read(context).androidId)
    }

    @Test fun aResponseForTheStoredIdentityIsSaved() {
        LastCheckinInfo(NOW - 1, ANDROID_ID, SECURITY_TOKEN, "1-old", "v", "d").write(context)
        val fresh = LastCheckinInfo(NOW, ANDROID_ID, SECURITY_TOKEN, "1-new", "v", "d")
        assertTrue(FactoryBaseline.storeCheckinResponse(context, ANDROID_ID, fresh))
        assertEquals("1-new", LastCheckinInfo.read(context).digest)
    }

    @Test fun aFailedResponseWriteIsAnIOExceptionWithoutValues() {
        useSettingsThatFail(mutableSetOf("checkin"), keepInMemory = true)
        val info = LastCheckinInfo(NOW, ANDROID_ID, SECURITY_TOKEN, "1-synthetic", "v", "d")
        val failure = assertThrows(java.io.IOException::class.java) {
            FactoryBaseline.storeCheckinResponse(context, 0L, info)
        }
        assertFalse(failure.message!!.contains(SECURITY_TOKEN.toString()))
        assertFalse(failure.message!!.contains(ANDROID_ID.toString()))
    }

    @Test fun malformedRestoreIsInvalidAndChangesNothing() {
        val wrongSchema = restoreExtras().apply { putInt("schema", 2) }
        val wrongReason = restoreExtras(reason = "because")
        val badPayload = restoreExtras("{}".toByteArray())
        for (extras in listOf(wrongSchema, wrongReason, badPayload, Bundle())) {
            assertEquals("invalid_baseline", provider.call("restore", null, extras).getString("outcome"))
        }
        assertEquals(0L, LastCheckinInfo.read(context).androidId)
        assertTrue(AccountManager.get(context).getAccountsByType("com.google").isEmpty())
    }

    @Test fun acceptSealsToThePinnedCoreAndRestoredReceiptDoesNot() {
        val received = installSealingCore(context, coreUid)
        assertEquals(CorePin.OK, AndroidFactoryBaselineHost(context).corePin())

        AccountManager.get(context).addAccountExplicitly(
            account(DEVICE), DEVICE_TOKEN, Bundle().apply { putString(DeviceAccount.MARKER, "1") })
        LastCheckinInfo(NOW, ANDROID_ID, SECURITY_TOKEN, "1-synthetic", "v", "d").write(context)

        EnrollmentSession.restoreAccepted(context, EnrollmentSession.keyFor(DEVICE, ANDROID_ID))
        assertTrue(received.isEmpty())

        assertTrue(EnrollmentSession(context, DEVICE, ANDROID_ID).accept())
        assertEquals(1, received.size)
        assertEquals(DEVICE, JSONObject(String(received.single())).getJSONObject("deviceAccount").getString("name"))
    }

    @Test fun aCheckinOnlyRestoreEndsTheHoldAndAnswersTheIdBeforeItsFirstCheckin() {
        val gservices = GServicesProvider().also {
            it.attachInfo(context, ProviderInfo().apply { authority = "com.google.android.gsf.gservices" })
        }
        ShadowContentResolver.registerProviderInternal("com.google.android.gsf.gservices", gservices)
        val manager = AccountManager.get(context)
        manager.addAccountExplicitly(account(OWNER), OWNER_TOKEN, null)
        ShadowSystemProperties.override("cyclon.factory_baseline.microg_pending", "1")
        assertTrue(FactoryBaseline.holdsCheckin(context))

        val held = LockChild.hold(FactoryBaseline.lockFile(context))
        try {
            assertEquals("busy", provider.call("restore", null, restoreExtras(checkinOnly())).getString("outcome"))
        } finally {
            held.finish()
        }
        assertTrue(FactoryBaseline.holdsCheckin(context))
        assertEquals("applied", provider.call("restore", null, restoreExtras(checkinOnly())).getString("outcome"))

        assertFalse(FactoryBaseline.holdsCheckin(context))
        assertEquals("provisioned", provider.call("status", null, null).getString("state"))
        assertNull(LastCheckinInfo.restoreMarker(context))
        assertEquals(listOf(account(OWNER)), manager.getAccountsByType("com.google").toList())
        assertTrue(org.microg.gms.checkin.CheckinPreferences.isEnabled(context))
        assertTrue(org.microg.gms.gcm.GcmPrefs.get(context).isEnabled)
        // CYC-3890: a full GServices sync is asked for, and Play reads the restored ID until it is there.
        assertEquals(SettingsContract.CheckIn.INITIAL_DIGEST, LastCheckinInfo.read(context).digest)
        ShadowBinder.setCallingUid(Process.myUid())
        assertEquals(ANDROID_ID.toString(), GServices.getString(context.contentResolver, "android_id", "1"))

        val stale = LastCheckinInfo(NOW, 555L, 666L, "1-stale", "v", "d")
        assertFalse(FactoryBaseline.storeCheckinResponse(context, 0L, stale))
        assertEquals(ANDROID_ID, LastCheckinInfo.read(context).androidId)
    }

    @Test fun holdReadsThePropertyAndTheStoredIdentity() {
        assertFalse(FactoryBaseline.holdsCheckin(context))
        ShadowSystemProperties.override("cyclon.factory_baseline.microg_pending", "1")
        assertTrue(FactoryBaseline.holdsCheckin(context))
        LastCheckinInfo(NOW, ANDROID_ID, SECURITY_TOKEN, "1-synthetic", "v", "d").write(context)
        assertFalse(FactoryBaseline.holdsCheckin(context))
    }
}

/** Fails a commit the way a full disk does; [keepInMemory] is SharedPreferencesImpl's real behaviour on that failure. */
private class FailingPreferences(
    private val real: SharedPreferences,
    private val keepInMemory: Boolean,
    private val onFailedCommit: () -> Unit = {},
    private val fails: () -> Boolean,
) : SharedPreferences by real {
    override fun edit(): SharedPreferences.Editor = FailingEditor(real.edit())

    private inner class FailingEditor(private val editor: SharedPreferences.Editor) : SharedPreferences.Editor by editor {
        override fun putBoolean(key: String?, value: Boolean) = apply { editor.putBoolean(key, value) }
        override fun commit(): Boolean {
            if (!fails()) return editor.commit()
            if (keepInMemory) editor.commit()
            onFailedCommit()
            return false
        }
    }
}
