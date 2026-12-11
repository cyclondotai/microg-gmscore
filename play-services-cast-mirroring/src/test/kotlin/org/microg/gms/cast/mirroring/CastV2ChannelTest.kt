/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.mirroring

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class CastV2ChannelTest {
    private fun bytes(vararg parts: Any) = parts.fold(byteArrayOf()) { bytes, part -> bytes + if (part is String) part.toByteArray() else byteArrayOf((part as Int).toByte()) }
    private val ping = bytes(0x08, 0, 0x12, 1, "s", 0x1a, 1, "d", 0x22, 2, "ns", 0x28, 0, 0x32, 2, "{}")

    @Test
    fun encodes() {
        assertArrayEquals(ping, CastV2Codec.encode(CastV2Message("s", "d", "ns", "{}")))
    }

    @Test
    fun decodesWhatItEncodes() {
        val payload = "{\"name\":\"Küche\"}".repeat(1000)
        val message = CastV2Codec.decode(CastV2Codec.encode(CastV2Message("sender-0", "receiver-0", "urn:x-cast:x", payload)))!!
        assertEquals("sender-0", message.source)
        assertEquals("receiver-0", message.destination)
        assertEquals("urn:x-cast:x", message.namespace)
        assertEquals(payload, message.payload)
    }

    @Test
    fun ignoresUnknownFields() {
        // A number, 8 bytes, bytes and 4 bytes in the fields 8 to 11.
        val message = CastV2Codec.decode(ping + bytes(0x40, 0xff, 1, 0x49, 1, 2, 3, 4, 5, 6, 7, 8, 0x52, 1, "x", 0x5d, 1, 2, 3, 4))!!
        assertEquals("{}", message.payload)
    }

    @Test
    fun ignoresBinaryMessages() {
        assertNull(CastV2Codec.decode(bytes(0x08, 0, 0x12, 1, "s", 0x1a, 1, "d", 0x22, 2, "ns", 0x28, 1, 0x3a, 2, 7, 7)))
    }

    @Test
    fun rejectsMalformedMessages() {
        for (size in listOf(1, 3, 4, 6, 7)) assertThrows(IOException::class.java) { CastV2Codec.decode(ping.copyOf(size)) }
        assertThrows(IOException::class.java) { CastV2Codec.decode(bytes(0x12, 0xff, 0xff, 0xff, 0xff, 0x0f)) }
        assertThrows(IOException::class.java) { CastV2Codec.decode(bytes(0x12, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 1)) }
        assertThrows(IOException::class.java) { CastV2Codec.decode(bytes(0x13)) }
    }
}
