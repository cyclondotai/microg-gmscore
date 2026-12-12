/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.contactkeys

import com.google.android.gms.common.data.DataHolder
import com.google.android.gms.contactkeys.E2eeAccountContactKeyParcelable
import com.google.android.gms.contactkeys.E2eeAccountKeyInfo
import com.google.android.gms.contactkeys.E2eeContactKeyParcelable
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class ContactKeyDataHoldersTest {
    private val tables = mutableListOf<DataHolder>()

    @After
    fun closeTables() = tables.forEach { it.close() }

    private fun DataHolder.kept() = also { tables += it }

    private val contactKeys = listOf(
        E2eeContactKeyParcelable("lk1", DEVICE, ALICE, MESSAGES, 10L, key(1, 2), 2, 1, "Alice", ALICE, null),
        E2eeContactKeyParcelable("lk2", DEVICE, BOB, MESSAGES, 20L, key(3), 0, 0, null, null, "bob@example.org"),
    )
    private val accountKeys = listOf(
        E2eeAccountContactKeyParcelable(DEVICE, ALICE, MESSAGES, 10L, key(1, 2), 2, 1, listOf(contact("lk1", "Alice", ALICE), contact("lk9"))),
        E2eeAccountContactKeyParcelable(DEVICE, BOB, MESSAGES, 20L, key(3), 0, 0, emptyList()),
        E2eeAccountContactKeyParcelable("tablet", ALICE, MESSAGES, 30L, key(4), 1, 2, listOf(contact("lk1", "Alice", ALICE))),
    )

    @Test
    fun contactKeyTableHasTheColumnsClientsRead() {
        val holder = ContactKeyDataHolders.contactKeys(contactKeys).kept()
        assertEquals(
            listOf("lookupKey", "deviceId", "accountId", "ownerPackageName", "timeUpdated", "keyValue", "remoteVerificationState",
                "localVerificationState", "displayName", "phoneNumber", "emailAddress"),
            holder.columnNames()
        )
        assertEquals(0, holder.statusCode)
        assertEquals(contactKeys, holder.readContactKeys())
    }

    @Test
    fun versionOneAccountKeysAreSerializedPerRowWithoutTheVersionTwoColumn() {
        val holder = ContactKeyDataHolders.accountKeysV1(accountKeys).kept()
        assertEquals(listOf("accountContactKey"), holder.columnNames())
        assertFalse("isContactInfo" in holder.columnNames())
        assertEquals(accountKeys, holder.readAccountKeys())
    }

    @Test
    fun versionTwoAccountKeysJoinKeyAndContactRows() {
        val holder = ContactKeyDataHolders.accountKeysV2(accountKeys).kept()
        assertEquals(3 + 3, holder.count) // three key rows, three contact rows
        assertEquals("isContactInfo", holder.columnNames().first())
        assertEquals(accountKeys, holder.readAccountKeys())
        // The key without contacts is a key row with a count of 0.
        val bobRow = (0 until holder.count).single { holder.getString("accountId", it, holder.getWindowIndex(it)) == BOB }
        assertEquals(0, holder.getInteger("contactInfosSize", bobRow, holder.getWindowIndex(bobRow)))
        assertEquals(0L, holder.getLong("isContactInfo", bobRow, holder.getWindowIndex(bobRow)))
    }

    @Test
    fun emptyTablesKeepTheirColumns() {
        assertEquals(0, ContactKeyDataHolders.accountKeysV2(emptyList()).kept().count)
        assertEquals("isContactInfo", ContactKeyDataHolders.accountKeysV2(emptyList()).kept().columnNames().first())
        assertEquals(0, ContactKeyDataHolders.contactKeys(emptyList()).kept().count)
    }

    @Test
    fun updateAllInputParses() {
        val infos = listOf(E2eeAccountKeyInfo(DEVICE, ALICE, key(1), listOf(contact("lk1"))), E2eeAccountKeyInfo(DEVICE, BOB, key(2), emptyList()))
        assertEquals(infos, ContactKeyDataHolders.parseAccountKeyInfos(ContactKeyDataHolders.accountKeyInfos(infos).kept()))
    }

    @Test
    fun updateAllInputWithoutTheColumnIsRejected() {
        val wrong = DataHolder.builder(arrayOf("accountKeyInfo")).withRow(hashMapOf<String, Any?>("accountKeyInfo" to null)).build(0).kept()
        assertThrows(IllegalArgumentException::class.java) { ContactKeyDataHolders.parseAccountKeyInfos(wrong) }
    }

    @Test
    fun largeKeySetsSpanMultipleCursorWindowsWithoutLosingData() {
        // 600 keys x 4500 bytes (~2.7 MB) crosses Android's 2 MB CursorWindow boundary across all three table formats.
        val count = 600
        val contactKeys = (0 until count).map { i ->
            val keyBytes = ByteArray(4500) { ((i + it) and 0xFF).toByte() }
            E2eeContactKeyParcelable("lk-$i", DEVICE, "+1555000$i", MESSAGES, 1_000L + i, keyBytes, 0, 1, "User $i", "+1555000$i", "u$i@example.com")
        }
        val accountKeys = (0 until count).map { i ->
            val keyBytes = ByteArray(4500) { ((i + it) and 0xFF).toByte() }
            E2eeAccountContactKeyParcelable(DEVICE, "+1555000$i", MESSAGES, 1_000L + i, keyBytes, 0, 1, listOf(contact("lk-$i", "User $i")))
        }

        val contactHolder = ContactKeyDataHolders.contactKeys(contactKeys).kept()
        assertEquals(count, contactHolder.count)
        assertEquals(contactKeys, contactHolder.readContactKeys())

        val v1Holder = ContactKeyDataHolders.accountKeysV1(accountKeys).kept()
        assertEquals(count, v1Holder.count)
        assertEquals(accountKeys, v1Holder.readAccountKeys())

        val v2Holder = ContactKeyDataHolders.accountKeysV2(accountKeys).kept()
        assertEquals(count * 2, v2Holder.count)
        assertEquals(accountKeys, v2Holder.readAccountKeys())
    }
}
