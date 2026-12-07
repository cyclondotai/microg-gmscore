/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.serviceentitlement

import java.math.BigInteger
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * EAP-AKA (RFC 4187) as GSMA TS.43 uses it: the server relays an EAP-Request/AKA-Challenge, the USIM answers RAND and
 * AUTN through `TelephonyManager.getIccAuthentication`, we verify the server's AT_MAC with `K_aut` (RFC 4187 §9.3),
 * and the phone returns AT_RES protected by AT_MAC, or AT_AUTS when the USIM's sequence number is out of step.
 */
object EapAka {
    private const val CODE_REQUEST = 1
    private const val CODE_RESPONSE = 2
    private const val TYPE_AKA = 23
    private const val SUBTYPE_CHALLENGE = 1
    private const val SUBTYPE_SYNCHRONIZATION_FAILURE = 4
    private const val AT_RAND = 1
    private const val AT_AUTN = 2
    private const val AT_RES = 3
    private const val AT_AUTS = 4
    private const val AT_MAC = 11
    private const val HEADER_LENGTH = 8
    private const val RAND_LENGTH = 16
    private const val AUTN_LENGTH = 16
    private const val AUTS_LENGTH = 14
    private const val MAC_LENGTH = 16
    private const val ICC_SUCCESS = 0xDB
    private const val ICC_SYNCHRONIZATION_FAILURE = 0xDC

    /** An EAP-Request/AKA-Challenge, including its raw packet and AT_MAC for RFC 4187 §9.3 verification. */
    class Challenge(
        val identifier: Int,
        val rand: ByteArray,
        val autn: ByteArray,
        val mac: ByteArray = ByteArray(0),
        val rawPacket: ByteArray = ByteArray(0),
        val macOffset: Int = -1,
    )

    /** The USIM's answer to a challenge. */
    sealed class IccResult {
        class Success(val res: ByteArray, val ck: ByteArray, val ik: ByteArray) : IccResult()
        class SynchronizationFailure(val auts: ByteArray) : IccResult()
    }

    /** The keys RFC 4187 section 7 derives from the master key; TS.43 uses only [kAut]. */
    class Keys(val kEncr: ByteArray, val kAut: ByteArray, val msk: ByteArray, val emsk: ByteArray)

    /**
     * The permanent identity `0<IMSI>@<realm>.mnc<MNC>.mcc<MCC>.3gppnetwork.org` (3GPP TS 23.003), with a two-digit
     * MNC padded to three. [simOperator] is the SIM's MCC and MNC, as `TelephonyManager.getSimOperator` gives it.
     */
    fun identity(imsi: String, simOperator: String, realm: String = DEFAULT_EAP_AKA_REALM): String {
        if (imsi.isEmpty() || simOperator.length !in 5..6 || !simOperator.all { it.isDigit() }) {
            throw Ts43Exception(Ts43Error.PHONE_NOT_AVAILABLE, "IMSI or SIM operator not available")
        }
        val mcc = simOperator.substring(0, 3)
        val mnc = simOperator.substring(3).padStart(3, '0')
        return "0$imsi@${realm.ifEmpty { DEFAULT_EAP_AKA_REALM }}.mnc$mnc.mcc$mcc.3gppnetwork.org"
    }

    /** Reads an EAP-Request/AKA-Challenge; anything else is [Ts43Error.ICC_AUTHENTICATION_NOT_AVAILABLE]. */
    fun parseChallenge(packet: ByteArray): Challenge {
        fun fail(reason: String): Nothing = throw Ts43Exception(Ts43Error.ICC_AUTHENTICATION_NOT_AVAILABLE, "Invalid EAP-AKA challenge: $reason")
        if (packet.size < HEADER_LENGTH) fail("too short")
        if (packet.u8(0) != CODE_REQUEST) fail("code ${packet.u8(0)}")
        if (packet.u16(2) != packet.size) fail("length ${packet.u16(2)} for ${packet.size} bytes")
        if (packet.u8(4) != TYPE_AKA) fail("type ${packet.u8(4)}")
        if (packet.u8(5) != SUBTYPE_CHALLENGE) fail("subtype ${packet.u8(5)}")
        var rand: ByteArray? = null
        var autn: ByteArray? = null
        var mac: ByteArray? = null
        var macOffset = -1
        var offset = HEADER_LENGTH
        while (offset < packet.size) {
            if (offset + 2 > packet.size) fail("truncated attribute")
            val type = packet.u8(offset)
            val length = packet.u8(offset + 1) * 4
            if (length == 0 || offset + length > packet.size) fail("attribute $type length $length")
            when (type) {
                AT_RAND -> {
                    if (length != 4 + RAND_LENGTH) fail("AT_RAND length $length")
                    rand = packet.copyOfRange(offset + 4, offset + 4 + RAND_LENGTH)
                }
                AT_AUTN -> {
                    if (length != 4 + AUTN_LENGTH) fail("AT_AUTN length $length")
                    autn = packet.copyOfRange(offset + 4, offset + 4 + AUTN_LENGTH)
                }
                AT_MAC -> {
                    if (length != 4 + MAC_LENGTH) fail("AT_MAC length $length")
                    if (mac != null) fail("duplicate AT_MAC")
                    macOffset = offset + 4
                    mac = packet.copyOfRange(macOffset, macOffset + MAC_LENGTH)
                }
            }
            offset += length
        }
        return Challenge(
            identifier = packet.u8(1),
            rand = rand ?: fail("no AT_RAND"),
            autn = autn ?: fail("no AT_AUTN"),
            mac = mac ?: fail("no AT_MAC"),
            rawPacket = packet.copyOf(),
            macOffset = macOffset,
        )
    }

