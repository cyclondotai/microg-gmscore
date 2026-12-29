/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.passwords

import android.accounts.Account
import android.accounts.AccountManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Parcel
import com.google.android.gms.common.api.Status
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.auth.AuthManager
import org.microg.gms.auth.folsom.utils.LocalKeyManager
import org.microg.gms.common.Constants
import org.microg.gms.settings.SettingsContract
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAccountManager
import org.robolectric.shadows.ShadowBinder
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.util.ReflectionHelpers
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Robolectric's base AccountManager shadow has no account visibility, which granting a token sets. */
@Implements(AccountManager::class)
class PasswordAccountManagerShadow : ShadowAccountManager() {
    @Implementation fun setAccountVisibility(account: Account, packageName: String, value: Int): Boolean = true
}

/** The real repository and Keystore-free vault store: activation of a new account, and deletion before the first sync. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [PasswordAccountManagerShadow::class])
class PasswordRepositoryTest {
    private class RecordingSyncWork : PasswordSyncWork {
        val calls: MutableList<String> = Collections.synchronizedList(ArrayList())
        override fun enqueuePeriodic(context: Context, name: String, account: Account) { calls.add("periodic:$name") }
        override fun enqueueNow(context: Context, name: String, account: Account) { calls.add("now:$name") }
        override fun cancel(context: Context, name: String) { calls.add("cancel:$name") }
    }

    /** microG's settings with push (GCM) on, so turning sync on asks for a push connection. */
    class PushSettings : ContentProvider() {
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?) =
            MatrixCursor(projection!!).apply { addRow(projection.map { if (it == SettingsContract.Gcm.ENABLE_GCM) 1 else 0 }) }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
    }

    private class MemoryStore(var state: VaultState = VaultState()) : VaultStore {
        override fun <T> locked(action: (VaultSession) -> T): T = synchronized(this) {
            action(object : VaultSession {
                override fun load() = state
                override fun save(state: VaultState) { this@MemoryStore.state = state }
            })
        }
    }

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val work = RecordingSyncWork()
    private lateinit var previousWork: PasswordSyncWork

    @Before fun setUp() {
        // A process singleton that keeps the Context, and so the accounts, of the test that first used it.
        ReflectionHelpers.setStaticField(LocalKeyManager::class.java, "instance", null)
        if (java.security.Security.getProvider("AndroidKeyStore") == null) {
            java.security.Security.addProvider(TestAndroidKeyStoreProvider)
        }
        TestAndroidKeyStoreProvider.storedKeys.clear()
        previousWork = PasswordRepository.syncWork
        PasswordRepository.syncWork = work
        ShadowContentResolver.registerProviderInternal(SettingsContract.getAuthority(context), PushSettings())
    }

    @After fun tearDown() {
        PasswordRepository.syncWork = previousWork
        java.security.Security.removeProvider("AndroidKeyStore")
    }

    // The vault database outlives a test in this JVM, so every test uses its own Google user ID.
    private fun googleAccount(name: String, userId: String): Account {
        val account = Account(name, "com.google")
        val manager = AccountManager.get(context)
        shadowOf(manager).addAccount(account)
        manager.setUserData(account, "GoogleUserId", userId)
        return account
    }

    private fun tokenGranted(account: Account) = AuthManager(context, account.name, Constants.GMS_PACKAGE_NAME,
        "oauth2:https://www.googleapis.com/auth/chromesync").apply { setPackageSignature(Constants.GMS_PACKAGE_SIGNATURE_SHA1) }.isPermitted

    private fun pushRequested() = shadowOf(RuntimeEnvironment.getApplication()).broadcastIntents.any { it.action == "org.microg.gms.gcm.RECONNECT" }

    private fun setupWork(userId: String): List<String> {
        val marker = PasswordRepository.hash("google:$userId")
        return listOf("periodic:password-periodic-$marker", "now:password-now-$marker")
    }

    @Test fun aNewAccountStartsOffUntilAFirstPartyCallRunsTheSyncSetup() {
        val account = googleAccount("activation@example.com", "synthetic-activation-1")
        val repository = PasswordRepository(context, account)
        assertFalse("reading or constructing never turns sync on", repository.enabled)
        assertThrows(PasswordSyncDisabledException::class.java) { repository.list() }
        assertFalse(PasswordRepository(context, account).enabled)
        assertFalse(tokenGranted(account))
        assertTrue(work.calls.isEmpty())

        repository.enableForFirstParty()
        assertTrue(repository.enabled)
        assertTrue("durable", PasswordRepository(context, account).enabled)
        assertTrue("token granted", tokenGranted(account))
        assertTrue("push connection requested", pushRequested())
        assertEquals("hourly and immediate sync work", setupWork("synthetic-activation-1"), work.calls)

        repository.enableForFirstParty()
        assertEquals("an enabled account is not set up again", 2, work.calls.size)
    }

    @Test fun aNewAccountsFirstChromeCallTurnsSyncOnWithItsSetup() {
        val account = googleAccount("chrome-activation@example.com", "synthetic-activation-2")
        assertFalse(PasswordRepository(context, account).enabled)
        val password = PasswordData.create("https://example.com/", "https://example.com/", "user", "secret", 0).encode()
        val status = chromeUpsert(account, Proto.field(1, password))
        assertNotEquals("Chrome never sees sync off", ChromePasswordService.STATUS_DATA_NOT_SUBSCRIBED, status)
        assertTrue(PasswordRepository(context, account).enabled)
        assertTrue("token granted", tokenGranted(account))
        assertTrue("push connection requested", pushRequested())
        assertEquals("hourly and immediate sync work", setupWork("synthetic-activation-2"), work.calls)
    }

    private fun chromeUpsert(account: Account, entity: ByteArray): Int {
        val latch = CountDownLatch(1)
        val status = AtomicReference<Status>()
        val callback = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                data.enforceInterface("com.google.android.gms.common.api.internal.IStatusCallback")
                if (data.readInt() != 0) status.set(Status.CREATOR.createFromParcel(data))
                latch.countDown()
                return true
            }
        }
        val uid = 10234
        val service = Robolectric.buildService(ChromePasswordService::class.java).create().get()
        ShadowBinder.setCallingUid(uid)
        val binder = service.createBinder(uid, account)
        val data = Parcel.obtain(); val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(ChromePasswordService.DESCRIPTOR)
            data.writeStrongBinder(callback)
            data.writeInt(1); Bundle().apply { putByteArray("entity", entity) }.writeToParcel(data, 0)
            data.writeInt(0) // nullable ApiMetadata
            data.setDataPosition(0)
            assertTrue(binder.transact(3, data, reply, 0))
            reply.readException()
        } finally { data.recycle(); reply.recycle() }
        assertTrue("timed out waiting for callback", latch.await(5, TimeUnit.SECONDS))
        return status.get().statusCode
    }

    private fun record(tag: String) = Proto.field(1, "passwords/$tag") + Proto.field(2, tag)
    private fun enqueueDelete(store: VaultStore, tag: String): (VaultSession) -> Unit = { session ->
        VaultSync(PasswordApi(PasswordTransport { _, _ -> error("enqueue is local") }), store).enqueue(session, MutationKind.DELETE, tag)
    }

    @Test fun deletingBeforeTheFirstSyncSyncsFirstAndDeletesWhatItFinds() {
        val store = MemoryStore()
        var refreshes = 0
        val queued = PasswordRepository.queueDeletion(store, "tag-1", {
            refreshes++
            store.state = VaultState(metadata = byteArrayOf(1), lastSyncMillis = 1L, records = mutableListOf(record("tag-1")))
        }, enqueueDelete(store, "tag-1"))
        assertTrue(queued)
        assertEquals(1, refreshes)
        assertEquals(listOf(MutationKind.DELETE to "tag-1"), store.state.mutations.map { it.kind to it.tag })
    }

    @Test fun deletingBeforeTheFirstSyncFailsWithTheSync() {
        val store = MemoryStore()
        var enqueued = false
        val failure = assertThrows(PasswordRpcException::class.java) {
            PasswordRepository.queueDeletion(store, "tag-1", { throw PasswordRpcException(14, false) }) { enqueued = true }
        }
        assertEquals("the sync's failure reaches Chrome, not SUCCESS", 14, failure.code)
        assertFalse(enqueued)
        assertTrue(store.state.mutations.isEmpty())
    }

    @Test fun deletingWhatASyncedVaultLacksSucceedsWithoutAChange() {
        val afterSync = MemoryStore()
        assertFalse(PasswordRepository.queueDeletion(afterSync, "tag-1", { afterSync.state = VaultState(metadata = byteArrayOf(1), lastSyncMillis = 1L) }) {
            fail("nothing to delete")
        })
        val synced = MemoryStore(VaultState(metadata = byteArrayOf(1), lastSyncMillis = 1L, records = mutableListOf(record("tag-2"))))
        assertFalse(PasswordRepository.queueDeletion(synced, "tag-1", { fail("a synced vault knows what is gone") }) {
            fail("nothing to delete")
        })
        assertTrue(PasswordRepository.queueDeletion(synced, "tag-2", { fail("a synced vault knows what it holds") }, enqueueDelete(synced, "tag-2")))
        assertEquals(listOf("tag-2"), synced.state.mutations.map { it.tag })
    }

    @Test fun metadataWithoutCompletedSyncStillRefreshesBeforeDeletion() {
        val store = MemoryStore(VaultState(metadata = byteArrayOf(1), lastSyncMillis = 0L))
        assertThrows(VaultNotSyncedException::class.java) { PasswordRepository.queueDeletion(store, "tag-1", {}) { fail() } }
    }

    @Test fun aSyncThatLeavesTheVaultUnsyncedCannotConfirmADeletion() {
        val store = MemoryStore()
        assertThrows(VaultNotSyncedException::class.java) { PasswordRepository.queueDeletion(store, "tag-1", {}) { fail() } }
    }

    @Test fun failedActivationStaysDisabledAndRetriesCleanly() {
        val account = googleAccount("retry@example.com", "99")
        var failOnce = true
        val scheduled = mutableListOf<String>()
        PasswordRepository.syncWork = object : PasswordSyncWork {
            override fun enqueuePeriodic(context: Context, name: String, account: Account) {
                if (failOnce) { failOnce = false; throw IllegalStateException("WorkManager timeout") }
                scheduled.add("periodic:$name")
            }
            override fun enqueueNow(context: Context, name: String, account: Account) { scheduled.add("now:$name") }
            override fun cancel(context: Context, name: String) {}
        }
        val repo = PasswordRepository(context, account)
        assertThrows(IllegalStateException::class.java) { repo.enableForFirstParty() }
        assertFalse("failed activation must not mark sync enabled", repo.enabled)
        repo.enableForFirstParty()
        assertTrue(repo.enabled)
        assertEquals(2, scheduled.size)
    }

    @Test fun markFilledUpdatesOnlyLastFilledAndSchedulesSyncAsynchronously() {
        val account = googleAccount("mark-filled@example.com", "synthetic-mark-filled-1")
        val enqueueStarted = CountDownLatch(1)
        val allowEnqueueFinish = CountDownLatch(1)
        val enqueueFinished = CountDownLatch(1)
        PasswordRepository.syncWork = object : PasswordSyncWork {
            override fun enqueuePeriodic(context: Context, name: String, account: Account) = Unit
            override fun enqueueNow(context: Context, name: String, account: Account) {
                if (enqueueStarted.count > 0) {
                    enqueueStarted.countDown()
                    assertTrue("test release latch timed out", allowEnqueueFinish.await(5, TimeUnit.SECONDS))
                    enqueueFinished.countDown()
                }
            }
            override fun cancel(context: Context, name: String) = Unit
        }
        val repo = PasswordRepository(context, account)
        repo.store.setEnabled(true)
        val customKey = NigoriKey(ByteArray(16) { 3 }, ByteArray(16) { 4 })
        val exported = customKey.export()
        val metadata = Proto.field(1, "passwords/root") + Proto.field(
            3,
            Proto.field(1, customKey.encrypt(Proto.field(2, exported))) + Proto.integer(2, 4),
        )
        val initialUsedMs = 1_700_000_000_000L
        val filledMs = 1_700_000_060_000L
        val original = PasswordData.create("https://example.com/", "https://example.com/", "alice", "secret-1", initialUsedMs)
            .withLastUsed(initialUsedMs)
        val tag = original.tag()
        val keys = VaultKeys.unlock(metadata, customKey = exported)
        try {
            val entity = PasswordResourceCodec.encrypt(original, keys, Proto.field(1, "passwords/$tag") + Proto.field(2, tag) + Proto.field(5, "v1"))
            repo.store.locked { session ->
                session.save(VaultState(metadata = metadata, customKey = exported.copyOf(), records = mutableListOf(entity), lastSyncMillis = 1L))
            }
        } finally {
            keys.destroy()
            customKey.destroy()
            exported.fill(0)
        }

        // markFilled must return immediately without blocking on enqueueNow.
        val updated = repo.markFilled(tag, "alice", "secret-1", filledMs)
        assertTrue(updated)
        assertTrue("async sync scheduler should start", enqueueStarted.await(5, TimeUnit.SECONDS))
        assertEquals("markFilled must not wait for RemoteWorkManager/enqueueNow", 1L, enqueueFinished.count)
        allowEnqueueFinish.countDown()
        assertTrue("async sync scheduler should complete", enqueueFinished.await(5, TimeUnit.SECONDS))

        val stored = repo.list().single()
        assertEquals("markFilled must update lastFilled", filledMs, stored.data.lastFilledMillis)
        assertEquals("markFilled must not overwrite lastUsed", initialUsedMs, stored.data.lastUsedMillis)
        assertEquals("secret-1", stored.data.password)
    }

    @Test fun markFilledDoesNotOverwriteConcurrentPasswordEditOrResurrectDeletedCredential() {
        // 1. Synced PasswordRepository
        val account = googleAccount("mark-filled-race@example.com", "synthetic-mark-filled-2")
        val repo = PasswordRepository(context, account)
        repo.store.setEnabled(true)
        val customKey = NigoriKey(ByteArray(16) { 5 }, ByteArray(16) { 6 })
        val exported = customKey.export()
        val metadata = Proto.field(1, "passwords/root") + Proto.field(
            3,
            Proto.field(1, customKey.encrypt(Proto.field(2, exported))) + Proto.integer(2, 4),
        )
        val t0 = 1_700_000_000_000L
        val original = PasswordData.create("https://shop.example/", "https://shop.example/", "bob", "old-pw", t0)
        val tag = original.tag()
        val keys = VaultKeys.unlock(metadata, customKey = exported)
        try {
            val entity = PasswordResourceCodec.encrypt(original, keys, Proto.field(1, "passwords/$tag") + Proto.field(2, tag) + Proto.field(5, "v1"))
            repo.store.locked { session ->
                session.save(VaultState(metadata = metadata, customKey = exported.copyOf(), records = mutableListOf(entity), lastSyncMillis = 1L))
            }
        } finally {
            keys.destroy()
            customKey.destroy()
            exported.fill(0)
        }

        // Concurrent password change happens before fill timestamp write.
        repo.upsert(Proto.field(1, original.withPassword("new-pw", t0 + 1_000L).encode()))
        assertFalse("stale fill must not overwrite newer password", repo.markFilled(tag, "bob", "old-pw", t0 + 2_000L))
        val afterEdit = repo.list().single().data
        assertEquals("new-pw", afterEdit.password)
        assertEquals(0L, afterEdit.lastFilledMillis)

        // Concurrent deletion happens before fill timestamp write.
        repo.delete(Proto.field(1, afterEdit.encode()))
        assertFalse("stale fill must not resurrect deleted credential", repo.markFilled(tag, "bob", "new-pw", t0 + 3_000L))
        assertTrue(repo.list().isEmpty())

        // 2. Local DevicePasswordVault
        val deviceVault = DevicePasswordVault(context, "mark-filled-device-test")
        deviceVault.upsert(Proto.field(1, original.withLastUsed(t0).encode()))
        assertTrue(deviceVault.markFilled(tag, "bob", "old-pw", t0 + 5_000L))
        val deviceAfterFill = deviceVault.list().single().data
        assertEquals(t0 + 5_000L, deviceAfterFill.lastFilledMillis)
        assertEquals(t0, deviceAfterFill.lastUsedMillis)

        deviceVault.upsert(Proto.field(1, deviceAfterFill.withPassword("device-new-pw", t0 + 6_000L).encode()))
        assertFalse(deviceVault.markFilled(tag, "bob", "old-pw", t0 + 7_000L))
        assertEquals("device-new-pw", deviceVault.list().single().data.password)

        deviceVault.delete(Proto.field(1, deviceVault.list().single().data.encode()))
        assertFalse(deviceVault.markFilled(tag, "bob", "device-new-pw", t0 + 8_000L))
        assertTrue(deviceVault.list().isEmpty())
    }
}

