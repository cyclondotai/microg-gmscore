/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.contactkeys

import com.google.android.gms.contactkeys.E2eeAccountContactKeyParcelable
import com.google.android.gms.contactkeys.E2eeSelfKeyParcelable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Expected codes come from an independent implementation of Key Verifier's comparison code. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class ContactKeyNumbersTest {
    private val identityA = byteArrayOf(5) + ByteArray(32) { (it + 1).toByte() }
    private val identityB = byteArrayOf(5) + ByteArray(32) { (it + 101).toByte() }
    private val mls1 = ByteArray(56) { (200 + it).toByte() } + byteArrayOf(0, 1, 2)
    private val mls2 = ByteArray(40) { 7 }
    private val mls3 = byteArrayOf(9, 8, 7, 6, 5)

    private fun compared(device: String, account: String, key: ByteArray, owner: String = MESSAGES) = ComparedKey(owner, device, account, key)

    @Test
    fun codeOfSeveralKeys() {
        val code = ContactKeyNumbers.compute(
            listOf(compared("d1", ALICE, mls1), compared("d2", ALICE, mls2)),
            listOf(compared("x", BOB, mls3)),
        )
        assertEquals("225923387861411042636118976727780219392388375104552693836227", code)
    }

    @Test
    fun bothPhonesComputeTheSameCode() {
        val mine = ContactKeyNumbers.compute(listOf(compared("d1", ALICE, mls1), compared("d2", ALICE, mls2)), listOf(compared("x", BOB, mls3)))
        val theirs = ContactKeyNumbers.compute(listOf(compared("x", BOB, mls3)), listOf(compared("d2", ALICE, mls2), compared("d1", ALICE, mls1)))
        assertEquals(mine, theirs)
    }

    @Test
    fun singleIdentityKeysUseTheirFingerprints() {
        val mine = ContactKeyNumbers.compute(listOf(compared(DEVICE, ALICE, identityA)), listOf(compared(DEVICE, BOB, identityB)))
        val theirs = ContactKeyNumbers.compute(listOf(compared(DEVICE, BOB, identityB)), listOf(compared(DEVICE, ALICE, identityA)))
        assertEquals("312250071913611519314199099036563115385616710771071475858483", mine)
        assertEquals(mine, theirs)
        assertEquals("312250071913611519314199099036", mine!!.take(30)) // Alice's fingerprint sorts first
    }

    @Test
    fun aDifferentKeyGivesADifferentCode() {
        val code = ContactKeyNumbers.compute(listOf(compared("d1", ALICE, mls1)), listOf(compared("x", BOB, mls3)))
        val changed = ContactKeyNumbers.compute(listOf(compared("d1", ALICE, mls1)), listOf(compared("x", BOB, mls2)))
        assertEquals(ContactKeyNumbers.DIGITS, code!!.length)
        assertFalse(code == changed)
    }

    @Test
    fun noCodeWithoutKeysOnBothSides() {
        assertNull(ContactKeyNumbers.compute(emptyList(), listOf(compared("x", BOB, mls3))))
        assertNull(ContactKeyNumbers.compute(listOf(compared("x", BOB, mls3)), emptyList()))
    }

    @Test
    fun noIdentityCodeForAccountsLongerThan255Bytes() {
        assertNull(ContactKeyNumbers.compute(listOf(compared(DEVICE, "a".repeat(256), identityA)), listOf(compared(DEVICE, BOB, identityB))))
    }

    @Test
    fun identityKeys() {
        assertTrue(ContactKeyNumbers.isIdentityKey(identityA))
        assertFalse(ContactKeyNumbers.isIdentityKey(identityA.copyOf(32)))
        assertFalse(ContactKeyNumbers.isIdentityKey(byteArrayOf(6) + identityA.copyOfRange(1, 33)))
        assertFalse(ContactKeyNumbers.isIdentityKey(mls1))
    }

    @Test
    fun messagesComparesItsIdentityKeysWhenTheContactHasOnlyThose() {
        val own = listOf(self(identityA), self(mls1))
        val identityOnly = listOf(contactKey(identityB))
        assertEquals(listOf(own[0]), ContactKeyNumbers.selectSelfKeys(MESSAGES, own, identityOnly))
        assertEquals(listOf(own[0]), ContactKeyNumbers.selectSelfKeys(MESSAGES, own, emptyList()))
        assertEquals(own, ContactKeyNumbers.selectSelfKeys(MESSAGES, own, listOf(contactKey(identityB), contactKey(mls2))))
        assertEquals(listOf(own[1]), ContactKeyNumbers.selectSelfKeys(MESSAGES, listOf(own[1]), identityOnly))
        assertEquals(own, ContactKeyNumbers.selectSelfKeys(OTHER_APP, own, identityOnly))
    }

    @Test
    fun codesAreReadInGroupsOfFive() {
        assertEquals("22592 33878 61411 04263 61189 76727 78021 93923 88375 10455 26938 36227",
            ContactKeyNumbers.format("225923387861411042636118976727780219392388375104552693836227"))
    }

    @Test
    fun keysSortDescendingBySignedBytes() {
        val sorted = listOf(byteArrayOf(1, 2), byteArrayOf(-1), byteArrayOf(127), byteArrayOf(1, 2, 0), byteArrayOf(1)).sortedWith(ContactKeyNumbers.DESCENDING)
        assertEquals(listOf(listOf<Byte>(127), listOf<Byte>(1), listOf<Byte>(1, 2), listOf<Byte>(1, 2, 0), listOf<Byte>(-1)), sorted.map { it.toList() })
    }

    private fun self(key: ByteArray) = E2eeSelfKeyParcelable(DEVICE, ALICE, MESSAGES, 0L, key, 0)
    private fun contactKey(key: ByteArray) = E2eeAccountContactKeyParcelable(DEVICE, BOB, MESSAGES, 0L, key, 0, 0, emptyList())
}
