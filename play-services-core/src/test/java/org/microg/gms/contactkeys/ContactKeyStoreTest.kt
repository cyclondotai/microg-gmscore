/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.contactkeys

import com.google.android.gms.contactkeys.E2eeAccountKeyInfo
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
}
