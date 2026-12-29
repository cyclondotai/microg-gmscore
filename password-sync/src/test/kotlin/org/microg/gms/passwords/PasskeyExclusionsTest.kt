/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.passwords

import org.junit.Assert.*
import org.junit.Test

class PasskeyExclusionsTest {
    private fun credential(rp: String, id: Int, user: Int = 1): SyncedPasskey = SyncedPasskey.decode(
        Proto.field(1, ByteArray(16) { id.toByte() }) + Proto.field(2, byteArrayOf(id.toByte())) +
            Proto.field(3, rp) + Proto.field(4, byteArrayOf(user.toByte())) + Proto.field(12, ByteArray(28)))

    @Test fun aCredentialIdFromAnotherRpCannotBlockOrRevealThatRegistration() {
        val excluded = listOf(byteArrayOf(7))
        assertFalse(PasskeyExclusions.contains("target.invalid", excluded, emptyList()))
        assertFalse(PasskeyExclusions.contains("target.invalid", excluded, listOf(credential("other.invalid", 7))))
        assertFalse(PasskeyExclusions.contains("target.invalid", excluded, listOf(credential("other.invalid", 7), credential("target.invalid", 8))))
    }

    @Test fun aMatchingCredentialAtTheRequestedRpRemainsExcludedRegardlessOfUser() {
        val excluded = listOf(byteArrayOf(7))
        assertTrue(PasskeyExclusions.contains("target.invalid", excluded, listOf(credential("target.invalid", 7))))
        assertTrue(PasskeyExclusions.contains("target.invalid", excluded, listOf(credential("target.invalid", 7, user = 2))))
        assertTrue(PasskeyExclusions.contains("target.invalid", excluded, listOf(credential("other.invalid", 7), credential("target.invalid", 7))))
        assertFalse(PasskeyExclusions.contains("target.invalid", emptyList(), listOf(credential("target.invalid", 7))))
    }

    @Test fun hasVisibleSameUserDetectsActivePasskeyAndIgnoresHiddenOrOtherUsers() {
        val active = credential("target.invalid", 7, user = 1)
        val hidden = SyncedPasskey.decode(
            Proto.field(1, ByteArray(16) { 8 }) + Proto.field(2, byteArrayOf(8)) +
                Proto.field(3, "target.invalid") + Proto.field(4, byteArrayOf(1)) +
                Proto.integer(16, 1) + Proto.field(12, ByteArray(28)),
        )
        assertTrue(PasskeyExclusions.hasVisibleSameUser("target.invalid", byteArrayOf(1), listOf(active)))
        assertFalse(PasskeyExclusions.hasVisibleSameUser("target.invalid", byteArrayOf(1), listOf(hidden)))
        assertFalse(PasskeyExclusions.hasVisibleSameUser("target.invalid", byteArrayOf(2), listOf(active)))
        assertFalse(PasskeyExclusions.hasVisibleSameUser("other.invalid", byteArrayOf(1), listOf(active)))
        // Shadowed old credential plus newer visible replacement still reports an active passkey for the user.
        val newer = SyncedPasskey.decode(
            Proto.field(1, ByteArray(16) { 9 }) + Proto.field(2, byteArrayOf(9)) +
                Proto.field(3, "target.invalid") + Proto.field(4, byteArrayOf(1)) +
                Proto.field(5, byteArrayOf(7)) + Proto.integer(6, 2000) + Proto.field(12, ByteArray(28)),
        )
        assertTrue(PasskeyExclusions.hasVisibleSameUser("target.invalid", byteArrayOf(1), listOf(active, newer)))
    }
}
