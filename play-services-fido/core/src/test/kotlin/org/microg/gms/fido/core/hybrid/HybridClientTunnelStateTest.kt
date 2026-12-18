/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.fido.core.hybrid

import com.upokecenter.cbor.CBORObject
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.microg.gms.fido.core.RequestHandlingException
import org.microg.gms.fido.core.hybrid.controller.HybridClientTunnelState
import org.microg.gms.fido.core.hybrid.utils.CryptoHelper
import org.microg.gms.fido.core.hybrid.utils.NoiseCrypter
import org.microg.gms.fido.core.hybrid.utils.NoiseHandshakeState
import org.microg.gms.fido.core.protocol.msgs.AuthenticatorGetInfoResponse
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class HybridClientTunnelStateTest {

    /** Independent peer (authenticator) encrypting with arbitrary caBLE v2 padding (up to 256 bytes, e.g. iOS). */
    private class PeerCrypter(private val peerReadKey: ByteArray, private val peerWriteKey: ByteArray) {
        private var rCtr = 0
        private var wCtr = 0

        fun encryptWithBlockSize(plain: ByteArray, blockSize: Int): ByteArray {
            val rem = plain.size % blockSize
            val pad = if (rem == 0) blockSize else (blockSize - rem)
            require(pad in 1..256)
            val padded = ByteArray(plain.size + pad)
            System.arraycopy(plain, 0, padded, 0, plain.size)
            padded[padded.lastIndex] = (pad - 1).toByte()
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(peerWriteKey, "AES"), GCMParameterSpec(128, nonce(wCtr++)))
            return c.doFinal(padded)
        }

        fun decrypt(cipher: ByteArray): ByteArray {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, SecretKeySpec(peerReadKey, "AES"), GCMParameterSpec(128, nonce(rCtr++)))
            val padded = c.doFinal(cipher)
            val padLen = (padded[padded.lastIndex].toInt() and 0xFF) + 1
            return padded.copyOfRange(0, padded.size - padLen)
        }

        private fun nonce(ctr: Int) = byteArrayOf(
            0, 0, 0, 0, 0, 0, 0, 0,
            ((ctr ushr 24) and 0xFF).toByte(),
            ((ctr ushr 16) and 0xFF).toByte(),
            ((ctr ushr 8) and 0xFF).toByte(),
            (ctr and 0xFF).toByte(),
        )
    }

    private fun performAuthenticatorHandshake(
        staticPubBytes: ByteArray,
        psk: ByteArray,
        clientHello: ByteArray,
    ): Pair<ByteArray, PeerCrypter> {
        val nh = NoiseHandshakeState(mode = 3)
        nh.mixHash(byteArrayOf(1))
        nh.mixHash(staticPubBytes)
        nh.mixKeyAndHash(psk)

        val clientEphPub = clientHello.copyOfRange(0, 65)
        val clientCt = clientHello.copyOfRange(65, clientHello.size)
        nh.mixHash(clientEphPub)
        nh.mixKey(clientEphPub)
        assertEquals(0, nh.decryptAndHash(clientCt).size)

        val serverEph = generateEcKeyPair()
        val serverEphPub = CryptoHelper.uncompress(serverEph.first)
        nh.mixHash(serverEphPub)
        nh.mixKey(serverEphPub)
        nh.mixKey(CryptoHelper.recd(serverEph.second, clientEphPub))
        nh.mixKey(CryptoHelper.recd(serverEph.second, staticPubBytes))
        val serverCt = nh.encryptAndHash(ByteArray(0))

        // Initiator writes with k1 and reads with k2 -> responder reads with k1 and writes with k2.
        val (k1, k2) = nh.splitSessionKeys()
        return (serverEphPub + serverCt) to PeerCrypter(peerReadKey = k1, peerWriteKey = k2)
    }

    @Test fun noiseCrypterDecryptsLargeIosStylePaddingUpTo256Bytes() {
        val key = ByteArray(32) { (it + 7).toByte() }
        val peer = PeerCrypter(peerReadKey = ByteArray(32), peerWriteKey = key)
        val clientCrypter = NoiseCrypter(rKey = key, wKey = ByteArray(32))

        val payload1 = byteArrayOf(0x01, 0x00, 0xA1.toByte())
        // 128-byte block padding (padLen = 125 > 32, previously rejected by microG!)
        val ct128 = peer.encryptWithBlockSize(payload1, blockSize = 128)
        assertArrayEquals(payload1, clientCrypter.decrypt(ct128))

        // Maximum valid 256-byte padding (padLen = 256)
        val payload2 = ByteArray(0)
        val ct256 = peer.encryptWithBlockSize(payload2, blockSize = 256)
        assertArrayEquals(payload2, clientCrypter.decrypt(ct256))
    }

    @Test fun clientWaitsForPostHandshakeGetInfoIgnoresUpdateFramesAndPreservesCtapStatusBytes() = runBlocking {
        val staticKey = generateEcKeyPair()
        val psk = ByteArray(32) { (it + 0x20).toByte() }
        val sentFrames = ArrayList<ByteArray>()
        val state = HybridClientTunnelState(staticKey, sendRaw = { sentFrames += it }, log = {})

        state.onSocketConnected(psk)
        assertEquals(1, sentFrames.size) // Only ClientHello sent so far.

        val (serverHello, peer) = performAuthenticatorHandshake(
            CryptoHelper.uncompress(staticKey.first),
            psk,
            sentFrames[0],
        )
        state.onMessage(serverHello)
        // Must NOT send CTAP command before post-handshake getInfo arrives!
        assertEquals(1, sentFrames.size)

        val getInfoCbor = AuthenticatorGetInfoResponse(
            versions = listOf("FIDO_2_0", "FIDO_2_1"),
            extensions = listOf("largeBlob", "prf"),
            aaguid = ByteArray(16) { 0x33 },
            options = AuthenticatorGetInfoResponse.Companion.Options(residentKey = true, userVerification = true),
            transports = listOf("hybrid", "internal"),
        ).encodePayload()
        val postHandshakeMap = CBORObject.NewMap().apply {
            set(1, CBORObject.FromObject(getInfoCbor))
            set(3, CBORObject.NewArray().Add("ctap"))
        }.EncodeToBytes()

        // Encrypt post-handshake with iOS-style 128-byte padding.
        state.onMessage(peer.encryptWithBlockSize(postHandshakeMap, blockSize = 128))
        val peerInfo = state.awaitReady()
        assertEquals(listOf("largeBlob", "prf"), peerInfo.extensions)
        assertEquals(true, peerInfo.options?.userVerification)

        // First CTAP command: verify UPDATE (0x02) frame arriving first is ignored cleanly.
        val firstRespDeferred = async { state.transact(byteArrayOf(0x02, 0xA0.toByte())) }
        while (sentFrames.size < 2) kotlinx.coroutines.yield()
        assertArrayEquals(byteArrayOf(0x01, 0x02, 0xA0.toByte()), peer.decrypt(sentFrames[1]))

        val updateFrame = byteArrayOf(0x02) + CBORObject.NewMap().apply { set(1, CBORObject.FromObject(byteArrayOf(1, 2, 3))) }.EncodeToBytes()
        state.onMessage(peer.encryptWithBlockSize(updateFrame, blockSize = 64))

        // Reply with a real CTAP status=0x01 error to prove byte 0 is NOT mistakenly stripped!
        val ctapErrorPayload = byteArrayOf(0x01, 0xAA.toByte(), 0xBB.toByte())
        state.onMessage(peer.encryptWithBlockSize(byteArrayOf(0x01) + ctapErrorPayload, blockSize = 64))
        assertArrayEquals(ctapErrorPayload, firstRespDeferred.await())

        // Second sequential CTAP command (e.g. authenticatorLargeBlobs 0x0C) works over the same tunnel.
        val secondRespDeferred = async { state.transact(byteArrayOf(0x0C, 0xA1.toByte())) }
        while (sentFrames.size < 3) kotlinx.coroutines.yield()
        assertArrayEquals(byteArrayOf(0x01, 0x0C, 0xA1.toByte()), peer.decrypt(sentFrames[2]))
        val secondPayload = byteArrayOf(0x00, 0xA1.toByte(), 0x01, 0x42, 0xDE.toByte(), 0xAD.toByte())
        state.onMessage(peer.encryptWithBlockSize(byteArrayOf(0x01) + secondPayload, blockSize = 64))
        assertArrayEquals(secondPayload, secondRespDeferred.await())

        // Graceful SHUTDOWN emits encrypted [0x00].
        state.sendShutdown()
        assertEquals(4, sentFrames.size)
        assertArrayEquals(byteArrayOf(0x00), peer.decrypt(sentFrames[3]))
    }

    @Test fun tamperedServerHelloTagIsRejected() = runBlocking {
        val staticKey = generateEcKeyPair()
        val psk = ByteArray(32) { 0x44 }
        val sentFrames = ArrayList<ByteArray>()
        val state = HybridClientTunnelState(staticKey, sendRaw = { sentFrames += it }, log = {})

        state.onSocketConnected(psk)
        val (serverHello, _) = performAuthenticatorHandshake(
            CryptoHelper.uncompress(staticKey.first),
            psk,
            sentFrames[0],
        )
        val tampered = serverHello.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 0xFF).toByte() }
        state.onMessage(tampered)

        val ex = assertThrows(RequestHandlingException::class.java) {
            runBlocking { state.awaitReady() }
        }
        assertNotNull(ex)
    }

    @Test fun revisionZeroTrailingZeroPaddedPostHandshakeUsesUntypedCtapFraming() = runBlocking {
        val staticKey = generateEcKeyPair()
        val psk = ByteArray(32) { 0x55 }
        val sentFrames = ArrayList<ByteArray>()
        val state = HybridClientTunnelState(staticKey, sendRaw = { sentFrames += it }, log = {})

        state.onSocketConnected(psk)
        val (serverHello, peer) = performAuthenticatorHandshake(
            CryptoHelper.uncompress(staticKey.first),
            psk,
            sentFrames[0],
        )
        state.onMessage(serverHello)

        val getInfoBytes = AuthenticatorGetInfoResponse(
            versions = listOf("FIDO_2_0"),
            extensions = listOf("largeBlob"),
            aaguid = ByteArray(16) { 0x55 },
        ).encodePayload()
        val mapBytes = CBORObject.NewMap().apply {
            set(1, CBORObject.FromObject(getInfoBytes))
        }.EncodeToBytes()
        val padded = mapBytes + ByteArray(12) { 0x00 }
        // Non-zero trailing garbage must be rejected.
        assertNull(HybridClientTunnelState.decodePostHandshakeCbor(mapBytes + byteArrayOf(0x00, 0x01)))

        state.onMessage(peer.encryptWithBlockSize(padded, blockSize = 32))
        val peerInfo = state.awaitReady()
        assertEquals(listOf("largeBlob"), peerInfo.extensions)

        // Revision-0 sends raw CTAP bytes (no 0x01 prefix) and treats leading 0x00 response as CTAP2_OK, not SHUTDOWN!
        val ctapCmd = byteArrayOf(0x02, 0xA0.toByte())
        val respDeferred = async { state.transact(ctapCmd) }
        while (sentFrames.size < 2) kotlinx.coroutines.yield()
        assertArrayEquals(ctapCmd, peer.decrypt(sentFrames[1]))

        val ctapOkResp = byteArrayOf(0x00, 0xA1.toByte(), 0x01, 0x02)
        state.onMessage(peer.encryptWithBlockSize(ctapOkResp, blockSize = 32))
        assertArrayEquals(ctapOkResp, respDeferred.await())

        // Revision-0 does not emit a typed SHUTDOWN frame on close.
        state.sendShutdown()
        assertEquals(2, sentFrames.size)
    }
}