    /** Verifies the server's AT_MAC over the challenge packet with [kAut] (RFC 4187 §9.3). */
    fun verifyChallengeMac(challenge: Challenge, kAut: ByteArray) {
        if (challenge.mac.size != MAC_LENGTH || challenge.macOffset < HEADER_LENGTH ||
            challenge.macOffset + MAC_LENGTH > challenge.rawPacket.size
        ) {
            throw Ts43Exception(Ts43Error.ICC_AUTHENTICATION_NOT_AVAILABLE, "Invalid EAP-AKA challenge: missing AT_MAC")
        }
        val zeroed = challenge.rawPacket.copyOf()
        zeroed.fill(0, challenge.macOffset, challenge.macOffset + MAC_LENGTH)
        val expected = hmacSha1Truncated(kAut, zeroed)
        if (!MessageDigest.isEqual(expected, challenge.mac)) {
            throw Ts43Exception(Ts43Error.ICC_AUTHENTICATION_NOT_AVAILABLE, "Invalid EAP-AKA challenge: AT_MAC mismatch")
        }
    }

    private fun hmacSha1Truncated(kAut: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA1").run {
            init(SecretKeySpec(kAut, "HmacSHA1"))
            doFinal(data)
        }.copyOf(MAC_LENGTH)

    /** The `getIccAuthentication` input for a challenge: base64 of `[16] RAND [16] AUTN`. */
    fun iccChallenge(challenge: Challenge): String {
        val data = byteArrayOf(RAND_LENGTH.toByte()) + challenge.rand + byteArrayOf(AUTN_LENGTH.toByte()) + challenge.autn
        return Base64.getEncoder().encodeToString(data)
    }

    /**
     * Reads the USIM's base64 answer (3GPP TS 31.102 AUTHENTICATE): `DB [len] RES [len] CK [len] IK`, or
     * `DC [len] AUTS` on a synchronization failure. A missing or unreadable answer is
     * [Ts43Error.ICC_AUTHENTICATION_NOT_AVAILABLE].
     */
    fun parseIccResponse(response: String?): IccResult {
        fun fail(reason: String): Nothing = throw Ts43Exception(Ts43Error.ICC_AUTHENTICATION_NOT_AVAILABLE, "Invalid SIM response: $reason")
        if (response.isNullOrEmpty()) fail("empty")
        val data = try {
            Base64.getMimeDecoder().decode(response)
        } catch (e: IllegalArgumentException) {
            fail("not base64")
        }
        var offset = 1
        fun next(): ByteArray {
            if (offset >= data.size) fail("truncated")
            val length = data.u8(offset)
            if (length == 0 || offset + 1 + length > data.size) fail("field length $length")
            return data.copyOfRange(offset + 1, offset + 1 + length).also { offset += 1 + length }
        }
        if (data.isEmpty()) fail("empty")
        return when (data.u8(0)) {
            ICC_SUCCESS -> IccResult.Success(res = next(), ck = next(), ik = next())
            ICC_SYNCHRONIZATION_FAILURE -> next().let {
                if (it.size != AUTS_LENGTH) fail("AUTS length ${it.size}")
                IccResult.SynchronizationFailure(it)
            }
            else -> fail("tag ${data.u8(0)}")
        }
    }

    /** RFC 4187 section 7: MK = SHA1(identity | IK | CK), then 160 bytes of FIPS 186-2 PRF output. */
    fun deriveKeys(identity: String, ik: ByteArray, ck: ByteArray): Keys {
        val mk = MessageDigest.getInstance("SHA-1").run {
            update(identity.toByteArray(Charsets.UTF_8))
            update(ik)
            digest(ck)
        }
        val keys = fips186Prf(mk, 160)
        return Keys(keys.copyOfRange(0, 16), keys.copyOfRange(16, 32), keys.copyOfRange(32, 96), keys.copyOfRange(96, 160))
    }