private object TestAndroidKeyStoreProvider : java.security.Provider("AndroidKeyStore", 1.0, "In-memory test AndroidKeyStore") {
    val storedKeys = java.util.concurrent.ConcurrentHashMap<String, javax.crypto.SecretKey>()

    init {
        put("KeyStore.AndroidKeyStore", TestAndroidKeyStoreSpi::class.java.name)
        put("KeyGenerator.AES", TestAndroidKeyGeneratorSpi::class.java.name)
    }
}

class TestAndroidKeyStoreSpi : java.security.KeyStoreSpi() {
    override fun engineGetKey(alias: String, password: CharArray?): java.security.Key? = TestAndroidKeyStoreProvider.storedKeys[alias]
    override fun engineGetCertificateChain(alias: String?): Array<java.security.cert.Certificate>? = null
    override fun engineGetCertificate(alias: String?): java.security.cert.Certificate? = null
    override fun engineGetCreationDate(alias: String?): java.util.Date = java.util.Date(0)
    override fun engineSetKeyEntry(alias: String, key: java.security.Key, password: CharArray?, chain: Array<out java.security.cert.Certificate>?) {
        if (key is javax.crypto.SecretKey) TestAndroidKeyStoreProvider.storedKeys[alias] = key
    }
    override fun engineSetKeyEntry(alias: String?, key: ByteArray?, chain: Array<out java.security.cert.Certificate>?) = Unit
    override fun engineSetCertificateEntry(alias: String?, cert: java.security.cert.Certificate?) = Unit
    override fun engineDeleteEntry(alias: String) { TestAndroidKeyStoreProvider.storedKeys.remove(alias) }
    override fun engineAliases(): java.util.Enumeration<String> = Collections.enumeration(TestAndroidKeyStoreProvider.storedKeys.keys)
    override fun engineContainsAlias(alias: String): Boolean = TestAndroidKeyStoreProvider.storedKeys.containsKey(alias)
    override fun engineSize(): Int = TestAndroidKeyStoreProvider.storedKeys.size
    override fun engineIsKeyEntry(alias: String): Boolean = TestAndroidKeyStoreProvider.storedKeys.containsKey(alias)
    override fun engineIsCertificateEntry(alias: String?): Boolean = false
    override fun engineGetCertificateAlias(cert: java.security.cert.Certificate?): String? = null
    override fun engineStore(stream: java.io.OutputStream?, password: CharArray?) = Unit
    override fun engineLoad(stream: java.io.InputStream?, password: CharArray?) = Unit
}

class TestAndroidKeyGeneratorSpi : javax.crypto.KeyGeneratorSpi() {
    private var alias: String = "default"
    private var sizeBits: Int = 256

    override fun engineInit(random: java.security.SecureRandom?) = Unit
    override fun engineInit(params: java.security.spec.AlgorithmParameterSpec?, random: java.security.SecureRandom?) {
        val spec = params as android.security.keystore.KeyGenParameterSpec
        alias = spec.keystoreAlias
        if (spec.keySize > 0) sizeBits = spec.keySize
    }
    override fun engineInit(keysize: Int, random: java.security.SecureRandom?) { sizeBits = keysize }
    override fun engineGenerateKey(): javax.crypto.SecretKey {
        val raw = ByteArray(sizeBits / 8).also { java.security.SecureRandom().nextBytes(it) }
        val key = javax.crypto.spec.SecretKeySpec(raw, "AES")
        TestAndroidKeyStoreProvider.storedKeys[alias] = key
        return key
    }
}
