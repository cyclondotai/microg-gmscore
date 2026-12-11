/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream

class CastV2ProtoTest {
    private fun bytes(vararg parts: Any): ByteArray = ByteArrayOutputStream().apply {
        for (part in parts) {
            when (part) {
                is Int -> write(part)
                is String -> write(part.toByteArray(Charsets.UTF_8))
                is ByteArray -> write(part)
            }
        }
    }.toByteArray()

    @Test
    fun `text message has the exact wire format`() {
        val expected = bytes(0x08, 0, 0x12, 2, "s0", 0x1a, 2, "r0", 0x22, 2, "ns", 0x28, 0, 0x32, 6, "€\"}x")
        val actual = CastMessage("s0", "r0", "ns", "€\"}x").encode()
        assertArrayEquals(expected, actual)
        val decoded = CastMessage.decode(actual)
        assertEquals("s0", decoded.sourceId)
        assertEquals("r0", decoded.destinationId)
        assertEquals("ns", decoded.namespace)
        assertEquals("€\"}x", decoded.payloadUtf8)
        assertNull(decoded.payloadBinary)
    }

    @Test
    fun `binary message has the exact wire format`() {
        val payload = byteArrayOf(0, -1, 0x7f, -128)
        val expected = bytes(0x08, 0, 0x12, 2, "s0", 0x1a, 2, "r0", 0x22, 2, "ns", 0x28, 1, 0x3a, 4, payload)
        val actual = CastMessage("s0", "r0", "ns", payload).encode()
        assertArrayEquals(expected, actual)
        val decoded = CastMessage.decode(actual)
        assertArrayEquals(payload, decoded.payloadBinary)
        assertNull(decoded.payloadUtf8)
    }

    @Test
    fun `long text with characters of all lengths survives`() {
        val text = "aé€😀".repeat(5000)
        assertEquals(text, CastMessage.decode(CastMessage("sender-0", "*", CastNamespaces.MEDIA, text).encode()).payloadUtf8)
    }

    @Test
    fun `empty payloads are present`() {
        assertEquals("", CastMessage.decode(CastMessage("a", "b", "c", "").encode()).payloadUtf8)
        assertArrayEquals(ByteArray(0), CastMessage.decode(CastMessage("a", "b", "c", ByteArray(0)).encode()).payloadBinary)
    }

    @Test
    fun `unknown fields are skipped`() {
        val unknown = bytes(0x40, 1, 0x48, 0xff, 0x01, 0x51, ByteArray(8), 0x5a, 3, "abc", 0x65, ByteArray(4))
        assertEquals("text", CastMessage.decode(bytes(unknown, CastMessage("a", "b", "c", "text").encode(), unknown)).payloadUtf8)
    }

    @Test
    fun `invalid messages are rejected`() {
        val valid = CastMessage("source", "destination", "namespace", "payload").encode()
        val invalid = listOf(
            ByteArray(0),
            valid.copyOf(valid.size - 1),
            bytes(0x12, 1, "s", 0x1a, 1, "d", 0x28, 0), // No namespace
            bytes(0x12, 1, "s", 0x1a, 1, "d", 0x22, 1, "n"), // No payload type
            bytes(0x12, 1, "s", 0x1a, 1, "d", 0x22, 1, "n", 0x28, 2), // Unknown payload type
            bytes(0x12, 0xff, 0xff, 0xff, 0xff, 0x0f), // Too long
            bytes(0x12, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0x01), // Negative length
            ByteArray(20) { -1 }, // Endless varint
            bytes(0x13, 0x14), // Groups
            bytes(0x10, 1), // Wrong type
            bytes(0x00, 0)
        )
        invalid.forEach { assertThrows(it.contentToString(), CastProtocolException::class.java) { CastMessage.decode(it) } }
    }

    @Test
    fun `frame starts with big-endian length`() {
        val frame = CastFraming.frame(ByteArray(0x1234) { 7 })
        assertEquals(0x1234 + 4, frame.size)
        assertArrayEquals(byteArrayOf(0, 0, 0x12, 0x34, 7), frame.copyOf(5))
        val input = bytes(frame, CastFraming.frame(byteArrayOf(1, 2)), CastFraming.frame(ByteArray(0))).inputStream()
        assertEquals(0x1234, CastFraming.readFrame(input).size)
        assertArrayEquals(byteArrayOf(1, 2), CastFraming.readFrame(input))
        assertEquals(0, CastFraming.readFrame(input).size)
        assertThrows(EOFException::class.java) { CastFraming.readFrame(input) }
    }

