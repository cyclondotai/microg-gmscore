/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.contactkeys

import com.google.android.gms.contactkeys.E2eeSelfKeyParcelable
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.math.BigInteger
import java.security.MessageDigest
import kotlin.random.Random

/**
 * Codes must be the ones Android Key Verifier shows and scans. The expected texts were computed by an independent
 * implementation of the format (SHA-256 of account, device, app and key; header 1, 1, page, count; base 36 behind a
 * 0x01 marker byte), not by this codec.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class ContactKeyQrCodecTest {

    @Test
    fun codeOfOneKeyIsKeyVerifiersText() {
        val page = ContactKeyQrCodec.encode(listOf(selfKey(MESSAGES, DEVICE, ALICE, IDENTITY_A))).single()
        assertEquals(VECTOR_ONE_KEY, page.text)
        assertEquals(1, page.index)
        assertEquals(1, page.count)
    }

    @Test
    fun codeOfSeveralAppsAndAnEmptyDeviceId() {
        assertEquals(VECTOR_THREE_KEYS, ContactKeyQrCodec.encode(THREE_KEYS).single().text)
    }

    @Test
    fun payloadLayout() {
        val text = ContactKeyQrCodec.encode(listOf(selfKey(MESSAGES, DEVICE, ALICE, IDENTITY_A))).single().text
        val number = BigInteger(text.removePrefix("CONTACTKEYS://").lowercase(), 36).toByteArray()
        assertEquals(1, number[0].toInt()) // marker
        val payload = number.copyOfRange(1, number.size)
        assertArrayEquals(byteArrayOf(1, 1, 1, 1), payload.copyOfRange(0, 4))
        assertEquals(4 + 128, payload.size)
        assertArrayEquals(sha256(ALICE.toByteArray()), payload.copyOfRange(4, 36))
        assertArrayEquals(sha256(DEVICE.toByteArray()), payload.copyOfRange(36, 68))
        assertArrayEquals(sha256(MESSAGES.toByteArray()), payload.copyOfRange(68, 100))
        assertArrayEquals(sha256(IDENTITY_A), payload.copyOfRange(100, 132))
        assertTrue(text.all { it in '0'..'9' || it in 'A'..'Z' || it in ":/" }) // alphanumeric QR mode
    }

    @Test
    fun tenKeysPerCode() {
        val keys = (1..23).map { selfKey(MESSAGES, "device$it", ALICE, byteArrayOf(it.toByte())) }
        val pages = ContactKeyQrCodec.encode(keys)
        assertEquals(listOf(10, 10, 3), pages.map { it.keys.size })
        assertEquals(listOf(1, 2, 3), pages.map { it.index })
        pages.forEach { page ->
            assertEquals(3, page.count)
            assertTrue(page.text.length <= ContactKeyQrCodec.MAX_TEXT_LENGTH)
            val payload = ContactKeyQrCodec.fromBase36(page.text.removePrefix(ContactKeyQrCodec.PREFIX))
            assertArrayEquals(byteArrayOf(1, 1, page.index.toByte(), 3), payload.copyOfRange(0, 4))
        }
        assertEquals(keys, pages.flatMap { it.keys })
    }

    @Test
    fun noKeysNoCode() {
        assertTrue(ContactKeyQrCodec.encode(emptyList()).isEmpty())
    }

    @Test
    fun moreThan255CodesAreRefused() {
        val keys = List(255 * 10 + 1) { selfKey(MESSAGES, "d$it", ALICE, byteArrayOf(1)) }
        assertThrows(ContactKeyQrCodec.TooManyKeys::class.java) { ContactKeyQrCodec.encode(keys) }
        assertEquals(255, ContactKeyQrCodec.encode(keys.dropLast(1)).size)
    }

    @Test
    fun decodeGroupsKeysByAppAndAccount() {
        val scans = ContactKeyQrCodec.decode(VECTOR_THREE_KEYS)
        assertEquals(2, scans.size)
        val messages = scans.single { it.packageName == Digest.of(MESSAGES) }
        assertEquals(Digest.of(ALICE), messages.accountId)
        assertEquals(setOf(ScannedKey(Digest.of(""), Digest.of(MLS_1)), ScannedKey(Digest.of("d2"), Digest.of(MLS_2))), messages.keys)
        val other = scans.single { it.packageName == Digest.of(OTHER_APP) }
        assertEquals(Digest.of("alice@example.org"), other.accountId)
        assertEquals(setOf(ScannedKey(Digest.of("phone"), Digest.of(MLS_3))), other.keys)
    }

    @Test
    fun decodeTakesTheTextAsScannersReturnIt() {
        val expected = ContactKeyQrCodec.decode(VECTOR_ONE_KEY)
        assertEquals(expected, ContactKeyQrCodec.decode(VECTOR_ONE_KEY.lowercase()))
        assertEquals(expected, ContactKeyQrCodec.decode("contactkeys://" + VECTOR_ONE_KEY.removePrefix("CONTACTKEYS://")))
        assertEquals(expected, ContactKeyQrCodec.decode("  $VECTOR_ONE_KEY\n"))
    }

    @Test
    fun pageNumbersDoNotChangeTheKeys() {
        val key = KeyHash.of(MESSAGES, DEVICE, ALICE, IDENTITY_A)
        val third = ContactKeyQrCodec.decodePayload(ContactKeyQrCodec.payload(3, 5, listOf(key)))
        assertEquals(ContactKeyQrCodec.decode(VECTOR_ONE_KEY), third)
    }

    @Test
    fun codeWithoutKeysHasNoAccounts() {
        assertTrue(ContactKeyQrCodec.decodePayload(byteArrayOf(1, 1, 1, 1)).isEmpty())
        assertTrue(ContactKeyQrCodec.decode(ContactKeyQrCodec.PREFIX + ContactKeyQrCodec.toBase36(byteArrayOf(1, 1, 1, 1))).isEmpty())
    }

    @Test
    fun malformedCodesAreInvalid() {
        val prefix = ContactKeyQrCodec.PREFIX
        val texts = listOf(
            "",
            "https://example.org/CONTACTKEYS://ABC",
            "WIFI:S:home;T:WPA;P:secret;;",
            prefix,
            "$prefix ",
            "${prefix}ABC-DEF",
            "${prefix}ÄBC",
            prefix + "Z".repeat(8000),
            prefix + BigInteger(1, byteArrayOf(2, 1, 1, 1)).toString(36), // no marker byte
            prefix + ContactKeyQrCodec.toBase36(byteArrayOf(2, 1, 1, 1)), // version 2
            prefix + ContactKeyQrCodec.toBase36(byteArrayOf(1, 2, 1, 1)), // another hash
            prefix + ContactKeyQrCodec.toBase36(byteArrayOf(1)),
            prefix + ContactKeyQrCodec.toBase36(byteArrayOf(1, 1, 1)), // short header
            prefix + ContactKeyQrCodec.toBase36(byteArrayOf(1, 1, 1, 1) + ByteArray(127)), // part of a key
            prefix + ContactKeyQrCodec.toBase36(byteArrayOf(1, 1, 1, 1) + ByteArray(129)),
        )
        for (text in texts) {
            assertThrows(text, ContactKeyQrCodec.InvalidCode::class.java) { ContactKeyQrCodec.decode(text) }
        }
        assertThrows(ContactKeyQrCodec.InvalidCode::class.java) { ContactKeyQrCodec.decodePayload(ByteArray(0)) }
    }

    @Test
    fun noScannedTextCrashesTheDecoder() {
        val random = Random(382)
        val alphabet = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcxyz:/ -%"
        repeat(2000) {
            val body = String(CharArray(random.nextInt(0, 400)) { alphabet[random.nextInt(alphabet.length)] })
            try {
                ContactKeyQrCodec.decode(ContactKeyQrCodec.PREFIX + body)
            } catch (_: ContactKeyQrCodec.InvalidCode) {
            }
        }
        repeat(500) {
            val payload = random.nextBytes(random.nextInt(0, 600))
            if (random.nextBoolean() && payload.size >= 2) { payload[0] = 1; payload[1] = 1 }
            try {
                ContactKeyQrCodec.decodePayload(payload)
            } catch (_: ContactKeyQrCodec.InvalidCode) {
            }
        }
    }

    @Test
    fun encodedCodesDecodeToTheirKeys() {
        val keys = (1..14).map { selfKey(if (it % 2 == 0) MESSAGES else OTHER_APP, "device$it", if (it % 3 == 0) BOB else ALICE, byteArrayOf(it.toByte(), 9)) }
        val scans = ScannedAccount.merge(ContactKeyQrCodec.encode(keys).flatMap { ContactKeyQrCodec.decode(it.text) })
        val expected = keys.groupBy { Digest.of(it.ownerPackageName) to Digest.of(it.accountId) }
            .mapValues { (_, group) -> group.map { ScannedKey(Digest.of(it.deviceId), Digest.of(it.keyValue)) }.toSet() }
        assertEquals(expected, scans.associate { (it.packageName to it.accountId) to it.keys })
    }

    private fun sha256(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data)

    companion object {
        val IDENTITY_A = byteArrayOf(5) + ByteArray(32) { (it + 1).toByte() }
        val MLS_1 = ByteArray(56) { (200 + it).toByte() } + byteArrayOf(0, 1, 2)
        val MLS_2 = ByteArray(40) { 7 }
        val MLS_3 = byteArrayOf(9, 8, 7, 6, 5)

        fun selfKey(owner: String, deviceId: String, accountId: String, keyValue: ByteArray) =
            E2eeSelfKeyParcelable(deviceId, accountId, owner, 0L, keyValue, 0)

        val THREE_KEYS = listOf(
            selfKey(MESSAGES, "", ALICE, MLS_1),
            selfKey(MESSAGES, "d2", ALICE, MLS_2),
            selfKey(OTHER_APP, "phone", "alice@example.org", MLS_3),
        )

        const val VECTOR_ONE_KEY = "CONTACTKEYS://2J6ZRUP8O4U0CHVBKQG4VRKXP23AMO252A1CSFCW0L44V0KWWGUCUO9LN8OG5IVCE4O42VZ980CLFF49F9UAX9T5G3U0CIUXIG7N4FM0B9XUGTU2EAVGIQ33UYEBIOC1V2Q3NTNMEBQX3Q8SQUWLOC71UMF24CDSHGX25413J48SVTXZ450Z7DWZYCGTDLCBHO73SOJQWUZAV"
        const val VECTOR_THREE_KEYS = "CONTACTKEYS://4557RSQVBHN22J35IJWGYD1Q5BS1XVBXBQCA50DRY7Q0POSQ09PZTDYG3MFO4MIQ5L2DVGW0O15D3KYSXMV8E0G0SN5G5EDMM4EK0IZGRN0LPR2H9SA0ZUK17RSV7CPIDT8HHO0JK2JBKXGESS7UWLE105KHAM2PA91XA3MFXR5GQHSNYTV6V8IZD3XEA8MB3D97AKGDE5Z5K18Z943EXSJLOPMHQOOP1J1SGLA1BXLLP00LHO3H7VP2ZALBOQ5P9LGD6RX7STEQAONR3S1P2WGHIWRBQES56V9ZET0JR4IUGUG0F9T4VJKDRHRKF3PJUZPXLCXRTXDV4QXAWJV5S76QIEYK9ON7E890KKETFSPB2CM1Q5KMSB58WEA5ITWWNO4D89V1VEMRG3CSDRVDWRMI3Y51J0QA2BBXQG4NW9RFAQ5Q3MOQWTQHK0JTFM55CZ4VVWN0KSUIDPZD2WT2IOP8XB7Y9RUOOMOTYRJ5BCZW62S6ODHIW7FJY8OK9Q7SJWCI391UAPPF63PK3OZ0ZM4ZXZ0WK5I07YQD7EJHA9189JD7B8DA4AD6UO9PK93NJKEC71S4V74DN1XBIGROAEAGK"
    }
}
