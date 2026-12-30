/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.checkin

import android.accounts.Account
import android.accounts.AccountManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import okio.ByteString.Companion.encodeUtf8
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.cyclon.DeviceAccount
import org.microg.gms.cyclon.FactoryBaseline
import org.microg.gms.cyclon.installSealingCore
import org.microg.gms.settings.SettingsProvider
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.Executor

private const val SETTINGS = "com.google.android.gms.microg.settings"
private const val STORED_ID = 1234567890123456789L
private const val STORED_TOKEN = -987654321012345678L // gitleaks:allow synthetic test value
private const val NEW_ID = 555L
private const val NEW_TOKEN = 666777888L // gitleaks:allow synthetic test value

/** A check-in response reaches the settings and GServices only when it is for the identity still stored (CYC-2935). */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class CheckinResponseStoreTest {
    private class GServicesProvider : ContentProvider() {
        val updates = mutableListOf<String>()
        var fails = false
        override fun onCreate() = true
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int {
            if (fails) throw IllegalStateException("disk full")
            updates += values!!.getAsString("name")
            return 1
        }
        override fun query(u: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    }

    private lateinit var context: Context
    private val gservices = GServicesProvider()
    private val previousExecutor = FactoryBaseline.executor

    @Before fun setup() {
        val app: Context = RuntimeEnvironment.getApplication()
        context = object : ContextWrapper(app) {
            override fun getPackageName() = "com.google.android.gms"
            override fun getApplicationContext(): Context = this
        }
        val settings = Robolectric.buildContentProvider(SettingsProvider::class.java)
            .create(ProviderInfo().apply { authority = SETTINGS }).get()
        ShadowContentResolver.registerProviderInternal(SETTINGS, settings)
        gservices.attachInfo(context, ProviderInfo().apply { authority = "com.google.android.gsf.gservices" })
        ShadowContentResolver.registerProviderInternal("com.google.android.gsf.gservices", gservices)
    }

    @After fun cleanup() {
        FactoryBaseline.executor = previousExecutor
    }

    private fun response() = CheckinResponse.Builder()
        .androidId(NEW_ID)
        .securityToken(NEW_TOKEN)
        .digest("1-new")
        .timeMs(1_800_000_000_000L)
        .versionInfo("version")
        .deviceDataVersionInfo("device-version")
        .setting(listOf(CheckinResponse.GservicesSetting.Builder()
            .name("key".encodeUtf8()).value_("value".encodeUtf8()).build()))
        .build()

    @Test fun aResponseForTheStoredIdentityIsSavedAndApplied() {
        val info = CheckinManager.handleResponse(context, response(), 0L)
        assertNotNull(info)
        assertEquals(NEW_ID, LastCheckinInfo.read(context).androidId)
        // android_id comes last and marks this identity's settings as saved (CYC-3890).
        assertEquals(listOf("key", "android_id"), gservices.updates)
    }

    /** CYC-6132: without this a phone set up by invite has nothing sealed until its next boot. */
    @Test fun theFirstCheckinSealsAPhoneWithoutTheDeviceAccount() {
        FactoryBaseline.executor = Executor { it.run() }
        val sealed = installSealingCore(context, 12345)
        fun checkin() = CheckinManager.handleResponse(context, response(), LastCheckinInfo.read(context), "")

        assertNotNull(checkin())
        assertTrue(String(sealed.single()).startsWith("""{"schema":2,"checkin":{"androidId":"$NEW_ID""""))
        assertNotNull(checkin())
        assertEquals("the same ID is not sealed at every check-in", 1, sealed.size)
    }

    /** The ID is saved before the settings that came with it: a full disk there must not leave it out of the baseline. */
    @Test fun anIdWhoseSettingsCouldNotBeSavedIsSealedAllTheSame() {
        FactoryBaseline.executor = Executor { it.run() }
        val sealed = installSealingCore(context, 12345)
        gservices.fails = true
        assertThrows(IOException::class.java) {
            CheckinManager.handleResponse(context, response(), LastCheckinInfo.read(context), "")
        }
        assertEquals(NEW_ID, LastCheckinInfo.read(context).androidId)
        assertTrue(String(sealed.single()).startsWith("""{"schema":2,"checkin":{"androidId":"$NEW_ID""""))
    }

    @Test fun aSealWaitsForTheOneOfAnotherProcess() {
        FactoryBaseline.executor = Executor { it.run() }
        val sealed = installSealingCore(context, 12345)
        fun checkin() = CheckinManager.handleResponse(context, response(), LastCheckinInfo.read(context), "")
        // Within one process Java refuses the second lock instead of waiting, so the seal is left to the next check-in.
        RandomAccessFile(FactoryBaseline.sealLockFile(context), "rw").use { file ->
            file.channel.lock().use { assertNotNull(checkin()) }
        }
        assertTrue(sealed.isEmpty())
        assertNotNull(checkin())
        assertEquals(1, sealed.size)
    }

    @Test fun aSealThatCoreDidNotTakeIsOfferedAtTheNextCheckin() {
        FactoryBaseline.executor = Executor { it.run() }
        var reply = "error"
        val sealed = installSealingCore(context, 12345) { reply }
        fun checkin() = CheckinManager.handleResponse(context, response(), LastCheckinInfo.read(context), "")

        assertNotNull(checkin())
        reply = "ok"
        assertNotNull(checkin())
        assertEquals(2, sealed.size)
        assertNotNull(checkin())
        assertEquals(2, sealed.size)
    }

    @Test fun aCheckinDoesNotSealAPhoneWithTheDeviceAccount() {
        FactoryBaseline.executor = Executor { it.run() }
        val sealed = installSealingCore(context, 12345)
        AccountManager.get(context).addAccountExplicitly(Account("cyclondevice@gmail.com", "com.google"), "synthetic",
            Bundle().apply { putString(DeviceAccount.MARKER, "1") })
        assertNotNull(CheckinManager.handleResponse(context, response(), LastCheckinInfo.read(context), ""))
        assertTrue(sealed.isEmpty())
    }

    @Test fun aStaleResponseIsDroppedWithItsSettings() {
        LastCheckinInfo(1L, STORED_ID, STORED_TOKEN, "1-restored", "v", "d").write(context)
        assertNull(CheckinManager.handleResponse(context, response(), 0L))
        val stored = LastCheckinInfo.read(context)
        assertEquals(STORED_ID, stored.androidId)
        assertEquals(STORED_TOKEN, stored.securityToken)
        assertEquals("1-restored", stored.digest)
        assertTrue(gservices.updates.isEmpty())
    }

    @Test fun anUnsavedResponseIsAFailedCheckinAndAppliesNoSettings() {
        val failing = object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                val real = super.getSharedPreferences(name, mode)
                if (name != "checkin") return real
                return object : SharedPreferences by real {
                    // As SharedPreferencesImpl does: the failed commit is already in memory.
                    override fun edit(): SharedPreferences.Editor {
                        val editor = real.edit()
                        return object : SharedPreferences.Editor by editor {
                            override fun commit(): Boolean {
                                editor.commit()
                                return false
                            }
                        }
                    }
                }
            }
        }
        val settings = SettingsProvider().also { it.attachInfo(failing, ProviderInfo().apply { authority = SETTINGS }) }
        ShadowContentResolver.registerProviderInternal(SETTINGS, settings)

        val failure = assertThrows(IOException::class.java) { CheckinManager.handleResponse(context, response(), 0L) }
        assertFalse(failure.message!!.contains(NEW_TOKEN.toString()))
        assertFalse(failure.message!!.contains(NEW_ID.toString()))
        assertTrue(gservices.updates.isEmpty())
        assertEquals(0L, LastCheckinInfo.read(context).androidId)
        assertEquals(0L, LastCheckinInfo.read(context).securityToken)
    }
}