    @Test
    fun `frame of 64 KiB is accepted but not a larger one`() {
        assertEquals(65536, CastFraming.MAX_MESSAGE_LENGTH)
        assertEquals(65536, CastFraming.readFrame(CastFraming.frame(ByteArray(65536)).inputStream()).size)

        for (length in listOf(65537, 0x00ffffff, Int.MAX_VALUE, -1, Int.MIN_VALUE)) {
            val header = bytes(length ushr 24, length ushr 16, length ushr 8, length)
            var read = 0
            val endless = object : InputStream() {
                override fun read(): Int = if (read < 4) header[read++].toInt() and 0xff else 0.also { read++ }
            }
            assertThrows(CastProtocolException::class.java) { CastFraming.readFrame(endless) }
            assertEquals("Body of $length bytes must not be read", 4, read)
        }
    }

    @Test
    fun `truncated frame is the end of the stream`() {
        assertThrows(EOFException::class.java) { CastFraming.readFrame(bytes(0, 0).inputStream()) }
        assertThrows(EOFException::class.java) { CastFraming.readFrame(bytes(0, 0, 0, 5, "abc").inputStream()) }
    }

    @Test
    fun `device auth messages survive`() {
        val nonce = ByteArray(16) { it.toByte() }
        assertArrayEquals(bytes(0x0a, 22, 0x08, 1, 0x12, 16, nonce, 0x18, 1), DeviceAuthMessage.Challenge(senderNonce = nonce).encode())
        val challenge = DeviceAuthMessage.decode(DeviceAuthMessage.Challenge(senderNonce = nonce).encode()) as DeviceAuthMessage.Challenge
        assertEquals(DeviceAuthMessage.SIGNATURE_RSASSA_PKCS1V15, challenge.signatureAlgorithm)
        assertEquals(DeviceAuthMessage.HASH_SHA256, challenge.hashAlgorithm)
        assertArrayEquals(nonce, challenge.senderNonce)

        val response = DeviceAuthMessage.decode(
            DeviceAuthMessage.Response(byteArrayOf(1), byteArrayOf(2), listOf(byteArrayOf(3), byteArrayOf(4)), 2, nonce, 1, byteArrayOf(5)).encode()
        ) as DeviceAuthMessage.Response
        assertArrayEquals(byteArrayOf(1), response.signature)
        assertArrayEquals(byteArrayOf(2), response.clientAuthCertificate)
        assertEquals(listOf(3, 4), response.intermediateCertificates.map { it.single().toInt() })
        assertEquals(2, response.signatureAlgorithm)
        assertArrayEquals(nonce, response.senderNonce)
        assertEquals(1, response.hashAlgorithm)
        assertArrayEquals(byteArrayOf(5), response.crl)

        // The defaults are those of receivers that do not know the fields yet
        val old = DeviceAuthMessage.decode(bytes(0x12, 6, 0x0a, 1, 9, 0x12, 1, 8)) as DeviceAuthMessage.Response
        assertEquals(DeviceAuthMessage.SIGNATURE_RSASSA_PKCS1V15, old.signatureAlgorithm)
        assertEquals(DeviceAuthMessage.HASH_SHA1, old.hashAlgorithm)
        assertEquals(0, old.senderNonce.size)

        assertEquals(1, (DeviceAuthMessage.decode(DeviceAuthMessage.Error(1).encode()) as DeviceAuthMessage.Error).errorType)
        assertThrows(CastProtocolException::class.java) { DeviceAuthMessage.decode(ByteArray(0)) }
    }

    @Test
    fun `apps can not use namespaces that control the receiver`() {
        listOf(
            CastNamespaces.CONNECTION, CastNamespaces.HEARTBEAT, CastNamespaces.DEVICE_AUTH, CastNamespaces.RECEIVER, CastNamespaces.SETUP,
            CastNamespaces.MULTIZONE, "urn:x-cast:com.google.cast.tp.other", "", null, "urn:x-cast:" + "a".repeat(118)
        ).forEach { assertFalse(it, CastNamespaces.isUsableByApps(it)) }
        listOf(CastNamespaces.MEDIA, "urn:x-cast:com.example", "urn:x-cast:" + "a".repeat(117)).forEach { assertTrue(it, CastNamespaces.isUsableByApps(it)) }
    }
}
