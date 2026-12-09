/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.contactkeys

import android.os.Parcel
import com.google.android.gms.common.internal.safeparcel.SafeParcelReader
import com.google.android.gms.common.internal.safeparcel.SafeParcelableSerializer
import com.google.android.gms.contactkeys.E2eeAccountContactKeyParcelable
import com.google.android.gms.contactkeys.E2eeAccountKeyInfo
import com.google.android.gms.contactkeys.E2eeContactKeyParcelable
import com.google.android.gms.contactkeys.E2eeSelfKeyListParcelable
import com.google.android.gms.contactkeys.E2eeSelfKeyParcelable
import com.google.android.gms.contactkeys.ContactInfoParcelable
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class ContactKeyParcelTest {
    private val contactKey = E2eeContactKeyParcelable("lk1", DEVICE, ALICE, MESSAGES, 1234L, key(1, 2, 3), 2, 1, "Alice", ALICE, "a@example.org")
    private val selfKey = E2eeSelfKeyParcelable(DEVICE, ALICE, MESSAGES, 99L, key(9, 8), 2)
    private val accountKey = E2eeAccountContactKeyParcelable(DEVICE, ALICE, MESSAGES, 55L, key(4, 5), 2, 0, listOf(contact("lk1"), contact("lk2", null, ALICE)))

    @Test
    fun contactInfoRoundTripsWithNullDetails() {
        val info = ContactInfoParcelable("lk", null, "+1555", null)
        assertEquals(info, roundTrip(info, ContactInfoParcelable.CREATOR))
        assertEquals(listOf(1, 3), wireFieldIds(info))
        assertEquals(listOf(1, 2, 3, 4), wireFieldIds(ContactInfoParcelable("lk", "n", "p", "e")))
    }

    @Test
    fun contactKeyRoundTripsWithElevenFields() {
        val read = roundTrip(contactKey, E2eeContactKeyParcelable.CREATOR)
        assertEquals(contactKey, read)
        assertArrayEquals(key(1, 2, 3), read.keyValue)
        assertEquals((1..11).toList(), wireFieldIds(contactKey))
    }

    @Test
    fun contactKeyTimeIsALongAndKeyIsAByteArrayOnTheWire() {
        val parcel = Parcel.obtain()
        try {
            contactKey.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            val end = SafeParcelReader.readObjectHeader(parcel)
            while (parcel.dataPosition() < end) {
                val header = SafeParcelReader.readHeader(parcel)
                when (SafeParcelReader.getFieldId(header)) {
                    5 -> assertEquals(1234L, SafeParcelReader.readLong(parcel, header))
                    6 -> assertArrayEquals(key(1, 2, 3), SafeParcelReader.readByteArray(parcel, header))
                    7 -> assertEquals(2, SafeParcelReader.readInt(parcel, header))
                    else -> SafeParcelReader.skip(parcel, header)
                }
            }
        } finally {
            parcel.recycle()
        }
    }

    @Test
    fun selfKeyRoundTripsWithSixFields() {
        assertEquals(selfKey, roundTrip(selfKey, E2eeSelfKeyParcelable.CREATOR))
        assertEquals((1..6).toList(), wireFieldIds(selfKey))
    }

    @Test
    fun accountKeyRoundTripsWithItsContacts() {
        val read = roundTrip(accountKey, E2eeAccountContactKeyParcelable.CREATOR)
        assertEquals(accountKey, read)
        assertEquals(2, read.contactInfos.size)
        assertEquals((1..8).toList(), wireFieldIds(accountKey))
        assertEquals(accountKey, SafeParcelableSerializer.deserializeFromBytes(SafeParcelableSerializer.serializeToBytes(accountKey), E2eeAccountContactKeyParcelable.CREATOR))
    }

    @Test
    fun accountKeyInfoSurvivesTheDataHolderSerialization() {
        val info = E2eeAccountKeyInfo(DEVICE, BOB, key(7), listOf(contact("lk3")))
        assertEquals((1..4).toList(), wireFieldIds(info))
        assertEquals(info, SafeParcelableSerializer.deserializeFromBytes(SafeParcelableSerializer.serializeToBytes(info), E2eeAccountKeyInfo.CREATOR))
    }

    @Test
    fun listsRoundTripAndMissingListsAreEmpty() {
        val selfKeys = E2eeSelfKeyListParcelable(listOf(selfKey, selfKey))
        assertEquals(selfKeys, roundTrip(selfKeys, E2eeSelfKeyListParcelable.CREATOR))
        assertEquals(listOf(1), wireFieldIds(selfKeys))

        assertTrue(roundTrip(E2eeSelfKeyListParcelable(null), E2eeSelfKeyListParcelable.CREATOR).selfKeys.isEmpty())
        assertTrue(E2eeAccountContactKeyParcelable(DEVICE, ALICE, MESSAGES, 0, key(1), 0, 0, null).contactInfos.isEmpty())
    }
}
