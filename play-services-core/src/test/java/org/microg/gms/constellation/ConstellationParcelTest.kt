/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.constellation

import android.os.Bundle
import android.os.Parcel
import android.os.Parcelable
import com.google.android.gms.asterism.SetAsterismConsentRequest
import com.google.android.gms.common.internal.safeparcel.SafeParcelReader
import com.google.android.gms.common.internal.safeparcel.SafeParcelWriter
import com.google.android.gms.constellation.GetIidTokenRequest
import com.google.android.gms.constellation.GetIidTokenResponse
import com.google.android.gms.constellation.IdTokenRequest
import com.google.android.gms.constellation.PhoneNumberVerification
import com.google.android.gms.constellation.SimCapability
import com.google.android.gms.constellation.VerificationCapability
import com.google.android.gms.constellation.VerifyPhoneNumberRequest
import com.google.android.gms.constellation.VerifyPhoneNumberResponse
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** SafeParcelable field numbers and types of the Constellation and Asterism parcels, as Play services 26.45 reads and writes them. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class ConstellationParcelTest {

    /** Writes [value] and returns its fields by number, read with the reader for each field's type. */
    private fun fieldsOf(value: Parcelable, read: (Parcel, Int, Int) -> Any?): Map<Int, Any?> {
        val parcel = Parcel.obtain()
        try {
            value.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            val end = SafeParcelReader.readObjectHeader(parcel)
            val fields = linkedMapOf<Int, Any?>()
            while (parcel.dataPosition() < end) {
                val header = SafeParcelReader.readHeader(parcel)
                val id = SafeParcelReader.getFieldId(header)
                fields[id] = read(parcel, header, id)
            }
            return fields
        } finally {
            parcel.recycle()
        }
    }

    private fun <T> readClientParcel(creator: Parcelable.Creator<T>, write: Parcel.() -> Unit): T {
        val parcel = Parcel.obtain()
        try {
            val start = SafeParcelWriter.writeObjectHeader(parcel)
            parcel.write()
            SafeParcelWriter.finishObjectHeader(parcel, start)
            parcel.setDataPosition(0)
            return creator.createFromParcel(parcel)
        } finally {
            parcel.recycle()
        }
    }

    @Test
    fun iidTokenRequestFields() {
        val request = readClientParcel(GetIidTokenRequest.CREATOR) {
            SafeParcelWriter.write(this, 1, 466216207879L)
            SafeParcelWriter.write(this, 2, true)
        }
        assertEquals(466216207879L, request.projectNumber)
        assertTrue(request.forceRefresh)

        val withoutProject = readClientParcel(GetIidTokenRequest.CREATOR) { SafeParcelWriter.write(this, 2, false) }
        assertNull(withoutProject.projectNumber)
        assertFalse(withoutProject.forceRefresh)

        // A null project number is left out, as Play services' client library does.
        assertEquals(setOf(2), fieldsOf(GetIidTokenRequest(null, false)) { p, h, _ -> SafeParcelReader.skip(p, h) }.keys)
    }

    @Test
    fun iidTokenResponseFields() {
        val fields = fieldsOf(GetIidTokenResponse("fid:token", "fid", byteArrayOf(1, 2, 3), 1_700_000_000_123L)) { p, h, id ->
            when (id) {
                1, 2 -> SafeParcelReader.readString(p, h)
                3 -> SafeParcelReader.readByteArray(p, h)
                4 -> SafeParcelReader.readLong(p, h)
                else -> error("Unexpected field $id")
            }
        }
        assertEquals("fid:token", fields[1])
        assertEquals("fid", fields[2])
        assertArrayEquals(byteArrayOf(1, 2, 3), fields[3] as ByteArray)
        assertEquals(1_700_000_000_123L, fields[4])
    }

    @Test
    fun verifyPhoneNumberRequestAsMessagesWritesIt() {
        val request = readClientParcel(VerifyPhoneNumberRequest.CREATOR) {
            SafeParcelWriter.write(this, 1, "am_profiles", false)
            SafeParcelWriter.write(this, 2, 0L)
            SafeParcelWriter.write(this, 3, IdTokenRequest("cert-hash", "nonce"), 0, false)
            SafeParcelWriter.write(this, 4, Bundle().apply { putString("rcs_read_option", "READ_PROVISIONED") }, false)
            SafeParcelWriter.write(this, 6, true)
            SafeParcelWriter.write(this, 7, 1)
            SafeParcelWriter.writeIntegerList(this, 8, listOf(1, 2), false)
        }
        assertEquals("am_profiles", request.policyId)
        assertEquals(0L, request.unknownLong2)
        assertEquals("cert-hash", request.idTokenRequest?.certificateHash)
        assertEquals("nonce", request.idTokenRequest?.tokenNonce)
        assertEquals("READ_PROVISIONED", request.extras?.getString("rcs_read_option"))
        assertNull(request.imsiRequests)
        assertTrue(request.unknownBoolean6)
        assertEquals(VerifyPhoneNumberRequest.MODE_ONE, request.mode)
        assertEquals(listOf(1, 2), request.phoneNumberSelection)
    }

    @Test
    fun verificationFields() {
        val verification = PhoneNumberVerification("+15555550100", 42L, 0, -1, "id-token", Bundle().apply { putInt("rcs_state", 1) }, 1, -1L)
        val fields = fieldsOf(verification) { p, h, id ->
            when (id) {
                1, 5 -> SafeParcelReader.readString(p, h)
                2, 8 -> SafeParcelReader.readLong(p, h)
                3, 4, 7 -> SafeParcelReader.readInt(p, h)
                6 -> SafeParcelReader.readBundle(p, h, javaClass.classLoader)
                else -> error("Unexpected field $id")
            }
        }
        assertEquals(listOf(1, 2, 3, 4, 5, 6, 7, 8), fields.keys.toList())
        assertEquals("+15555550100", fields[1])
        assertEquals(42L, fields[2])
        assertEquals(-1, fields[4])
        assertEquals("id-token", fields[5])
        assertEquals(1, (fields[6] as Bundle).getInt("rcs_state"))
        assertEquals(PhoneNumberVerification.STATUS_VERIFIED, fields[7])
        assertEquals(-1L, fields[8])

        val response = VerifyPhoneNumberResponse(arrayOf(verification), Bundle.EMPTY)
        val responseFields = fieldsOf(response) { p, h, id ->
            when (id) {
                1 -> SafeParcelReader.readParcelableArray(p, h, PhoneNumberVerification.CREATOR)
                2 -> SafeParcelReader.readBundle(p, h, javaClass.classLoader)
                else -> error("Unexpected field $id")
            }
        }
        @Suppress("UNCHECKED_CAST")
        assertEquals("+15555550100", (responseFields[1] as Array<PhoneNumberVerification>).single().phoneNumber)
    }

    @Test
    fun simCapabilityFields() {
        val capability = SimCapability(0, "hash", 1, "Carrier", listOf(VerificationCapability(9, 1)), "us")
        val fields = fieldsOf(capability) { p, h, id ->
            when (id) {
                1, 3 -> SafeParcelReader.readInt(p, h)
                2, 4, 6 -> SafeParcelReader.readString(p, h)
                5 -> SafeParcelReader.readParcelableList(p, h, VerificationCapability.CREATOR)
                else -> error("Unexpected field $id")
            }
        }
        assertEquals(listOf(1, 2, 3, 4, 5, 6), fields.keys.toList())
        assertEquals("hash", fields[2])
        assertEquals("Carrier", fields[4])
        assertEquals("us", fields[6])
        @Suppress("UNCHECKED_CAST")
        val methods = fields[5] as List<VerificationCapability>
        assertEquals(9, methods.single().verificationMethod)
        assertEquals(1, methods.single().capabilityStatus)
    }

    @Test
    fun messagesPhoneNumberVerificationConsent() {
        val request = readClientParcel(SetAsterismConsentRequest.CREATOR) {
            SafeParcelWriter.write(this, 1, 3)
            SafeParcelWriter.write(this, 2, 1)
            SafeParcelWriter.write(this, 3, 2)
            SafeParcelWriter.write(this, 4, intArrayOf(0), false)
            SafeParcelWriter.write(this, 5, 1_700_000_000_000L)
            SafeParcelWriter.write(this, 6, 1)
            SafeParcelWriter.write(this, 7, Bundle().apply {
                putBoolean("is_pnv_consent", true)
                putString("device_pnv_consent_source", "AM_PROFILES")
                putString("device_pnv_consent_version", "PHONE_VERIFICATION_INTL_SMS_CALLS")
            }, false)
            SafeParcelWriter.write(this, 8, 0)
            SafeParcelWriter.write(this, 9, "messages.android_20261113_00_RC05", false)
            SafeParcelWriter.write(this, 16, "pkg-test", false)
        }
        assertEquals(3, request.requestCode)
        assertEquals(1, request.asterismClient)
        assertEquals(2, request.flowContext)
        assertArrayEquals(intArrayOf(0), request.consentIds)
        assertEquals(1_700_000_000_000L, request.timestampMillis)
        assertEquals(1, request.consentValue)
        assertTrue(request.extras!!.getBoolean("is_pnv_consent"))
        assertEquals(0, request.consentType)
        assertEquals("messages.android_20261113_00_RC05", request.appVersion)
        assertEquals("pkg-test", request.callingPackageTag)
        assertNull(asterismProblemWith(request))
    }
}
