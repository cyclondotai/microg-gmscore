/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.passwords

import android.accounts.Account
import android.accounts.AccountManager
import android.database.sqlite.SQLiteException
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import com.google.android.gms.common.Feature
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.internal.safeparcel.SafeParcelWriter
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.auth.folsom.ui.GenericActivity
import org.microg.gms.auth.login.LoginActivity
import org.microg.gms.common.negotiatedFeatures
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder
import org.robolectric.shadows.ShadowLog
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Chrome's first-party password store (service 303) answers with GMS 26.45.31's codes and wire format. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class ChromePasswordServiceTest {
    private class FakeVault(
        private var on: Boolean = true,
        private val onList: (Boolean) -> List<PasswordView> = { emptyList() },
        private val onUpsert: (ByteArray) -> Unit = {},
        private val onDelete: (ByteArray) -> Unit = {},
        private val onSetCustomKey: (ByteArray, ByteArray) -> Unit = { _, _ -> },
        private val onGetPreference: (String) -> String? = { null },
        private val onSetPreference: (String) -> Unit = {},
        private val onRefresh: () -> Unit = {},
        private val cached: Map<String, String> = emptyMap(),
    ) : PasswordVault {
        override val enabled: Boolean get() = on
        var receivedEnc: ByteArray? = null
        var receivedMac: ByteArray? = null
        var enabledBy = 0
        var refreshes = 0
        var preferenceRefreshes = 0
        val upserts = ArrayList<ByteArray>()
        val deletes = ArrayList<ByteArray>()
        val preferences = LinkedHashMap<String, String>()
        override fun setEnabled(value: Boolean) { if (value) enabledBy++; on = value }
        override fun refresh(): SyncReceipt { refreshes++; onRefresh(); return SyncReceipt(0, 0, 0, 0) }
        override fun refreshPreferences(): SyncReceipt { preferenceRefreshes++; return SyncReceipt(0, 0, 0, 0) }
        override fun initializeEmptyVault() = Unit
        override fun list(ensureInitialSync: Boolean): List<PasswordView> = onList(ensureInitialSync)
        override fun upsert(chromePassword: ByteArray) { onUpsert(chromePassword); upserts.add(chromePassword.copyOf()) }
        override fun upsertAutomatic(chromePassword: ByteArray) = onUpsert(chromePassword)
        override fun delete(chromePassword: ByteArray) { onDelete(chromePassword); deletes.add(chromePassword.copyOf()) }
        override fun setCustomKey(encryption: ByteArray, mac: ByteArray) {
            receivedEnc = encryption.copyOf()
            receivedMac = mac.copyOf()
            onSetCustomKey(encryption, mac)
        }
        override fun unlockPassphrase(password: ByteArray) = Unit
        override fun getPreference(name: String): String? = onGetPreference(name)
        override fun cachedPreference(name: String): String? = cached[name]
        override fun setPreference(name: String, value: String) { onSetPreference(name); preferences[name] = value }
    }

    private class TestChromePasswordService : ChromePasswordService() {
        lateinit var vault: PasswordVault
        override fun openVault(account: Account?): PasswordVault = vault
    }

    private val owner = Account("owner@example.com", "com.google")
    private val password = PasswordData.create("https://example.com/", "https://example.com/", "user", "secret", 0).encode()

    private fun startService(vault: PasswordVault, account: Account? = owner): Binder {
        val controller = Robolectric.buildService(TestChromePasswordService::class.java).create()
        val service = controller.get().apply { this.vault = vault }
        val uid = 10234
        ShadowBinder.setCallingUid(uid)
        return service.createBinder(uid, account)
    }

    private fun capture(descriptor: String, read: Parcel.() -> Unit = {}): Pair<Binder, () -> Status> {
        val latch = CountDownLatch(1)
        val ref = AtomicReference<Status>()
        val cb = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                assertEquals(1, code)
                assertEquals("callbacks are one-way", IBinder.FLAG_ONEWAY, flags and IBinder.FLAG_ONEWAY)
                data.enforceInterface(descriptor)
                if (data.readInt() != 0) ref.set(Status.CREATOR.createFromParcel(data))
                data.read()
                latch.countDown()
                return true
            }
        }
        return cb to {
            assertTrue("timed out waiting for callback", latch.await(5, TimeUnit.SECONDS))
            ref.get()!!
        }
    }

    private fun transact(binder: Binder, code: Int, descriptor: String, read: Parcel.() -> Unit = {}, write: Parcel.() -> Unit): Status {
        val (cb, await) = capture(descriptor, read)
        val data = Parcel.obtain(); val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(ChromePasswordService.DESCRIPTOR)
            data.writeStrongBinder(cb)
            data.write()
            data.writeInt(0) // nullable ApiMetadata
            data.setDataPosition(0)
            assertTrue(binder.transact(code, data, reply, 0))
            reply.readException()
        } finally { data.recycle(); reply.recycle() }
        return await()
    }

    private val list = "com.google.android.gms.chromesync.firstparty.internal.IListPasswordsResultCallback"
    private val dataHolder = "com.google.android.gms.chromesync.common.internal.IDataHolderResultCallback"
    private val statusCallback = "com.google.android.gms.common.api.internal.IStatusCallback"
    private val settings = "com.google.android.gms.chromesync.firstparty.internal.ISettingsCallback"

    private fun Parcel.emptyObject() { writeInt(1); SafeParcelWriter.finishObjectHeader(this, SafeParcelWriter.writeObjectHeader(this)) }
    private fun Parcel.entity(bytes: ByteArray) { writeInt(1); Bundle().apply { putByteArray("entity", bytes) }.writeToParcel(this, 0) }

    private fun transactList(binder: Binder, read: Parcel.() -> Unit = {}) = transact(binder, 2, list, read) { emptyObject() }
    private fun transactUpsert(binder: Binder, entity: ByteArray) = transact(binder, 3, statusCallback) { entity(entity) }
    private fun transactDelete(binder: Binder, entity: ByteArray) = transact(binder, 4, statusCallback) { entity(entity) }
    private fun transactDeleteWithOrigin(binder: Binder, entity: ByteArray) = transact(binder, 10, statusCallback) {
        entity(entity)
        writeInt(1)
        val header = SafeParcelWriter.writeObjectHeader(this)
        SafeParcelWriter.write(this, 1, byteArrayOf(8, 1), false)
        SafeParcelWriter.finishObjectHeader(this, header)
    }
    private fun transactGetSetting(binder: Binder, name: String, read: Parcel.() -> Unit = {}) =
        transact(binder, 5, settings, read) { writeString(name) }
    private fun transactSetSetting(binder: Binder, name: String, value: String) =
        transact(binder, 6, statusCallback) { writeString(name); writeString(value) }
    private fun transactAffiliated(binder: Binder, facet: String) = transact(binder, 7, dataHolder) {
        writeInt(1)
        val header = SafeParcelWriter.writeObjectHeader(this)
        SafeParcelWriter.write(this, 1, facet, false)
        SafeParcelWriter.finishObjectHeader(this, header)
    }
    private fun transactListUiInfo(binder: Binder) = transact(binder, 8, dataHolder) { }
    private fun transactSetCustomKey(binder: Binder, enc: ByteArray, mac: ByteArray) =
        transact(binder, 9, statusCallback) { writeByteArray(enc); writeByteArray(mac) }

    @Test fun passphraseRequiredIs11000WithAResolution() {
        ShadowLog.clear()
        val binder = startService(FakeVault(onList = { throw PassphraseRequiredException() }, onUpsert = { throw PassphraseRequiredException() }))
        for (status in listOf(transactList(binder), transactUpsert(binder, Proto.field(1, password)),
                transactAffiliated(binder, "https://example.com"), transactListUiInfo(binder))) {
            assertEquals(ChromePasswordService.STATUS_PASSPHRASE_REQUIRED, status.statusCode)
            assertNotNull("GMS attaches the passphrase dialog", status.resolution)
        }
        val logs = ShadowLog.getLogsForTag("ChromePasswordService").map { it.msg }
        for (code in listOf(2, 3, 7, 8)) assertTrue(logs.any { it.contains("code=$code ") && it.contains("status=11000") })
    }

    @Test fun neverSignInRequired() {
        val binder = startService(FakeVault(onList = { throw VaultLockedException() }))
        val status = transactList(binder).statusCode
        assertNotEquals(4, status)
        assertEquals(ChromePasswordService.STATUS_INVALID_LOCAL_KEYS, status)
        for (failure in listOf(VaultLockedException(), PassphraseRequiredException(), KeyRetrievalRequiredException(),
                PasswordSyncDisabledException(), AccountAccessDeniedException(), AccountUnavailableException(), AuthTokenUnavailableException(),
                ConflictException(), PendingMutationException(), RuntimeException())) {
            for (code in 2..10) {
                val mapped = ChromePasswordService.statusCodeFor(code, failure)
                assertNotEquals("$failure code $code", 4, mapped)
                assertNotEquals("$failure code $code", 13, mapped)
            }
        }
    }

    @Test fun statusCodesFollowGms() {
        fun code(failure: Throwable, transaction: Int = 2) = ChromePasswordService.statusCodeFor(transaction, failure)
        assertEquals(11000, code(PassphraseRequiredException()))
        assertEquals(11001, code(PassphraseRequiredException(), 9))
        assertEquals(11001, code(WrongPassphraseException(), 9))
        assertEquals(11011, code(NotCustomPassphraseException(), 9))
        assertEquals(8, code(VaultNotSyncedException(), 9))
        assertEquals(11014, code(KeyRetrievalRequiredException()))
        assertEquals(11002, code(PasswordSyncDisabledException()))
        assertEquals("Cyclon's device account", 11004, code(AccountAccessDeniedException()))
        assertEquals(11005, code(AuthTokenUnavailableException()))
        assertEquals(11006, code(AccountUnavailableException()))
        assertEquals(11006, code(PasswordRpcException(16, false)))
        assertEquals(7, code(PasswordRpcException(14, false)))
        assertEquals(7, code(IOException()))
        assertEquals(11010, code(PasswordRpcException(8, false)))
        assertEquals(11009, code(PasswordRpcException(13, false)))
        assertEquals(11008, code(ProtocolException()))
        assertEquals(11018, code(SQLiteException()))
        assertEquals(11024, code(VaultResetException()))
        assertEquals(11013, code(IllegalStateException()))
        assertEquals(11013, code(PendingMutationException()))
        assertEquals(11017, code(VaultLockedException()))
    }

    @Test fun everyAccountCallButCustomPassphraseTurnsSyncOn() {
        for (code in listOf(2, 3, 4, 5, 6, 7, 8, 10)) {
            val vault = FakeVault(on = false)
            val binder = startService(vault)
            when (code) {
                2 -> transactList(binder)
                3 -> transactUpsert(binder, Proto.field(1, password))
                4 -> transactDelete(binder, password)
                5 -> transactGetSetting(binder, "name")
                6 -> transactSetSetting(binder, "name", "value")
                7 -> transactAffiliated(binder, "https://example.com")
                8 -> transactListUiInfo(binder)
                10 -> transactDeleteWithOrigin(binder, password)
            }
            assertEquals("code $code", 1, vault.enabledBy)
        }
        val vault = FakeVault(on = false)
        transactSetCustomKey(startService(vault), ByteArray(16), ByteArray(16))
        assertEquals("code 9 does not subscribe", 0, vault.enabledBy)
        val local = FakeVault(on = false)
        transactList(startService(local, account = null))
        assertEquals("no account, nothing to turn on", 0, local.enabledBy)
    }

    @Test fun customPassphraseKeyStatuses() {
        ShadowLog.clear()
        val enc = ByteArray(16) { (0x41 + it).toByte() }
        val mac = ByteArray(16) { (0x61 + it).toByte() }
        val vault = FakeVault()
        assertEquals(Status.SUCCESS.statusCode, transactSetCustomKey(startService(vault), enc, mac).statusCode)
        assertArrayEquals(enc, vault.receivedEnc)
        assertArrayEquals(mac, vault.receivedMac)
        assertEquals(11001, transactSetCustomKey(startService(FakeVault(onSetCustomKey = { _, _ -> throw WrongPassphraseException() })), enc, mac).statusCode)
        assertEquals(11001, transactSetCustomKey(startService(FakeVault(onSetCustomKey = { _, _ -> throw PassphraseRequiredException() })), enc, mac).statusCode)
        assertEquals(11011, transactSetCustomKey(startService(FakeVault(onSetCustomKey = { _, _ -> throw NotCustomPassphraseException() })), enc, mac).statusCode)
        assertEquals(8, transactSetCustomKey(startService(FakeVault(onSetCustomKey = { _, _ -> throw VaultNotSyncedException() })), enc, mac).statusCode)
        val local = FakeVault()
        assertEquals("local account", 11007, transactSetCustomKey(startService(local, account = null), enc, mac).statusCode)
        assertNull(local.receivedEnc)
        val logs = ShadowLog.getLogsForTag("ChromePasswordService").map { it.msg }
        assertTrue(logs.none { it.contains(String(enc, Charsets.UTF_8)) || it.contains(String(mac, Charsets.UTF_8)) })
    }

    @Test fun keyRetrievalRequiredOpensRecovery() {
        val manager = AccountManager.get(RuntimeEnvironment.getApplication())
        shadowOf(manager).addAccount(owner)
        manager.setUserData(owner, "GoogleUserId", "1234")
        val status = transactList(startService(FakeVault(onList = { throw KeyRetrievalRequiredException() })))
        assertEquals(ChromePasswordService.STATUS_KEY_RETRIEVAL_REQUIRED, status.statusCode)
        val intent = shadowOf(status.resolution).savedIntent
        assertEquals(GenericActivity::class.java.name, intent.component?.className)
        assertEquals("chromesync", intent.getStringExtra(GenericActivity.EXTRA_SECURITY_DOMAIN))
        assertEquals(1, intent.getIntExtra(GenericActivity.EXTRA_OPERATION, 0))
        assertTrue(intent.getBooleanExtra(GenericActivity.EXTRA_OFFER_RESET, false))
    }

    @Test fun deleteWithOriginDeletesLikeCode4() {
        val vault = FakeVault()
        val binder = startService(vault)
        assertEquals(0, transactDeleteWithOrigin(binder, password).statusCode)
        assertEquals(0, transactDelete(binder, password).statusCode)
        assertEquals(2, vault.deletes.size)
        assertArrayEquals(Proto.field(1, password), vault.deletes[0])
        assertArrayEquals(vault.deletes[0], vault.deletes[1])
        assertEquals("unparsable entity", 11008, transactDeleteWithOrigin(binder, byteArrayOf(1, 2, 3)).statusCode)
        assertEquals("oversized entity", 11021, transactDeleteWithOrigin(binder, ByteArray(512 * 1024 + 1)).statusCode)
    }

    @Test fun containerDecryptionTokenIsAnImmediateInternalError() {
        val latch = CountDownLatch(1)
        val seen = AtomicReference<Triple<Int, Int, Int>>()
        val cb = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                data.enforceInterface("com.google.android.gms.chromesync.firstparty.internal.IGetContainerDecryptionTokenCallback")
                assertEquals(1, data.readInt())
                val status = Status.CREATOR.createFromParcel(data)
                seen.set(Triple(status.statusCode, data.readInt(), data.dataAvail()))
                latch.countDown()
                return true
            }
        }
        val binder = startService(FakeVault())
        val data = Parcel.obtain(); val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(ChromePasswordService.DESCRIPTOR)
            data.writeStrongBinder(cb)
            data.emptyObject()
            data.writeInt(0)
            data.setDataPosition(0)
            assertTrue(binder.transact(11, data, reply, 0))
            reply.readException()
        } finally { data.recycle(); reply.recycle() }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        assertEquals("Status(8), no token, no ApiMetadata", Triple(8, 0, 0), seen.get())
    }

    @Test fun entitiesOverTheGmsLimitAreTooLarge() {
        val vault = FakeVault()
        val binder = startService(vault)
        val big = PasswordData.create("https://example.com/", "https://example.com/", "user", "x".repeat(10_300), 0).encode()
        assertEquals(11021, transactUpsert(binder, Proto.field(1, big)).statusCode)
        assertEquals(11021, transactSetSetting(binder, "name", "v".repeat(10_300)).statusCode)
        assertTrue(vault.upserts.isEmpty() && vault.preferences.isEmpty())
        assertEquals(0, transactUpsert(binder, Proto.field(1, password)).statusCode)
        assertEquals(0, transactSetSetting(binder, "name", "value").statusCode)
        assertEquals(mapOf("name" to "value"), vault.preferences)
        assertEquals("missing entity", 11013, transact(binder, 3, statusCallback) { writeInt(1); Bundle().writeToParcel(this, 0) }.statusCode)
    }

    @Test fun readsSurviveTransientFailuresWithLocalData() {
        val asked = ArrayList<Boolean>()
        val binder = startService(FakeVault(onList = { sync -> asked.add(sync); if (sync) throw PasswordRpcException(14, false) else emptyList() }))
        assertEquals(0, transactList(binder).statusCode)
        assertEquals(listOf(true, false), asked)
        val unsynced = startService(FakeVault(onList = { sync -> if (sync) throw IOException() else throw VaultNotSyncedException() }))
        var rows = -1
        assertEquals(0, transact(unsynced, 2, list, read = {
            readInt() // PasswordListInfo
            if (readInt() != 0) rows = com.google.android.gms.common.data.DataHolder.CREATOR.createFromParcel(this).count
        }) { emptyObject() }.statusCode)
        assertEquals("an account that never synced lists nothing", 0, rows)
        assertEquals("crypto errors still surface", 11000, transactList(startService(FakeVault(onList = { throw PassphraseRequiredException() }))).statusCode)
    }

    @Test fun settingReadsFallBackToTheSyncedValue() {
        var present = -1; var value: String? = null
        val binder = startService(FakeVault(onGetPreference = { throw AuthTokenUnavailableException() }, cached = mapOf("name" to "local")))
        assertEquals(0, transactGetSetting(binder, "name", read = { present = readInt(); value = readString() }).statusCode)
        assertEquals(1, present)
        assertEquals("local", value)
    }

    @Test fun aPendingUploadIsAwaitedOnceInsteadOfFailing() {
        var attempts = 0
        val vault = FakeVault(onUpsert = { if (attempts++ == 0) throw PendingMutationException() })
        assertEquals(0, transactUpsert(startService(vault), Proto.field(1, password)).statusCode)
        assertEquals(1, vault.refreshes)
        assertEquals(0, vault.preferenceRefreshes)
        assertEquals(1, vault.upserts.size)
    }

    @Test fun aPendingSettingWaitsForTheSettingsUploadNotThePasswords() {
        var attempts = 0
        val vault = FakeVault(onSetPreference = { if (attempts++ == 0) throw PendingMutationException() },
            onRefresh = { throw KeyRetrievalRequiredException() })
        assertEquals(0, transactSetSetting(startService(vault), "name", "value").statusCode)
        assertEquals(1, vault.preferenceRefreshes)
        assertEquals("password sync, here locked, is not involved", 0, vault.refreshes)
        assertEquals(mapOf("name" to "value"), vault.preferences)
    }

    @Test fun resolutionsKeepTheirOwnAccount() {
        val service = Robolectric.buildService(TestChromePasswordService::class.java).create().get()
        val other = Account("other@example.com", "com.google")
        for ((failure, code, extra) in listOf(Triple(PassphraseRequiredException(), 11000, "account"),
                Triple(AuthTokenUnavailableException(), 11005, LoginActivity.EXTRA_RE_AUTH_ACCOUNT))) {
            val first = service.statusFor(2, failure, owner)
            val second = service.statusFor(2, failure, other)
            assertEquals(code, first.statusCode)
            assertEquals(code, second.statusCode)
            fun target(status: Status) = shadowOf(status.resolution).savedIntent.getParcelableExtra(extra, Account::class.java)
            assertEquals("$failure: another account's resolution leaves this one alone", owner, target(first))
            assertEquals(other, target(second))
            assertEquals("the same account reuses its resolution", first.resolution, service.statusFor(2, failure, owner).resolution)
        }
    }

    @Test fun anInvalidFacetIsADeveloperError() {
        assertEquals(10, transactAffiliated(startService(FakeVault()), "not a facet").statusCode)
    }

    @Test fun featuresAreTheRequestedChromesyncFeatures() {
        val all = GetServiceRequest(303).negotiatedFeatures(ChromePasswordService.FEATURES)
        assertEquals(14, all.size)
        assertTrue(all.all { it.version == 1L })
        val chrome = GetServiceRequest(303).apply {
            apiFeatures = arrayOf(Feature("FIRSTPARTY_CHROME", 1), Feature("FIRSTPARTY_PASSWORD_DELETE", 1),
                Feature("FIRSTPARTY_CHROME_LIST_AFFILIATED_PASSWORDS", 1), Feature("FIRSTPARTY_LIST_ALL_PASSWORDS_WITH_UI_INFO", 1),
                Feature("FIRSTPARTY_SET_CUSTOM_PASSPHRASE_DECRYPTION_KEY_MATERIAL", 1), Feature("FIRSTPARTY_TAB_CONTEXT", 1))
        }.negotiatedFeatures(ChromePasswordService.FEATURES)
        assertEquals(6, chrome.size)
    }
}
