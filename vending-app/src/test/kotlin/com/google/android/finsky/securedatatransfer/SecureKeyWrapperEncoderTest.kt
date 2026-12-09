/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package com.google.android.finsky.securedatatransfer

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.spec.MGF1ParameterSpec
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource

class SecureKeyWrapperEncoderTest {
    private val wrappingKey: KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val aesKey = ByteArray(32).also(SecureRandom()::nextBytes)

    @Test
    fun keyDescriptionIsKeyMintRawAesGcmDecrypt() {
        // keyFormat RAW, then purpose DECRYPT, AES, 256 bits, GCM, no padding, 128-bit MAC, no auth required ([503]).
        val expected = hex(
            "3031 020103 302c" +
                "a105 3103 020101" +
                "a203 020120" +
                "a304 02020100" +
                "a405 3103 020120" +
                "a605 3103 020101" +
                "a804 02020080" +
                "bf8377 02 0500"
        )
        assertEquals(expected.toHex(), SecureKeyWrapperEncoder.keyDescription(256).toHex())
    }

    @Test
    fun wrapperHasKeyMintSecureKeyWrapperLayout() {
        val wrapper = TestDer.parse(SecureKeyWrapperEncoder.wrap(aesKey, wrappingKey.public.encoded))
        assertEquals("30", wrapper.tag)
        val fields = wrapper.children
        assertEquals(6, fields.size)
        assertEquals("020100", fields[0].encoded.toHex()) // wrapperFormatVersion 0
        assertEquals("04", fields[1].tag)
        assertEquals(256, fields[1].content.size) // RSA-2048 OAEP output
        assertEquals("04", fields[2].tag)
        assertEquals(12, fields[2].content.size)
        assertEquals(SecureKeyWrapperEncoder.keyDescription(256).toHex(), fields[3].encoded.toHex())
        assertEquals("04", fields[4].tag)
        assertEquals(aesKey.size, fields[4].content.size)
        assertEquals("04", fields[5].tag)
        assertEquals(16, fields[5].content.size)

        val keyDescription = fields[3].children
        assertEquals("020103", keyDescription[0].encoded.toHex())
        val authorizations = keyDescription[1].children
        assertEquals(listOf("a1", "a2", "a3", "a4", "a6", "a8", "bf8377"), authorizations.map { it.tag })
        assertEquals("3103020101", authorizations[0].content.toHex())
        assertEquals("020120", authorizations[1].content.toHex())
        assertEquals("02020100", authorizations[2].content.toHex())
        assertEquals("3103020120", authorizations[3].content.toHex())
        assertEquals("3103020101", authorizations[4].content.toHex())
        assertEquals("02020080", authorizations[5].content.toHex())
        assertEquals("0500", authorizations[6].content.toHex())
    }

    @Test
    fun keyMintImportRecoversTheKey() {
        val wrapper = SecureKeyWrapperEncoder.wrap(aesKey, wrappingKey.public.encoded)
        assertArrayEquals(aesKey, unwrapSecureKeyWrapper(wrapper, wrappingKey.private))
    }

    @Test
    fun transportKeyUsesOaepSha256WithMgf1Sha1() {
        val fields = TestDer.parse(SecureKeyWrapperEncoder.wrap(aesKey, wrappingKey.public.encoded)).children
        val mgf1Sha256 = Cipher.getInstance("RSA/ECB/OAEPPadding").apply {
            init(
                Cipher.DECRYPT_MODE,
                wrappingKey.private,
                OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT),
            )
        }
        assertThrows(BadPaddingException::class.java) { mgf1Sha256.doFinal(fields[1].content) }
    }

    @Test
    fun aadBindsTheKeyDescription() {
        val fields = TestDer.parse(SecureKeyWrapperEncoder.wrap(aesKey, wrappingKey.public.encoded)).children
        // The same wrapper claiming a 128-bit key no longer authenticates.
        val claimed = SecureKeyWrapperEncoder.keyDescription(128)
        val body = fields[0].encoded + fields[1].encoded + fields[2].encoded + claimed + fields[4].encoded + fields[5].encoded
        val forged = byteArrayOf(0x30, 0x82.toByte(), (body.size shr 8).toByte(), body.size.toByte()) + body
        assertThrows(javax.crypto.AEADBadTagException::class.java) { unwrapSecureKeyWrapper(forged, wrappingKey.private) }
    }

    @Test
    fun keySizeFollowsTheKey() {
        val key128 = ByteArray(16).also(SecureRandom()::nextBytes)
        val wrapper = SecureKeyWrapperEncoder.wrap(key128, wrappingKey.public.encoded)
        val authorizations = TestDer.parse(wrapper).children[3].children[1].children
        assertEquals("02020080", authorizations[2].content.toHex())
        assertArrayEquals(key128, unwrapSecureKeyWrapper(wrapper, wrappingKey.private))
    }

    @Test
    fun everyWrapUsesFreshTransportKeyAndIv() {
        val first = TestDer.parse(SecureKeyWrapperEncoder.wrap(aesKey, wrappingKey.public.encoded)).children
        val second = TestDer.parse(SecureKeyWrapperEncoder.wrap(aesKey, wrappingKey.public.encoded)).children
        assertFalse(first[1].content.contentEquals(second[1].content))
        assertFalse(first[2].content.contentEquals(second[2].content))
        assertFalse(first[4].content.contentEquals(second[4].content))
    }

    @Test
    fun refusesWhatIsNotAnAesKeyOrRsaSpki() {
        assertThrows(IllegalArgumentException::class.java) {
            SecureKeyWrapperEncoder.wrap(ByteArray(20), wrappingKey.public.encoded)
        }
        val error = runCatching { SecureKeyWrapperEncoder.wrap(aesKey, byteArrayOf(1, 2, 3)) }.exceptionOrNull()
        assertTrue(error is java.security.GeneralSecurityException)
    }
}
