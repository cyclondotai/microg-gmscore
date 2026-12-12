/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.contactkeys

import com.google.android.gms.contactkeys.E2eeContactKeyParcelable.VERIFICATION_STATE_UNVERIFIED
import com.google.android.gms.contactkeys.E2eeContactKeyParcelable.VERIFICATION_STATE_VERIFICATION_FAILED
import com.google.android.gms.contactkeys.E2eeContactKeyParcelable.VERIFICATION_STATE_VERIFIED
import com.google.android.gms.contactkeys.E2eeSelfKeyParcelable
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Scans are built the way they reach the verifier: the contact's phone encodes its self keys, this phone decodes the
 * code. Bob is the contact (lookup key lk-bob); Alice is the phone's owner.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class ContactKeyVerifierTest {
    private var time = 1_000L
    private val database = memoryDatabase()
    private val store = ContactKeyStore(database) { time }
    private val listeners = AccountKeyListeners(store)
    private val verifier = ContactKeyVerifier(store, listeners)
    private val bob = VerificationTarget.Contact("lk-bob")

    @After
    fun close() = database.close()

    private fun stored(device: String, account: String, key: ByteArray, lookupKey: String = "lk-bob", owner: String = MESSAGES) =
        store.upsertAccountKey(owner, device, account, key, listOf(contact(lookupKey)))

    private fun theirKey(device: String, account: String, key: ByteArray, owner: String = MESSAGES) = E2eeSelfKeyParcelable(device, account, owner, 0L, key, 0)

    private fun codeOf(vararg keys: E2eeSelfKeyParcelable) = ContactKeyQrCodec.encode(keys.toList()).flatMap { ContactKeyQrCodec.decode(it.text) }

    private fun state(device: String, account: String = BOB, owner: String = MESSAGES) =
        store.accountKeys(owner, listOf(account)).single { it.deviceId == device }.localVerificationState

    @Test
    fun matchingCodeVerifiesTheContactsKey() {
        stored(DEVICE, BOB, key(1, 2, 3))
        val listener = RecordingListener()
        listeners.register(MESSAGES, listOf(BOB), listener)
        time = 2_000L
        val result = verifier.verify(codeOf(theirKey(DEVICE, BOB, key(1, 2, 3))), bob)
        assertEquals(VerificationResult.Outcome.VERIFIED, result.outcome)
        assertEquals(listOf(AccountVerification(MESSAGES, BOB, verified = 1, failed = 0)), result.accounts)
        assertEquals(VERIFICATION_STATE_VERIFIED, state(DEVICE))
        assertEquals(2_000L, store.accountKeys(MESSAGES, listOf(BOB)).single().timeUpdated)
        assertEquals(2, listener.updates.size) // on registering, then the verification
        assertEquals(VERIFICATION_STATE_VERIFIED, listener.updates.last().single().localVerificationState)
    }

    @Test
    fun aChangedKeyFailsVerification() {
        stored(DEVICE, BOB, key(1, 2, 3))
        val result = verifier.verify(codeOf(theirKey(DEVICE, BOB, key(9))), bob)
        assertEquals(VerificationResult.Outcome.FAILED, result.outcome)
        assertEquals(VERIFICATION_STATE_VERIFICATION_FAILED, state(DEVICE))
    }

    @Test
    fun everyDeviceOfTheAccountCounts() {
        stored("d1", BOB, key(1))
        stored("d2", BOB, key(2))
        stored("d3", BOB, key(3), lookupKey = "lk-other") // the same account under another contact entry
        val result = verifier.verify(codeOf(theirKey("d1", BOB, key(1)), theirKey("d3", BOB, key(3))), bob)
        assertEquals(VerificationResult.Outcome.PARTIAL, result.outcome)
        assertEquals(2, result.verified)
        assertEquals(1, result.failed)
        assertEquals(VERIFICATION_STATE_VERIFIED, state("d1"))
        assertEquals(VERIFICATION_STATE_VERIFICATION_FAILED, state("d2"))
        assertEquals(VERIFICATION_STATE_VERIFIED, state("d3"))
    }

    @Test
    fun aDeviceMatchesByDeviceAndKey() {
        stored("d1", BOB, key(1))
        verifier.verify(codeOf(theirKey("d2", BOB, key(1))), bob) // the right key on another device
        assertEquals(VERIFICATION_STATE_VERIFICATION_FAILED, state("d1"))
    }

    @Test
    fun emptyDeviceIdsMatch() {
        stored("", BOB, key(4))
        assertEquals(VerificationResult.Outcome.VERIFIED, verifier.verify(codeOf(theirKey("", BOB, key(4))), bob).outcome)
        assertEquals(VERIFICATION_STATE_VERIFIED, state(""))
    }

    @Test
    fun keysOfOtherContactsAreIgnored() {
        stored(DEVICE, BOB, key(1))
        stored(DEVICE, "+15550100003", key(3), lookupKey = "lk-carol")
        val result = verifier.verify(codeOf(theirKey(DEVICE, "+15550100003", key(3))), bob)
        assertEquals(VerificationResult.Outcome.NO_MATCHING_KEYS, result.outcome)
        assertEquals(1, result.ignored)
        assertEquals(VERIFICATION_STATE_UNVERIFIED, state(DEVICE, "+15550100003"))
        assertEquals(VERIFICATION_STATE_UNVERIFIED, state(DEVICE))
    }

    @Test
    fun anAccountTargetVerifiesThatAppsAccountOnly() {
        stored(DEVICE, BOB, key(1))
        stored(DEVICE, BOB, key(1), owner = OTHER_APP)
        val result = verifier.verify(
            codeOf(theirKey(DEVICE, BOB, key(1)), theirKey(DEVICE, BOB, key(1), owner = OTHER_APP)),
            VerificationTarget.Account(MESSAGES, BOB),
        )
        assertEquals(1, result.verified)
        assertEquals(1, result.ignored)
        assertEquals(VERIFICATION_STATE_VERIFIED, state(DEVICE))
        assertEquals(VERIFICATION_STATE_UNVERIFIED, state(DEVICE, owner = OTHER_APP))
    }

    @Test
    fun withoutATargetTheMatchingContactIsVerified() {
        stored(DEVICE, BOB, key(1))
        stored("mail", "bob@example.org", key(2), owner = OTHER_APP)
        val result = verifier.verify(
            codeOf(theirKey(DEVICE, BOB, key(1)), theirKey("mail", "bob@example.org", key(2), owner = OTHER_APP)),
            VerificationTarget.Unknown,
        )
        assertEquals(bob, result.target)
        assertEquals(2, result.verified)
        assertEquals(VERIFICATION_STATE_VERIFIED, state("mail", "bob@example.org", OTHER_APP))
    }

    @Test
    fun withoutATargetTheOneMatchingAccountIsVerified() {
        store.upsertAccountKey(MESSAGES, DEVICE, BOB, key(1), emptyList())
        val result = verifier.verify(codeOf(theirKey(DEVICE, BOB, key(1))), VerificationTarget.Unknown)
        assertEquals(VerificationTarget.Account(MESSAGES, BOB), result.target)
        assertEquals(1, result.verified)
    }

    @Test
    fun withoutATargetUnrelatedContactsVerifyNothing() {
        stored(DEVICE, BOB, key(1))
        stored(DEVICE, "+15550100003", key(3), lookupKey = "lk-carol")
        val result = verifier.verify(codeOf(theirKey(DEVICE, BOB, key(1)), theirKey(DEVICE, "+15550100003", key(3))), VerificationTarget.Unknown)
        assertNull(result.target)
        assertEquals(VerificationResult.Outcome.NO_MATCHING_KEYS, result.outcome)
        assertEquals(2, result.ignored)
        assertEquals(VERIFICATION_STATE_UNVERIFIED, state(DEVICE))
    }

    @Test
    fun remoteStatesAndSelfKeysStayAsTheyAre() {
        stored(DEVICE, BOB, key(1))
        store.setContactKeyRemoteState(MESSAGES, DEVICE, BOB, VERIFICATION_STATE_VERIFIED)
        store.upsertSelfKey(MESSAGES, DEVICE, ALICE, key(7))
        val selfBefore = store.selfKeys(null)
        verifier.verify(codeOf(theirKey(DEVICE, BOB, key(2))), bob)
        val after = store.accountKeys(MESSAGES, listOf(BOB)).single()
        assertEquals(VERIFICATION_STATE_VERIFICATION_FAILED, after.localVerificationState)
        assertEquals(VERIFICATION_STATE_VERIFIED, after.remoteVerificationState)
        assertEquals(selfBefore, store.selfKeys(null))
    }

    @Test
    fun scansThatMatchNothingLeaveTheDatabaseAlone() {
        stored(DEVICE, BOB, key(1))
        store.setContactKeyLocalState(MESSAGES, DEVICE, BOB, VERIFICATION_STATE_VERIFIED)
        val before = store.accountKeys(null)
        val listener = RecordingListener()
        listeners.register(MESSAGES, listOf(BOB), listener)
        val strangers = listOf(ScannedAccount(Digest.of("x"), Digest.of("y"), setOf(ScannedKey(Digest.of("z"), Digest.of(key(1))))))
        for (scan in listOf(emptyList(), strangers, ContactKeyQrCodec.decodePayload(byteArrayOf(1, 1, 1, 1)))) {
            assertEquals(VerificationResult.Outcome.NO_MATCHING_KEYS, verifier.verify(scan, bob).outcome)
            assertEquals(VerificationResult.Outcome.NO_MATCHING_KEYS, verifier.verify(scan, VerificationTarget.Unknown).outcome)
        }
        assertEquals(before, store.accountKeys(null))
        assertEquals(1, listener.updates.size) // the registration only
    }

    @Test
    fun codesOfSeveralPagesCountTogether() {
        val theirs = (1..12).map { theirKey("d$it", BOB, key(it)) }
        theirs.forEach { stored(it.deviceId, BOB, it.keyValue) }
        val pages = ContactKeyQrCodec.encode(theirs)
        assertEquals(2, pages.size)
        val first = ContactKeyQrCodec.decode(pages[0].text)
        assertEquals(VerificationResult.Outcome.PARTIAL, verifier.verify(first, bob).outcome)
        val both = verifier.verify(first + ContactKeyQrCodec.decode(pages[1].text), bob)
        assertEquals(VerificationResult.Outcome.VERIFIED, both.outcome)
        assertEquals(12, both.verified)
        assertEquals(listOf(AccountVerification(MESSAGES, BOB, 12, 0)), both.accounts)
    }

    @Test
    fun listenersHearOnlyOfChanges() {
        stored(DEVICE, BOB, key(1))
        val listener = RecordingListener()
        listeners.register(MESSAGES, listOf(BOB), listener)
        val code = codeOf(theirKey(DEVICE, BOB, key(1)))
        verifier.verify(code, bob)
        verifier.verify(code, bob)
        assertEquals(2, listener.updates.size)
    }

    @Test
    fun comparisonCodesMatchOnBothPhones() {
        // This phone (Alice): her own keys, and Bob's keys as Messages stored them.
        store.upsertSelfKey(MESSAGES, DEVICE, ALICE, key(10, 11))
        stored(DEVICE, BOB, key(20, 21))
        val comparison = verifier.comparisons(bob).single()
        assertEquals(MESSAGES, comparison.ownerPackageName)
        assertEquals(ALICE, comparison.ownAccountId)
        assertEquals(BOB, comparison.accountId)
        // Bob's phone: the same keys the other way round.
        val bobsCode = ContactKeyNumbers.compute(listOf(ComparedKey(MESSAGES, DEVICE, BOB, key(20, 21))), listOf(ComparedKey(MESSAGES, DEVICE, ALICE, key(10, 11))))
        assertEquals(bobsCode, comparison.code)
        assertEquals(ContactKeyNumbers.DIGITS, comparison.code!!.length)
    }

    @Test
    fun confirmedDigitsVerifyTheComparedKeys() {
        store.upsertSelfKey(MESSAGES, DEVICE, ALICE, key(10, 11))
        stored(DEVICE, BOB, key(20, 21))
        stored("d2", BOB, key(22))
        val result = verifier.markVerified(verifier.comparisons(bob).single())
        assertEquals(VerificationResult.Outcome.VERIFIED, result.outcome)
        assertEquals(VERIFICATION_STATE_VERIFIED, state(DEVICE))
        assertEquals(VERIFICATION_STATE_VERIFIED, state("d2"))
    }

    @Test
    fun comparisonsPerOwnAccountAndWithoutOwnKeys() {
        store.upsertSelfKey(MESSAGES, DEVICE, ALICE, key(10))
        store.upsertSelfKey(MESSAGES, DEVICE, "+15550100009", key(11))
        stored(DEVICE, BOB, key(20))
        stored("mail", "bob@example.org", key(30), owner = OTHER_APP)
        val comparisons = verifier.comparisons(bob)
        assertEquals(3, comparisons.size)
        assertEquals(setOf(ALICE, "+15550100009"), comparisons.filter { it.ownerPackageName == MESSAGES }.map { it.ownAccountId }.toSet())
        val other = comparisons.single { it.ownerPackageName == OTHER_APP }
        assertNull(other.code)
        assertNull(other.ownAccountId)
        assertTrue(verifier.comparisons(VerificationTarget.Unknown).isEmpty())
    }

    @Test
    fun conditionalStateUpdateRejectsRotatedKeyBytes() {
        stored(DEVICE, BOB, key(1))
        // Rotate key to key(2), resetting state to UNVERIFIED.
        stored(DEVICE, BOB, key(2))
        val result = store.setContactKeyLocalStateIfKeyMatches(MESSAGES, DEVICE, BOB, key(1), VERIFICATION_STATE_VERIFIED)
        assertEquals(ContactKeyStore.LocalStateUpdate.KEY_MISMATCH, result)
        assertEquals("rotated key must never inherit VERIFIED from old key bytes", VERIFICATION_STATE_UNVERIFIED, state(DEVICE))
        // Matching key bytes succeed.
        val ok = store.setContactKeyLocalStateIfKeyMatches(MESSAGES, DEVICE, BOB, key(2), VERIFICATION_STATE_VERIFIED)
        assertEquals(ContactKeyStore.LocalStateUpdate.UPDATED, ok)
        assertEquals(VERIFICATION_STATE_VERIFIED, state(DEVICE))
    }

    @Test
    fun partialMultiPageVerifyDoesNotFailUnlistedKeys() {
        val theirs = (1..12).map { theirKey("d$it", BOB, key(it)) }
        theirs.forEach { stored(it.deviceId, BOB, it.keyValue) }
        val pages = ContactKeyQrCodec.encode(theirs)
        val first = ContactKeyQrCodec.decode(pages[0].text)
        val partial = verifier.verify(first, bob, failUnlisted = false)
        assertEquals(10, partial.verified)
        assertEquals(0, partial.failed)
        assertEquals(VERIFICATION_STATE_VERIFIED, state("d1"))
        assertEquals("page 2 keys stay UNVERIFIED until all pages arrive", VERIFICATION_STATE_UNVERIFIED, state("d11"))
        assertEquals(VERIFICATION_STATE_UNVERIFIED, state("d12"))
    }

    @Test
    fun verifiedKeyReplaysAfterDeleteAndReupload() {
        stored(DEVICE, BOB, key(1, 2, 3))
        assertEquals(VerificationResult.Outcome.VERIFIED, verifier.verify(codeOf(theirKey(DEVICE, BOB, key(1, 2, 3))), bob).outcome)
        assertEquals(VERIFICATION_STATE_VERIFIED, state(DEVICE))

        assertTrue(store.removeAccountKey(MESSAGES, DEVICE, BOB))
        stored(DEVICE, BOB, key(1, 2, 3))
        assertEquals(VERIFICATION_STATE_VERIFIED, state(DEVICE))
    }

    @Test
    fun reVerificationReplacesPreviousVerificationRecord() {
        stored(DEVICE, BOB, key(1))
        assertEquals(VerificationResult.Outcome.VERIFIED, verifier.verify(codeOf(theirKey(DEVICE, BOB, key(1))), bob).outcome)

        // Key rotates to key(2): unverified until user verifies key(2).
        stored(DEVICE, BOB, key(2))
        assertEquals(VERIFICATION_STATE_UNVERIFIED, state(DEVICE))
        assertEquals(VerificationResult.Outcome.VERIFIED, verifier.verify(codeOf(theirKey(DEVICE, BOB, key(2))), bob).outcome)

        // Old key(1) must no longer replay VERIFIED now that key(2) replaced it.
        stored(DEVICE, BOB, key(1))
        assertEquals(VERIFICATION_STATE_UNVERIFIED, state(DEVICE))

        // Re-uploading key(2) replays VERIFIED.
        stored(DEVICE, BOB, key(2))
        assertEquals(VERIFICATION_STATE_VERIFIED, state(DEVICE))
    }

    @Test
    fun failedCompleteScanClearsPriorVerificationRecord() {
        stored(DEVICE, BOB, key(1))
        assertEquals(VerificationResult.Outcome.VERIFIED, verifier.verify(codeOf(theirKey(DEVICE, BOB, key(1))), bob).outcome)

        // A fresh complete scan shows a different key on Bob's phone -> FAILED and clears old replay record.
        assertEquals(VerificationResult.Outcome.FAILED, verifier.verify(codeOf(theirKey(DEVICE, BOB, key(9))), bob).outcome)
        assertTrue(store.removeAccountKey(MESSAGES, DEVICE, BOB))
        stored(DEVICE, BOB, key(1))
        assertEquals(VERIFICATION_STATE_UNVERIFIED, state(DEVICE))
    }

    @Test
    fun confirmedDigitsRecordVerificationForReplay() {
        store.upsertSelfKey(MESSAGES, DEVICE, ALICE, key(10, 11))
        stored(DEVICE, BOB, key(20, 21))
        assertEquals(VerificationResult.Outcome.VERIFIED, verifier.markVerified(verifier.comparisons(bob).single()).outcome)

        assertTrue(store.removeAccountKey(MESSAGES, DEVICE, BOB))
        stored(DEVICE, BOB, key(20, 21))
        assertEquals(VERIFICATION_STATE_VERIFIED, state(DEVICE))
    }

    @Test
    fun partialMultiPageScanDoesNotErasePriorVerificationRecord() {
        val theirs = (1..12).map { theirKey("d$it", BOB, key(it)) }
        theirs.forEach { stored(it.deviceId, BOB, it.keyValue) }
        val pages = ContactKeyQrCodec.encode(theirs)
        val first = ContactKeyQrCodec.decode(pages[0].text)
        val second = ContactKeyQrCodec.decode(pages[1].text)
        // Complete verification records all 12 devices.
        assertEquals(VerificationResult.Outcome.VERIFIED, verifier.verify(first + second, bob).outcome)

        // Starting a fresh multi-page scan (page 1 only, failUnlisted = false) must not drop page 2's recorded keys.
        verifier.verify(first, bob, failUnlisted = false)
        assertTrue(store.removeAccountKey(MESSAGES, "d12", BOB))
        stored("d12", BOB, key(12))
        assertEquals(VERIFICATION_STATE_VERIFIED, state("d12"))
    }
}
