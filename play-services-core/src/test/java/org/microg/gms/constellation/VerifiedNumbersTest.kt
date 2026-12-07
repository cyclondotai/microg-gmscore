/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.constellation

import android.os.Bundle
import com.google.android.gms.constellation.PhoneNumberVerification
import com.google.android.gms.constellation.VerifyPhoneNumberRequest
import com.squareup.wire.FieldEncoding
import com.squareup.wire.ProtoAdapter
import com.squareup.wire.ProtoReader
import com.squareup.wire.ProtoWriter
import okio.Buffer
import okio.ByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.constellation.proto.GetVerifiedPhoneNumbersResponse
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The read of verified numbers: routing, the GetVerifiedPhoneNumbers wire format and the answer callers get. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class VerifiedNumbersTest {

    @Test
    fun routing() {
        assertEquals(VerifyRoute.FULL, verifyRoute(VerifyPhoneNumberRequest.MODE_ONE, "am_profiles"))
        assertEquals(VerifyRoute.FULL, verifyRoute(VerifyPhoneNumberRequest.MODE_DEFAULT, "am_profiles"))
        assertEquals(VerifyRoute.READ_ONLY, verifyRoute(VerifyPhoneNumberRequest.MODE_READ_ONLY, "am_profiles"))
        assertEquals(VerifyRoute.READ_ONLY, verifyRoute(VerifyPhoneNumberRequest.MODE_DEFAULT, "business_voice"))
        assertEquals(VerifyRoute.READ_ONLY, verifyRoute(VerifyPhoneNumberRequest.MODE_DEFAULT, "hint"))
        assertEquals(VerifyRoute.LOCAL_READ, verifyRoute(VerifyPhoneNumberRequest.MODE_LOCAL_READ, "hint"))
        assertEquals(VerifyRoute.FULL, verifyRoute(VerifyPhoneNumberRequest.MODE_LOCAL_READ, "am_profiles"))
        assertEquals(VerifyRoute.FULL, verifyRoute(VerifyPhoneNumberRequest.MODE_ONE, "business_voice"))
    }

    @Test
    fun bundleSelections() {
        assertEquals(listOf(1), selectionsFromBundle(null))
        assertEquals(listOf(1), selectionsFromBundle(Bundle()))
        assertEquals(listOf(1, 2), selectionsFromBundle(Bundle().apply { putString(EXTRA_RCS_READ_OPTION, "READ_PROVISIONED") }))
        assertEquals(listOf(2), selectionsFromBundle(Bundle().apply { putString(EXTRA_RCS_READ_OPTION, "READ_PROVISIONED_ONLY") }))
        assertEquals(listOf(0, 2), selectionsFromBundle(Bundle().apply {
            putIntegerArrayList(EXTRA_PHONE_NUMBER_SELECTION, arrayListOf(0, 2))
            putString(EXTRA_RCS_READ_OPTION, "READ_PROVISIONED")
        }))
        assertEquals(listOf(2), selectionsFromBundle(Bundle().apply {
            putIntegerArrayList(EXTRA_PHONE_NUMBER_SELECTION, arrayListOf())
            putString(EXTRA_RCS_READ_OPTION, "READ_PROVISIONED_ONLY")
        }))
    }

    /** Reads one message's fields by tag; nested messages and packed lists come back as bytes. */
    private fun fields(bytes: ByteString): Map<Int, List<Any>> {
        val reader = ProtoReader(Buffer().write(bytes))
        val token = reader.beginMessage()
        val fields = linkedMapOf<Int, MutableList<Any>>()
        while (true) {
            val tag = reader.nextTag()
            if (tag == -1) break
            val value: Any = when (reader.peekFieldEncoding()) {
                FieldEncoding.LENGTH_DELIMITED -> ProtoAdapter.BYTES.decode(reader)
                FieldEncoding.VARINT -> ProtoAdapter.INT64.decode(reader)
                else -> error("Unexpected encoding for $tag")
            }
            fields.getOrPut(tag) { mutableListOf() } += value
        }
        reader.endMessageAndGetUnknownFields(token)
        return fields
    }

    @Test
    fun requestWireFormat() {
        val signature = ClientSignature(byteArrayOf(9, 8, 7), 1_700_000_000_250L)
        val request = getVerifiedPhoneNumbersRequest(
            "session-1", "fid:token", signature,
            ReadRequest(listOf(1, 2, 5), "cert-hash", "com.google.android.apps.messaging", "nonce")
        )
        val top = fields(request.encodeByteString())
        assertEquals(setOf(1, 2, 3, 4), top.keys)
        assertEquals("session-1", (top[1]!!.single() as ByteString).utf8())
        // Selections are a packed list of enum values (5 is not a selection Play services knows and is left out).
        assertEquals(ByteString.of(1, 2), top[3]!!.single())

        val auth = fields(top[2]!!.single() as ByteString)
        assertEquals("fid:token", (auth[1]!!.single() as ByteString).utf8())
        assertEquals(ByteString.of(9, 8, 7), auth[2]!!.single())
        val time = fields(auth[3]!!.single() as ByteString)
        assertEquals(1_700_000_000L, time[1]!!.single())
        assertEquals(250_000_000L, time[2]!!.single())

        val info = fields(top[4]!!.single() as ByteString)
        assertEquals("cert-hash", (info[1]!!.single() as ByteString).utf8())
        assertEquals("com.google.android.apps.messaging", (info[2]!!.single() as ByteString).utf8())
        assertEquals("nonce", (info[3]!!.single() as ByteString).utf8())
    }

    @Test
    fun requestWithoutSignatureOrIdTokenFields() {
        val request = getVerifiedPhoneNumbersRequest("s", "tok", null, ReadRequest(listOf(1), null, "app", null))
        val top = fields(request.encodeByteString())
        assertEquals(setOf(1), fields(top[2]!!.single() as ByteString).keys)
        assertEquals(setOf(2), fields(top[4]!!.single() as ByteString).keys)
    }

    private fun message(write: ProtoWriter.() -> Unit): ByteString = Buffer().also { ProtoWriter(it).write() }.readByteString()

    @Test
    fun responseMapping() {
        val known = message {
            ProtoAdapter.STRING.encodeWithTag(this, 1, "+15555550100")
            ProtoAdapter.BYTES.encodeWithTag(this, 2, message {
                ProtoAdapter.INT64.encodeWithTag(this, 1, 1_700_000_000L)
                ProtoAdapter.INT32.encodeWithTag(this, 2, 500_000_000)
            })
            ProtoAdapter.STRING.encodeWithTag(this, 3, "id-token")
            ProtoAdapter.INT32.encodeWithTag(this, 4, 1)
        }
        val unknownState = message {
            ProtoAdapter.STRING.encodeWithTag(this, 1, "+15555550101")
            ProtoAdapter.INT32.encodeWithTag(this, 4, 7)
        }
        val noNumber = message { ProtoAdapter.INT32.encodeWithTag(this, 4, 1) }
        val body = message {
            ProtoAdapter.BYTES.encodeWithTag(this, 2, known)
            ProtoAdapter.BYTES.encodeWithTag(this, 2, unknownState)
            ProtoAdapter.BYTES.encodeWithTag(this, 2, noNumber)
        }
        val numbers = GetVerifiedPhoneNumbersResponse.ADAPTER.decode(body).phone_numbers.mapNotNull { VerifiedNumber.from(it) }
        assertEquals(
            listOf(
                VerifiedNumber("+15555550100", 1_700_000_000_500L, "id-token", 1),
                VerifiedNumber("+15555550101", 0L, null, -1),
            ),
            numbers
        )
    }

    @Test
    fun answersForBothApis() {
        val number = VerifiedNumber("+15555550100", 42L, "id-token", 1)
        val verification = number.toPhoneNumberVerification()
        assertEquals("+15555550100", verification.phoneNumber)
        assertEquals(42L, verification.verificationTimeMillis)
        assertEquals(PhoneNumberVerification.STATUS_VERIFIED, verification.verificationStatus)
        assertEquals(-1, verification.simSlotIndex)
        assertEquals(-1L, verification.retryAfterMillis)
        assertEquals("id-token", verification.idToken)
        assertEquals(1, verification.extras!!.getInt(EXTRA_RCS_STATE))

        val info = number.toPhoneNumberInfo()
        assertEquals(1, info.versionCode)
        assertEquals(42L, info.verificationTimeMillis)
        assertEquals("id-token", info.extras!!.getString(EXTRA_ID_TOKEN))
        assertEquals(1, info.extras!!.getInt(EXTRA_RCS_STATE))
        assertFalse(VerifiedNumber("+1", 1L, null, 0).toPhoneNumberInfo().extras!!.containsKey(EXTRA_ID_TOKEN))
    }

    @Test
    fun storeKeepsTheNewestVerificationOfEachNumberWithoutIdTokens() {
        val store = VerifiedNumberStore(testPrefs())
        store.save(listOf(VerifiedNumber("+15555550100", 10L, "id-token", 1)))
        store.save(listOf(VerifiedNumber("+15555550100", 5L, null, 0), VerifiedNumber("+15555550101", 7L, null, -1)))
        val loaded = store.load().sortedBy { it.phoneNumber }
        assertEquals(listOf(VerifiedNumber("+15555550100", 10L, null, 1), VerifiedNumber("+15555550101", 7L, null, -1)), loaded)
        assertNull(loaded.first().idToken)
    }

    @Test
    fun backendHeaders() {
        assertEquals(
            mapOf(
                "X-Goog-Api-Key" to "AIzaSyAP-gfH3qvi6vgHZbSYwQ_XHqV_mXHhzIk",
                "X-Android-Package" to "com.google.android.gms",
                "X-Android-Cert" to "38918A453D07199354F8B19AF05EC6562CED5788",
            ),
            PhoneDeviceVerificationHeaders.headers
        )
    }
}
