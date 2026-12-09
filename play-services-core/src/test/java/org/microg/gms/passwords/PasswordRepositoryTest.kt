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
        previousWork = PasswordRepository.syncWork
        PasswordRepository.syncWork = work
        ShadowContentResolver.registerProviderInternal(SettingsContract.getAuthority(context), PushSettings())
    }

    @After fun tearDown() { PasswordRepository.syncWork = previousWork }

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
}
