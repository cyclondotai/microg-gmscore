/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.serviceentitlement

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class EapAkaTest {
    private fun decode(value: String) = Base64.getDecoder().decode(value)

    @Test
    fun `the PRF matches the FIPS 186-2 change notice 1 example`() {
        val output = EapAka.fips186Prf("bd029bbe7f51960bcf9edb2b61f06f0feb5a38b6".hexBytes(), 40)
        assertEquals("2070b3223dba372fde1c0ffc7b2e3b498b2606143c6c18bacb0f6c55babb13788e20d737a3275116", output.hex())
    }

    @Test
    fun `the identity pads a two-digit MNC and uses the carrier's realm`() {
        assertEquals(AkaVectors.IDENTITY, EapAka.identity(AkaVectors.IMSI, AkaVectors.SIM_OPERATOR))
        assertEquals("0311480123456789@nai.epc.mnc480.mcc311.3gppnetwork.org", EapAka.identity("311480123456789", "311480"))
        assertEquals("0310260123456789@ims.mnc026.mcc310.3gppnetwork.org", EapAka.identity(AkaVectors.IMSI, "31026", "ims"))
        assertEquals(AkaVectors.IDENTITY, EapAka.identity(AkaVectors.IMSI, "31026", ""))
    }

    @Test
    fun `a missing IMSI or SIM operator is phone-not-available`() {
        for ((imsi, operator) in listOf("" to "31026", AkaVectors.IMSI to "", AkaVectors.IMSI to "3102", AkaVectors.IMSI to "31a26")) {
            val e = assertThrows(Ts43Exception::class.java) { EapAka.identity(imsi, operator) }
            assertEquals(Ts43Error.PHONE_NOT_AVAILABLE, e.error)
        }
    }

    @Test
    fun `a challenge gives RAND, AUTN and the identifier and skips other attributes`() {
        val challenge = EapAka.parseChallenge(decode(AkaVectors.CHALLENGE))
        assertEquals(0x2a, challenge.identifier)
        assertEquals("000102030405060708090a0b0c0d0e0f", challenge.rand.hex())
        assertEquals("101112131415161718191a1b1c1d1e1f", challenge.autn.hex())
        assertEquals(AkaVectors.ICC_CHALLENGE, EapAka.iccChallenge(challenge))
    }

    @Test
    fun `malformed challenges are rejected`() {
        val valid = decode(AkaVectors.CHALLENGE)
        val cases = listOf(
            valid.copyOf(6),
            valid.copyOf().also { it[0] = 2 },
            valid.copyOf().also { it[3] = (it[3] + 1).toByte() },
            valid.copyOf().also { it[4] = 18 },
            valid.copyOf().also { it[5] = 5 },
            valid.copyOf().also { it[9] = 0 },
            valid.copyOf().also { it[9] = 4 },
            valid.copyOfRange(0, 28).also { it[2] = 0; it[3] = 28 },
        )
        for (packet in cases) {
            val e = assertThrows(Ts43Exception::class.java) { EapAka.parseChallenge(packet) }
            assertEquals(Ts43Error.ICC_AUTHENTICATION_NOT_AVAILABLE, e.error)
        }
    }

    @Test
    fun `the SIM's answers are read`() {
        val success = EapAka.parseIccResponse(AkaVectors.ICC_SUCCESS) as EapAka.IccResult.Success
        assertEquals("a0a1a2a3a4a5a6a7", success.res.hex())
        assertEquals("b0b1b2b3b4b5b6b7b8b9babbbcbdbebf", success.ck.hex())
        assertEquals("c0c1c2c3c4c5c6c7c8c9cacbcccdcecf", success.ik.hex())
        val failure = EapAka.parseIccResponse(AkaVectors.ICC_SYNCHRONIZATION_FAILURE) as EapAka.IccResult.SynchronizationFailure
        assertEquals("d0d1d2d3d4d5d6d7d8d9dadbdcdd", failure.auts.hex())
    }

    @Test
    fun `missing or broken SIM answers are SIM failures`() {
        val truncated = Base64.getEncoder().encodeToString(decode(AkaVectors.ICC_SUCCESS).copyOf(20))
        val wrongTag = Base64.getEncoder().encodeToString(byteArrayOf(0x98.toByte(), 0x62))
        for (answer in listOf(null, "", "!!!", truncated, wrongTag, Base64.getEncoder().encodeToString(byteArrayOf(0xDC.toByte(), 2, 1, 2)))) {
            val e = assertThrows(Ts43Exception::class.java) { EapAka.parseIccResponse(answer) }
            assertEquals(Ts43Error.ICC_AUTHENTICATION_NOT_AVAILABLE, e.error)
        }
    }

    @Test
    fun `keys follow RFC 4187 section 7`() {
        val success = EapAka.parseIccResponse(AkaVectors.ICC_SUCCESS) as EapAka.IccResult.Success
        val keys = EapAka.deriveKeys(AkaVectors.IDENTITY, success.ik, success.ck)
        assertEquals(AkaVectors.K_ENCR, keys.kEncr.hex())
        assertEquals(AkaVectors.K_AUT, keys.kAut.hex())
        assertEquals(AkaVectors.MSK, keys.msk.hex())
        assertEquals(AkaVectors.EMSK, keys.emsk.hex())
    }

    @Test
    fun `the challenge response carries AT_RES and a valid AT_MAC`() {
        val response = EapAka.challengeResponse(0x2a, "a0a1a2a3a4a5a6a7".hexBytes(), AkaVectors.K_AUT.hexBytes())
        assertEquals(AkaVectors.RESPONSE, Base64.getEncoder().encodeToString(response))
    }

    @Test
    fun `a RES that is not a multiple of four bytes is padded and its bit length kept`() {
        val response = EapAka.challengeResponse(7, byteArrayOf(1, 2, 3, 4, 5), ByteArray(16))
        assertEquals(8 + 12 + 20, response.size)
        assertEquals(response.size, ((response[2].toInt() and 0xFF) shl 8) or (response[3].toInt() and 0xFF))
        assertArrayEquals(byteArrayOf(3, 3, 0, 40, 1, 2, 3, 4, 5, 0, 0, 0), response.copyOfRange(8, 20))
        assertArrayEquals(byteArrayOf(11, 5, 0, 0), response.copyOfRange(20, 24))
        assertTrue(response.copyOfRange(24, 40).any { it != 0.toByte() })
    }

    @Test
    fun `the synchronization failure carries AT_AUTS`() {
        val failure = EapAka.synchronizationFailure(0x2a, "d0d1d2d3d4d5d6d7d8d9dadbdcdd".hexBytes())
        assertEquals(AkaVectors.SYNCHRONIZATION_FAILURE, Base64.getEncoder().encodeToString(failure))
        assertThrows(Ts43Exception::class.java) { EapAka.synchronizationFailure(1, ByteArray(13)) }
    }

    @Test
    fun `challenge AT_MAC is verified with K_aut and missing or tampered MAC is rejected`() {
        val raw = decode(AkaVectors.CHALLENGE)
        val challenge = EapAka.parseChallenge(raw)
        EapAka.verifyChallengeMac(challenge, AkaVectors.K_AUT.hexBytes())

        // Flip a byte in the challenge MAC: must fail RFC 4187 §9.3 verification.
        val tampered = raw.copyOf().apply { this[challenge.macOffset] = (this[challenge.macOffset].toInt() xor 0xFF).toByte() }
        val badMac = assertThrows(Ts43Exception::class.java) {
            EapAka.verifyChallengeMac(EapAka.parseChallenge(tampered), AkaVectors.K_AUT.hexBytes())
        }
        assertEquals(Ts43Error.ICC_AUTHENTICATION_NOT_AVAILABLE, badMac.error)

        // Strip AT_MAC (bytes 48..67) and adjust total length: parseChallenge must reject missing AT_MAC.
        val withoutMac = (raw.copyOfRange(0, 48) + raw.copyOfRange(68, raw.size)).apply {
            this[2] = (size ushr 8).toByte()
            this[3] = size.toByte()
        }
        val missingMac = assertThrows(Ts43Exception::class.java) { EapAka.parseChallenge(withoutMac) }
        assertEquals(Ts43Error.ICC_AUTHENTICATION_NOT_AVAILABLE, missingMac.error)
    }
}
