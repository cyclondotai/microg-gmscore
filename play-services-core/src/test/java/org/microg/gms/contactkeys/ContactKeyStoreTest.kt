/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.contactkeys

import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.google.android.gms.contactkeys.E2eeAccountKeyInfo
import com.google.android.gms.contactkeys.E2eeContactKeyParcelable.VERIFICATION_STATE_UNVERIFIED
import com.google.android.gms.contactkeys.E2eeContactKeyParcelable.VERIFICATION_STATE_VERIFICATION_FAILED
import com.google.android.gms.contactkeys.E2eeContactKeyParcelable.VERIFICATION_STATE_VERIFIED
import org.microg.gms.common.PersistentTrustedReceiver
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class ContactKeyStoreTest {
    private var time = 1_000L
    private val database = memoryDatabase()
    private val store = ContactKeyStore(database) { time }

    @After
    fun closeDatabase() = database.close()

    @Test
    fun contactKeyIsStoredWithItsContact() {
        assertTrue(store.upsertAccountKey(MESSAGES, DEVICE, ALICE, key(1, 2), listOf(contact("lk1", "Alice", ALICE))))
        val read = store.contactKeys(MESSAGES, "lk1").single()
        assertEquals("lk1", read.lookupKey)
        assertEquals(DEVICE, read.deviceId)
        assertEquals(ALICE, read.accountId)
        assertEquals(MESSAGES, read.ownerPackageName)
        assertEquals(1_000L, read.timeUpdated)
        assertArrayEquals(key(1, 2), read.keyValue)
        assertEquals(0, read.localVerificationState)
        assertEquals(0, read.remoteVerificationState)
        assertEquals("Alice", read.displayName)
        assertEquals(ALICE, read.phoneNumber)
        assertNull(read.emailAddress)
    }

    @Test
    fun aChangedKeyStartsUnverifiedAgain() {
        store.upsertAccountKey(MESSAGES, DEVICE, ALICE, key(1), listOf(contact("lk1")))
        assertTrue(store.setContactKeyLocalState(MESSAGES, DEVICE, ALICE, 2))
        assertTrue(store.setContactKeyRemoteState(MESSAGES, DEVICE, ALICE, 2))

        time = 2_000
        assertFalse("same key, same contact: nothing changes", store.upsertAccountKey(MESSAGES, DEVICE, ALICE, key(1), listOf(contact("lk1"))))
        store.accountKeys(MESSAGES).single().let {
            assertEquals(2, it.localVerificationState)
            assertEquals(2, it.remoteVerificationState)
        }

        time = 3_000
        assertTrue(store.upsertAccountKey(MESSAGES, DEVICE, ALICE, key(9), emptyList()))
        store.accountKeys(MESSAGES).single().let {
            assertArrayEquals(key(9), it.keyValue)
            assertEquals(0, it.localVerificationState)
            assertEquals(0, it.remoteVerificationState)
            assertEquals(3_000L, it.timeUpdated)
            assertEquals(listOf("lk1"), it.contactInfos.map { c -> c.lookupKey })
        }
    }

    @Test
    fun contactsAreMergedAndTheirDetailsUpdated() {
        store.upsertAccountKey(MESSAGES, DEVICE, ALICE, key(1), listOf(contact("lk1", "Alice")))
        time = 2_000
        assertTrue(store.upsertAccountKey(MESSAGES, DEVICE, ALICE, key(1), listOf(contact("lk2", "Alice (work)"), contact("lk1", "Alice A."))))
        val key = store.accountKeys(MESSAGES).single()
        assertEquals(listOf("lk1" to "Alice A.", "lk2" to "Alice (work)"), key.contactInfos.map { it.lookupKey to it.displayName })
        assertEquals(2_000L, key.timeUpdated)
        assertEquals(2, store.contactKeys(MESSAGES).size)
    }

    @Test
    fun removingTheLastContactRemovesTheKey() {
        store.upsertAccountKey(MESSAGES, DEVICE, ALICE, key(1), listOf(contact("lk1"), contact("lk2")))
        assertTrue(store.removeContactKey(MESSAGES, "lk1", DEVICE, ALICE))
        assertEquals(listOf("lk2"), store.accountKeys(MESSAGES).single().contactInfos.map { it.lookupKey })
        assertFalse(store.removeContactKey(MESSAGES, "lk1", DEVICE, ALICE))
        assertTrue(store.removeContactKey(MESSAGES, "lk2", DEVICE, ALICE))
        assertTrue(store.accountKeys(MESSAGES).isEmpty())
    }

    @Test
    fun anAccountKeyWithoutContactsStaysUntilRemoved() {
        store.upsertAccountKey(MESSAGES, DEVICE, ALICE, key(1), emptyList())
        assertEquals(0, store.accountKeys(MESSAGES).single().contactInfos.size)
        assertTrue("a key without contacts is no contact key", store.contactKeys(MESSAGES).isEmpty())
        assertTrue(store.removeAccountKey(MESSAGES, DEVICE, ALICE))
        assertFalse(store.removeAccountKey(MESSAGES, DEVICE, ALICE))
    }

    @Test
    fun keysBelongToTheAppThatStoredThem() {
        store.upsertAccountKey(MESSAGES, DEVICE, ALICE, key(1), listOf(contact("lk1")))
        store.upsertAccountKey(OTHER_APP, DEVICE, ALICE, key(2), listOf(contact("lk1")))

        assertEquals(listOf(MESSAGES, OTHER_APP), store.contactKeys(null, "lk1").map { it.ownerPackageName })
        assertArrayEquals(key(2), store.contactKeys(OTHER_APP, "lk1").single().keyValue)
        assertTrue(store.removeAccountKey(OTHER_APP, DEVICE, ALICE))
        assertArrayEquals(key(1), store.contactKeys(null, "lk1").single().keyValue)
        assertFalse(store.setContactKeyLocalState(OTHER_APP, DEVICE, ALICE, 2))
    }

    @Test
    fun accountKeysCanBeFilteredByAccount() {
        store.upsertAccountKey(MESSAGES, DEVICE, ALICE, key(1), emptyList())
        store.upsertAccountKey(MESSAGES, "tablet", ALICE, key(2), emptyList())
        store.upsertAccountKey(MESSAGES, DEVICE, BOB, key(3), emptyList())
        assertEquals(2, store.accountKeys(MESSAGES, listOf(ALICE)).size)
        assertEquals(listOf(BOB), store.accountKeys(MESSAGES, listOf(BOB)).map { it.accountId })
        assertEquals(3, store.accountKeys(MESSAGES, listOf(ALICE, BOB)).size)
        assertTrue(store.accountKeys(MESSAGES, emptyList()).isEmpty())
        assertTrue(store.accountKeys(OTHER_APP).isEmpty())
    }

    @Test
    fun bulkUpsertReportsTheAccountsThatChanged() {
        store.upsertAccountKey(MESSAGES, DEVICE, ALICE, key(1), listOf(contact("lk1")))
        val changed = store.upsertAccountKeys(MESSAGES, listOf(
            E2eeAccountKeyInfo(DEVICE, ALICE, key(1), listOf(contact("lk1"))),
            E2eeAccountKeyInfo(DEVICE, BOB, key(2), listOf(contact("lk2"))),
        ))
        assertEquals(setOf(BOB), changed)
        assertEquals(2, store.accountKeys(MESSAGES).size)
    }

    @Test
    fun selfKeysWork() {
        assertTrue(store.upsertSelfKey(MESSAGES, DEVICE, ALICE, key(5)))
        assertFalse(store.upsertSelfKey(MESSAGES, DEVICE, ALICE, key(5)))
        assertTrue(store.setSelfKeyRemoteState(MESSAGES, DEVICE, ALICE, 2))
        assertEquals(2, store.selfKeys(MESSAGES).single().remoteVerificationState)

        time = 5_000
        assertTrue(store.upsertSelfKey(MESSAGES, DEVICE, ALICE, key(6)))
        store.selfKeys(MESSAGES, DEVICE, ALICE).single().let {
            assertArrayEquals(key(6), it.keyValue)
            assertEquals(0, it.remoteVerificationState)
            assertEquals(5_000L, it.timeUpdated)
        }
        store.upsertSelfKey(OTHER_APP, DEVICE, BOB, key(7))
        assertEquals(2, store.selfKeys(null).size)
        assertEquals(1, store.selfKeys(OTHER_APP).size)

        assertTrue(store.removeSelfKey(MESSAGES, DEVICE, ALICE))
        assertFalse(store.removeSelfKey(MESSAGES, DEVICE, ALICE))
        assertFalse(store.setSelfKeyRemoteState(MESSAGES, DEVICE, ALICE, 1))
        assertEquals(listOf(OTHER_APP), store.selfKeys(null).map { it.ownerPackageName })
    }

    @Test
    fun keysSurviveReopeningTheDatabase() {
        val context = RuntimeEnvironment.getApplication()
        val name = "contactkeys-test.db"
        val helper = ContactKeyStore.OpenHelper(context, name)
        ContactKeyStore(helper).apply {
            upsertAccountKey(MESSAGES, DEVICE, ALICE, key(1, 2, 3), listOf(contact("lk1")))
            setContactKeyLocalState(MESSAGES, DEVICE, ALICE, 2)
            upsertSelfKey(MESSAGES, DEVICE, BOB, key(4))
        }
        helper.close()

        val reopenedHelper = ContactKeyStore.OpenHelper(context, name)
        val reopened = ContactKeyStore(reopenedHelper)
        reopened.accountKeys(MESSAGES).single().let {
            assertArrayEquals(key(1, 2, 3), it.keyValue)
            assertEquals(2, it.localVerificationState)
            assertEquals("lk1", it.contactInfos.single().lookupKey)
        }
        assertArrayEquals(key(4), reopened.selfKeys(MESSAGES).single().keyValue)
        reopenedHelper.close()
        context.deleteDatabase(name)
    }

    @Test
    fun recordedVerificationReplaysOnDeleteAndReupload() {
        store.upsertAccountKey(MESSAGES, DEVICE, ALICE, key(1, 2), listOf(contact("lk1")))
        store.recordVerification(MESSAGES, ALICE, mapOf(DEVICE to key(1, 2)))
        assertTrue(store.removeAccountKey(MESSAGES, DEVICE, ALICE))
        assertTrue(store.accountKeys(MESSAGES).isEmpty())

        assertTrue(store.upsertAccountKey(MESSAGES, DEVICE, ALICE, key(1, 2), listOf(contact("lk1"))))
        assertEquals(VERIFICATION_STATE_VERIFIED, store.accountKeys(MESSAGES).single().localVerificationState)
    }

    @Test
    fun recordedVerificationDoesNotCarryOverToDifferentKey() {
        store.upsertAccountKey(MESSAGES, DEVICE, ALICE, key(1), listOf(contact("lk1")))
        store.recordVerification(MESSAGES, ALICE, mapOf(DEVICE to key(1)))
        store.setContactKeyLocalState(MESSAGES, DEVICE, ALICE, VERIFICATION_STATE_VERIFIED)

        // Rotated key bytes must start UNVERIFIED.
        assertTrue(store.upsertAccountKey(MESSAGES, DEVICE, ALICE, key(9), emptyList()))
        assertEquals(VERIFICATION_STATE_UNVERIFIED, store.accountKeys(MESSAGES).single().localVerificationState)

        // Re-uploading the previously verified key bytes replays VERIFIED.
        assertTrue(store.upsertAccountKey(MESSAGES, DEVICE, ALICE, key(1), emptyList()))
        assertEquals(VERIFICATION_STATE_VERIFIED, store.accountKeys(MESSAGES).single().localVerificationState)
    }

    @Test
    fun v1DatabaseUpgradesCleanlyToV2AndReplaysVerifications() {
        val context = RuntimeEnvironment.getApplication()
        val name = "contactkeys-v1-upgrade-test.db"
        context.deleteDatabase(name)

        // Seed a real version-1 database without verifications / verified_keys tables.
        val v1Helper = object : SQLiteOpenHelper(context, name, null, 1) {
            override fun onCreate(db: SQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE account_keys (owner_package TEXT NOT NULL, device_id TEXT NOT NULL, account_id TEXT NOT NULL, " +
                        "key_value BLOB NOT NULL, time_updated INTEGER NOT NULL, local_verification_state INTEGER NOT NULL, " +
                        "remote_verification_state INTEGER NOT NULL, PRIMARY KEY (owner_package, device_id, account_id))"
                )
                db.execSQL(
                    "CREATE TABLE account_key_contacts (owner_package TEXT NOT NULL, device_id TEXT NOT NULL, account_id TEXT NOT NULL, " +
                        "lookup_key TEXT NOT NULL, display_name TEXT, phone_number TEXT, email_address TEXT, " +
                        "PRIMARY KEY (owner_package, device_id, account_id, lookup_key))"
                )
                db.execSQL(
                    "CREATE TABLE self_keys (owner_package TEXT NOT NULL, device_id TEXT NOT NULL, account_id TEXT NOT NULL, " +
                        "key_value BLOB NOT NULL, time_updated INTEGER NOT NULL, remote_verification_state INTEGER NOT NULL, " +
                        "PRIMARY KEY (owner_package, device_id, account_id))"
                )
                db.execSQL(
                    "INSERT INTO account_keys VALUES (?, ?, ?, ?, 1000, 2, 0)",
                    arrayOf<Any>(MESSAGES, DEVICE, ALICE, key(7, 8)),
                )
                db.execSQL(
                    "INSERT INTO account_key_contacts VALUES (?, ?, ?, 'lk1', 'Alice', NULL, NULL)",
                    arrayOf<Any>(MESSAGES, DEVICE, ALICE),
                )
            }

            override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
        }
        v1Helper.writableDatabase.close()
        v1Helper.close()

        val upgradedHelper = ContactKeyStore.OpenHelper(context, name)
        val upgraded = ContactKeyStore(upgradedHelper)
        upgraded.accountKeys(MESSAGES).single().let {
            assertArrayEquals(key(7, 8), it.keyValue)
            assertEquals(VERIFICATION_STATE_VERIFIED, it.localVerificationState)
        }
        upgraded.recordVerification(MESSAGES, ALICE, mapOf(DEVICE to key(7, 8)))
        upgraded.removeAccountKey(MESSAGES, DEVICE, ALICE)
        upgraded.upsertAccountKey(MESSAGES, DEVICE, ALICE, key(7, 8), listOf(contact("lk1")))
        assertEquals(VERIFICATION_STATE_VERIFIED, upgraded.accountKeys(MESSAGES).single().localVerificationState)
        upgradedHelper.close()
        context.deleteDatabase(name)
    }

    @Test
    fun removeAllForOwnerClearsKeysSelfKeysAndVerificationsWithoutTouchingOtherApps() {
        store.upsertAccountKey(MESSAGES, DEVICE, ALICE, key(1), listOf(contact("lk1")))
        store.upsertSelfKey(MESSAGES, DEVICE, BOB, key(2))
        store.recordVerification(MESSAGES, ALICE, mapOf(DEVICE to key(1)))

        store.upsertAccountKey(OTHER_APP, DEVICE, ALICE, key(3), listOf(contact("lk1")))
        store.upsertSelfKey(OTHER_APP, DEVICE, BOB, key(4))
        store.recordVerification(OTHER_APP, ALICE, mapOf(DEVICE to key(3)))

        assertTrue(store.removeAllForOwner(MESSAGES))
        assertFalse(store.removeAllForOwner(MESSAGES))

        // Everything belonging to MESSAGES is gone, including verification replay history.
        assertTrue(store.accountKeys(MESSAGES).isEmpty())
        assertTrue(store.contactKeys(MESSAGES).isEmpty())
        assertTrue(store.selfKeys(MESSAGES).isEmpty())
        store.upsertAccountKey(MESSAGES, DEVICE, ALICE, key(1), listOf(contact("lk1")))
        assertEquals(
            "cleared owner must not replay old verifications after reinstall/data-clear",
            VERIFICATION_STATE_UNVERIFIED,
            store.accountKeys(MESSAGES).single().localVerificationState,
        )

        // OTHER_APP keys, self keys, and verification replay history are untouched.
        assertEquals(1, store.accountKeys(OTHER_APP).size)
        assertEquals(1, store.selfKeys(OTHER_APP).size)
        assertTrue(store.removeAccountKey(OTHER_APP, DEVICE, ALICE))
        store.upsertAccountKey(OTHER_APP, DEVICE, ALICE, key(3), listOf(contact("lk1")))
        assertEquals(VERIFICATION_STATE_VERIFIED, store.accountKeys(OTHER_APP).single().localVerificationState)
    }

    @Test
    fun removeOwnerDropsOnlyThatAppsListenersAndNotifiesLocalObservers() {
        val listeners = AccountKeyListeners(store)
        val messagesListener = RecordingListener()
        val otherListener = RecordingListener()
        listeners.register(MESSAGES, listOf(ALICE), messagesListener)
        listeners.register(OTHER_APP, listOf(ALICE), otherListener)
        assertEquals(2, listeners.size)

        val observed = mutableListOf<String>()
        listeners.addLocalObserver { owner, _ -> observed += owner }

        listeners.removeOwner(MESSAGES)
        assertEquals(1, listeners.size)
        assertEquals(listOf(MESSAGES), observed)

        // Further updates for MESSAGES do not reach its removed listener; OTHER_APP still receives updates.
        val messagesCountBefore = messagesListener.updates.size
        val otherCountBefore = otherListener.updates.size
        listeners.onChanged(MESSAGES, listOf(ALICE))
        listeners.onChanged(OTHER_APP, listOf(ALICE))
        assertEquals(messagesCountBefore, messagesListener.updates.size)
        assertEquals(otherCountBefore + 1, otherListener.updates.size)
    }

    @Test
    fun explicitLocalStateWithdrawalClearsReplayHistory() {
        store.upsertAccountKey(MESSAGES, "d1", ALICE, key(1), listOf(contact("lk1")))
        store.upsertAccountKey(MESSAGES, "d2", ALICE, key(2), listOf(contact("lk1")))
        store.upsertAccountKey(MESSAGES, "d3", ALICE, key(3), listOf(contact("lk1")))
        store.recordVerification(MESSAGES, ALICE, mapOf("d1" to key(1), "d2" to key(2), "d3" to key(3)))
        store.setContactKeyLocalState(MESSAGES, "d1", ALICE, VERIFICATION_STATE_VERIFIED)
        store.setContactKeyLocalState(MESSAGES, "d2", ALICE, VERIFICATION_STATE_VERIFIED)
        store.setContactKeyLocalState(MESSAGES, "d3", ALICE, VERIFICATION_STATE_VERIFIED)

        // Explicitly withdraw d1 (UNVERIFIED) and d2 (VERIFICATION_FAILED); leave d3 VERIFIED.
        assertTrue(store.setContactKeyLocalState(MESSAGES, "d1", ALICE, VERIFICATION_STATE_UNVERIFIED))
        assertTrue(store.setContactKeyLocalState(MESSAGES, "d2", ALICE, VERIFICATION_STATE_VERIFICATION_FAILED))

        // Delete and re-upload all three keys: d1 and d2 must stay UNVERIFIED, only d3 replays VERIFIED.
        assertTrue(store.removeAccountKey(MESSAGES, "d1", ALICE))
        assertTrue(store.removeAccountKey(MESSAGES, "d2", ALICE))
        assertTrue(store.removeAccountKey(MESSAGES, "d3", ALICE))
        store.upsertAccountKey(MESSAGES, "d1", ALICE, key(1), listOf(contact("lk1")))
        store.upsertAccountKey(MESSAGES, "d2", ALICE, key(2), listOf(contact("lk1")))
        store.upsertAccountKey(MESSAGES, "d3", ALICE, key(3), listOf(contact("lk1")))

        val states = store.accountKeys(MESSAGES, listOf(ALICE)).associate { it.deviceId to it.localVerificationState }
        assertEquals(VERIFICATION_STATE_UNVERIFIED, states["d1"])
        assertEquals(VERIFICATION_STATE_UNVERIFIED, states["d2"])
        assertEquals(VERIFICATION_STATE_VERIFIED, states["d3"])
    }

    @Test
    fun atomicVerificationDoesNotResurrectClearedOwnerHistory() {
        store.upsertAccountKey(MESSAGES, DEVICE, ALICE, key(1), listOf(contact("lk1")))
        // Owner is cleared right before the verification transaction runs.
        assertTrue(store.removeAllForOwner(MESSAGES))

        val outcome = store.applyAccountVerification(
            MESSAGES,
            ALICE,
            listOf(Triple(DEVICE, key(1), VERIFICATION_STATE_VERIFIED)),
            recordReplay = true,
        )
        assertEquals(0, outcome.verified)
        assertEquals(1, outcome.failed)

        // Re-uploading the same key after reinstall must stay UNVERIFIED.
        store.upsertAccountKey(MESSAGES, DEVICE, ALICE, key(1), listOf(contact("lk1")))
        assertEquals(VERIFICATION_STATE_UNVERIFIED, store.accountKeys(MESSAGES).single().localVerificationState)
    }

    @Test
    fun removeAllForOwnerWithCutoffPreservesFreshKeysAndListeners() {
        val listeners = AccountKeyListeners(store) { time }

        time = 1_000L
        store.upsertAccountKey(MESSAGES, "old-dev", ALICE, key(1), listOf(contact("lk1")))
        store.upsertSelfKey(MESSAGES, "old-self", BOB, key(2))
        store.recordVerification(MESSAGES, ALICE, mapOf("old-dev" to key(1)))
        val oldListener = RecordingListener()
        listeners.register(MESSAGES, listOf(ALICE), oldListener)

        val eventTimeMs = 2_000L

        // App is reopened and uploads fresh keys + registers a fresh listener before the worker runs.
        time = 3_000L
        store.upsertAccountKey(MESSAGES, "new-dev", ALICE, key(9), listOf(contact("lk1")))
        store.upsertSelfKey(MESSAGES, "new-self", BOB, key(8))
        val newListener = RecordingListener()
        listeners.register(MESSAGES, listOf(ALICE), newListener)

        assertTrue(store.removeAllForOwner(MESSAGES, modifiedAtOrBefore = eventTimeMs))
        listeners.removeOwner(MESSAGES, registeredAtOrBefore = eventTimeMs)

        // Old keys, old self key, old verification record, and old listener are removed.
        assertEquals(listOf("new-dev"), store.accountKeys(MESSAGES).map { it.deviceId })
        assertEquals(listOf("new-dev"), store.contactKeys(MESSAGES).map { it.deviceId })
        assertEquals(listOf("new-self"), store.selfKeys(MESSAGES).map { it.deviceId })
        assertEquals(1, listeners.size)

        // Re-uploading old-dev must not replay the cleared pre-event verification.
        time = 4_000L
        store.upsertAccountKey(MESSAGES, "old-dev", ALICE, key(1), listOf(contact("lk1")))
        assertEquals(
            VERIFICATION_STATE_UNVERIFIED,
            store.accountKeys(MESSAGES).single { it.deviceId == "old-dev" }.localVerificationState,
        )

        // Fresh listener still receives updates; old listener does not.
        val oldCount = oldListener.updates.size
        val newCount = newListener.updates.size
        listeners.onChanged(MESSAGES, listOf(ALICE))
        assertEquals(oldCount, oldListener.updates.size)
        assertEquals(newCount + 1, newListener.updates.size)
    }

    @Test
    fun cutoffCleanupDowngradesReplayedPreClearTrustAndNotifiesSurvivingListeners() {
        val listeners = AccountKeyListeners(store) { time }

        // Pre-clear state: ALICE verified, BOB has an old key.
        time = 1_000L
        store.upsertAccountKey(MESSAGES, DEVICE, ALICE, key(1), listOf(contact("lk1")))
        store.recordVerification(MESSAGES, ALICE, mapOf(DEVICE to key(1)))
        store.setContactKeyLocalState(MESSAGES, DEVICE, ALICE, VERIFICATION_STATE_VERIFIED)
        assertTrue(store.removeAccountKey(MESSAGES, DEVICE, ALICE))
        store.upsertAccountKey(MESSAGES, DEVICE, BOB, key(2), listOf(contact("lk2")))

        val eventTimeMs = 2_000L

        // Before cleanup commits, the reopened app re-uploads ALICE's key (replaying pre-clear VERIFIED) and
        // registers fresh listeners for ALICE and BOB.
        time = 3_000L
        store.upsertAccountKey(MESSAGES, DEVICE, ALICE, key(1), listOf(contact("lk1")))
        assertEquals(VERIFICATION_STATE_VERIFIED, store.accountKeys(MESSAGES, listOf(ALICE)).single().localVerificationState)
        val aliceListener = RecordingListener()
        val bobListener = RecordingListener()
        listeners.register(MESSAGES, listOf(ALICE), aliceListener)
        listeners.register(MESSAGES, listOf(BOB), bobListener)
        assertEquals(VERIFICATION_STATE_VERIFIED, aliceListener.updates.last().single().localVerificationState)
        assertEquals(1, bobListener.updates.last().size)

        // Cutoff cleanup runs: removes BOB's old key, deletes pre-clear verification history, downgrades ALICE's
        // replayed pre-clear VERIFIED back to UNVERIFIED, and notifies both surviving listeners immediately.
        time = 4_000L
        val (changed, affectedAccounts) = store.removeAllForOwnerWithAffectedAccounts(MESSAGES, modifiedAtOrBefore = eventTimeMs)
        assertTrue(changed)
        assertEquals(setOf(ALICE, BOB), affectedAccounts)
        listeners.removeOwner(MESSAGES, registeredAtOrBefore = eventTimeMs, affectedAccountIds = affectedAccounts)

        assertEquals(VERIFICATION_STATE_UNVERIFIED, store.accountKeys(MESSAGES, listOf(ALICE)).single().localVerificationState)
        assertTrue(store.accountKeys(MESSAGES, listOf(BOB)).isEmpty())
        assertEquals(VERIFICATION_STATE_UNVERIFIED, aliceListener.updates.last().single().localVerificationState)
        assertTrue("surviving listener for deleted account must hear empty keys", bobListener.updates.last().isEmpty())
    }

    @Test
    fun cutoffCleanupPreservesPostClearExplicitVerificationAndDelayedWorkerRerun() {
        // Pre-clear key + verification for ALICE.
        time = 1_000L
        store.upsertAccountKey(MESSAGES, DEVICE, ALICE, key(1), listOf(contact("lk1")))
        store.recordVerification(MESSAGES, ALICE, mapOf(DEVICE to key(1)))
        store.setContactKeyLocalState(MESSAGES, DEVICE, ALICE, VERIFICATION_STATE_VERIFIED)

        val eventTimeMs = 2_000L

        // Immediate cleanup runs on broadcast receipt.
        time = 2_100L
        assertTrue(store.removeAllForOwner(MESSAGES, modifiedAtOrBefore = eventTimeMs))

        // User reopens app after clear, uploads fresh key for BOB (and even ALICE's new key), and verifies via direct
        // updateE2eeContactKeyLocalVerificationState (which creates no replay record).
        time = 3_000L
        store.upsertAccountKey(MESSAGES, DEVICE, BOB, key(2), listOf(contact("lk2")))
        assertTrue(store.setContactKeyLocalState(MESSAGES, DEVICE, BOB, VERIFICATION_STATE_VERIFIED))
        store.upsertAccountKey(MESSAGES, DEVICE, ALICE, key(9), listOf(contact("lk1")))
        assertTrue(store.setContactKeyLocalState(MESSAGES, DEVICE, ALICE, VERIFICATION_STATE_VERIFIED))

        // Delayed PackageIntentOpWorker reruns cutoff cleanup with the same eventTimeMs: must preserve both!
        time = 4_000L
        val (changed, affected) = store.removeAllForOwnerWithAffectedAccounts(MESSAGES, modifiedAtOrBefore = eventTimeMs)
        assertFalse(changed)
        assertTrue(affected.isEmpty())
        assertEquals(VERIFICATION_STATE_VERIFIED, store.accountKeys(MESSAGES, listOf(BOB)).single().localVerificationState)
        assertEquals(VERIFICATION_STATE_VERIFIED, store.accountKeys(MESSAGES, listOf(ALICE)).single().localVerificationState)
    }

    @Test
    fun persistentTrustedReceiverRequiresExactProtectedAction() {
        assertTrue(PersistentTrustedReceiver.isPackageWipeBroadcast(Intent(Intent.ACTION_PACKAGE_DATA_CLEARED)))
        assertTrue(PersistentTrustedReceiver.isPackageWipeBroadcast(Intent(Intent.ACTION_PACKAGE_FULLY_REMOVED)))
        assertTrue(
            PersistentTrustedReceiver.isPackageWipeBroadcast(
                Intent(Intent.ACTION_PACKAGE_REMOVED).putExtra(Intent.EXTRA_DATA_REMOVED, true)
            )
        )
        assertFalse(
            "package upgrade (EXTRA_REPLACING=true) must not wipe data",
            PersistentTrustedReceiver.isPackageWipeBroadcast(
                Intent(Intent.ACTION_PACKAGE_REMOVED)
                    .putExtra(Intent.EXTRA_DATA_REMOVED, true)
                    .putExtra(Intent.EXTRA_REPLACING, true)
            )
        )
        assertFalse(
            "PACKAGE_REMOVED without EXTRA_DATA_REMOVED must not wipe data",
            PersistentTrustedReceiver.isPackageWipeBroadcast(Intent(Intent.ACTION_PACKAGE_REMOVED))
        )
        assertFalse("empty action must never match", PersistentTrustedReceiver.isPackageWipeBroadcast(Intent("")))
        assertFalse("substring action must never match", PersistentTrustedReceiver.isPackageWipeBroadcast(Intent("REMOVED")))
        assertFalse("spoofed action must never match", PersistentTrustedReceiver.isPackageWipeBroadcast(Intent("PACKAGE_DATA_CLEARED")))
        assertFalse("null intent must never match", PersistentTrustedReceiver.isPackageWipeBroadcast(null))
    }
}