    /** EAP-Response/AKA-Challenge with AT_RES and AT_MAC (HMAC-SHA1-128 over the packet with a zero MAC). */
    fun challengeResponse(identifier: Int, res: ByteArray, kAut: ByteArray): ByteArray {
        if (res.isEmpty() || res.size > 16) throw Ts43Exception(Ts43Error.ICC_AUTHENTICATION_NOT_AVAILABLE, "Invalid RES length ${res.size}")
        val paddedRes = (res.size + 3) / 4 * 4
        val atRes = ByteArray(4 + paddedRes).also {
            it[0] = AT_RES.toByte()
            it[1] = (it.size / 4).toByte()
            it.putU16(2, res.size * 8)
            res.copyInto(it, 4)
        }
        val atMac = ByteArray(4 + MAC_LENGTH).also {
            it[0] = AT_MAC.toByte()
            it[1] = (it.size / 4).toByte()
        }
        val packet = header(identifier, SUBTYPE_CHALLENGE, atRes.size + atMac.size) + atRes + atMac
        val mac = Mac.getInstance("HmacSHA1").run {
            init(SecretKeySpec(kAut, "HmacSHA1"))
            doFinal(packet)
        }
        mac.copyInto(packet, packet.size - MAC_LENGTH, 0, MAC_LENGTH)
        return packet
    }

    /** EAP-Response/AKA-Synchronization-Failure with AT_AUTS. */
    fun synchronizationFailure(identifier: Int, auts: ByteArray): ByteArray {
        if (auts.size != AUTS_LENGTH) throw Ts43Exception(Ts43Error.ICC_AUTHENTICATION_NOT_AVAILABLE, "Invalid AUTS length ${auts.size}")
        val atAuts = byteArrayOf(AT_AUTS.toByte(), ((2 + AUTS_LENGTH) / 4).toByte()) + auts
        return header(identifier, SUBTYPE_SYNCHRONIZATION_FAILURE, atAuts.size) + atAuts
    }

    /**
     * The FIPS 186-2 (change notice 1) general-purpose generator RFC 4187 uses as its PRF: no XSEED, no mod q, and G is
     * the SHA-1 compression function on the 160-bit XVAL padded with zeros to one block.
     */
    fun fips186Prf(seed: ByteArray, length: Int): ByteArray {
        require(seed.size == 20) { "seed must be 160 bits" }
        val modulus = BigInteger.ONE.shiftLeft(160)
        var xKey = BigInteger(1, seed)
        val out = ByteArray((length + 19) / 20 * 20)
        var written = 0
        while (written < length) {
            val w = sha1Compress(xKey.toFixedBytes(20))
            w.copyInto(out, written)
            written += w.size
            xKey = xKey.add(BigInteger.ONE).add(BigInteger(1, w)).mod(modulus)
        }
        return out.copyOf(length)
    }

    private fun sha1Compress(xVal: ByteArray): ByteArray {
        val block = xVal.copyOf(64)
        val h = intArrayOf(0x67452301, 0xEFCDAB89.toInt(), 0x98BADCFE.toInt(), 0x10325476, 0xC3D2E1F0.toInt())
        val w = IntArray(80)
        for (i in 0 until 16) {
            w[i] = (block.u8(i * 4) shl 24) or (block.u8(i * 4 + 1) shl 16) or (block.u8(i * 4 + 2) shl 8) or block.u8(i * 4 + 3)
        }
        for (i in 16 until 80) w[i] = Integer.rotateLeft(w[i - 3] xor w[i - 8] xor w[i - 14] xor w[i - 16], 1)
        var a = h[0]; var b = h[1]; var c = h[2]; var d = h[3]; var e = h[4]
        for (i in 0 until 80) {
            val (f, k) = when (i) {
                in 0..19 -> ((b and c) or (b.inv() and d)) to 0x5A827999
                in 20..39 -> (b xor c xor d) to 0x6ED9EBA1
                in 40..59 -> ((b and c) or (b and d) or (c and d)) to 0x8F1BBCDC.toInt()
                else -> (b xor c xor d) to 0xCA62C1D6.toInt()
            }
            val t = Integer.rotateLeft(a, 5) + f + e + k + w[i]
            e = d; d = c; c = Integer.rotateLeft(b, 30); b = a; a = t
        }
        val result = intArrayOf(h[0] + a, h[1] + b, h[2] + c, h[3] + d, h[4] + e)
        return ByteArray(20) { (result[it / 4] ushr (24 - 8 * (it % 4))).toByte() }
    }

    private fun header(identifier: Int, subtype: Int, attributesLength: Int) = ByteArray(HEADER_LENGTH).also {
        it[0] = CODE_RESPONSE.toByte()
        it[1] = identifier.toByte()
        it.putU16(2, HEADER_LENGTH + attributesLength)
        it[4] = TYPE_AKA.toByte()
        it[5] = subtype.toByte()
    }

    private fun ByteArray.u8(index: Int) = this[index].toInt() and 0xFF
    private fun ByteArray.u16(index: Int) = (u8(index) shl 8) or u8(index + 1)
    private fun ByteArray.putU16(index: Int, value: Int) {
        this[index] = (value ushr 8).toByte()
        this[index + 1] = value.toByte()
    }

    private fun BigInteger.toFixedBytes(size: Int): ByteArray {
        val bytes = toByteArray()
        return when {
            bytes.size == size -> bytes
            bytes.size > size -> bytes.copyOfRange(bytes.size - size, bytes.size)
            else -> ByteArray(size - bytes.size) + bytes
        }
    }
}
