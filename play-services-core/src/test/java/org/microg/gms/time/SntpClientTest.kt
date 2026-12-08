/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.time

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.Instant
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class SntpClientTest {
    private val loopback = InetAddress.getLoopbackAddress()
    private val serverReceive = Instant.parse("2026-12-07T11:23:20.000Z").toEpochMilli()
    private val sockets = mutableListOf<DatagramSocket>()

    @After
    fun closeSockets() = sockets.forEach { it.close() }

    /** A one-shot NTP server on loopback that answers like a stratum 2 server, 20 ms after it received. */
    private fun server(answer: (request: ByteArray) -> ByteArray? = { response(it) }): DatagramSocket {
        val socket = DatagramSocket(0, loopback).also { sockets += it }
        thread(isDaemon = true) {
            val buffer = ByteArray(512)
            val packet = DatagramPacket(buffer, buffer.size)
            runCatching { socket.receive(packet) }.onFailure { return@thread }
            val request = buffer.copyOf(packet.length)
            answer(request)?.let { socket.send(DatagramPacket(it, it.size, packet.address, packet.port)) }
        }
        return socket
    }

    private fun response(
        request: ByteArray, leap: Int = 0, mode: Int = 4, stratum: Int = 2,
        originate: ByteArray = request.copyOfRange(40, 48), transmitMillis: Long? = serverReceive + 20,
    ): ByteArray {
        val packet = ByteArray(48)
        packet[0] = ((leap shl 6) or (4 shl 3) or mode).toByte()
        packet[1] = stratum.toByte()
        writeU32(packet, 4, 0x0666) // root delay ≈ 24.99 ms
        writeU32(packet, 8, 0x0333) // root dispersion ≈ 12.49 ms
        originate.copyInto(packet, 24)
        writeTimestamp(packet, 32, serverReceive)
        transmitMillis?.let { writeTimestamp(packet, 40, it) }
        return packet
    }

    private fun writeTimestamp(packet: ByteArray, offset: Int, unixMillis: Long) {
        writeU32(packet, offset, unixMillis / 1000 + 2_208_988_800L)
        writeU32(packet, offset + 4, ((unixMillis % 1000 shl 32) + 999) / 1000) // rounded up, so it reads back exactly
    }

    private fun writeU32(packet: ByteArray, offset: Int, value: Long) {
        for (i in 0 until 4) packet[offset + i] = (value ushr (24 - 8 * i)).toByte()
    }

    private fun clock(vararg ticks: Long): () -> Long {
        val queue = ArrayDeque(ticks.toList())
        return { queue.removeFirst() }
    }

    @Test
    fun anchorsTheServerTimeToTheResponseTicks() {
        var request: ByteArray? = null
        val socket = server { request = it; response(it) }
        val anchor = SntpClient(clock(1_000, 1_100)).requestTime(loopback, socket.localPort, 2_000)

        assertNotNull(anchor)
        anchor!!
        // 100 ms round trip, 20 ms at the server: 80 ms on the network, half of it after the server sent.
        assertEquals(serverReceive + 20 + 40, anchor.unixEpochMillis)
        assertEquals(1_100L, anchor.elapsedRealtimeMillis)
        assertEquals(40L + 24 / 2 + 12 + 1, anchor.errorMillis)
        assertEquals(TimeAnchor.SOURCE_SNTP, anchor.source)
        // The request is an NTPv4 client packet that does not reveal the phone's clock.
        assertEquals(0x23, request!![0].toInt())
        assertTrue(request!!.copyOfRange(0, 40).drop(1).all { it == 0.toByte() })
    }

    @Test
    fun answersWithAnotherOriginateAreIgnored() {
        val socket = server { response(it, originate = ByteArray(8) { 7 }) }
        assertNull(SntpClient(clock(1_000, 1_100)).requestTime(loopback, socket.localPort, 2_000))
    }

    @Test
    fun unsynchronizedOrKissOfDeathOrClientPacketsAreIgnored() {
        val nonce = ByteArray(8) { (it + 1).toByte() }
        val request = ByteArray(48).also { nonce.copyInto(it, 40) }
        fun parse(packet: ByteArray, length: Int = packet.size) = SntpClient.parseResponse(packet, length, nonce, 1_000, 1_100)

        assertNotNull(parse(response(request)))
        assertNull(parse(response(request, leap = 3)))
        assertNull(parse(response(request, stratum = 0)))
        assertNull(parse(response(request, stratum = 16)))
        assertNull(parse(response(request, mode = 3)))
        assertNull(parse(response(request, transmitMillis = null)))
        assertNull(parse(response(request), length = 47))
        assertNull(SntpClient.parseResponse(response(request), 48, nonce, 1_100, 1_000))
    }

    @Test
    fun serverTimeLongerThanTheRoundTripCountsAsNoDelay() {
        val nonce = ByteArray(8) { 9 }
        val request = ByteArray(48).also { nonce.copyInto(it, 40) }
        val anchor = SntpClient.parseResponse(response(request, transmitMillis = serverReceive + 500), 48, nonce, 1_000, 1_100)!!
        assertEquals(serverReceive + 500, anchor.unixEpochMillis)
        assertEquals(0L + 12 + 12 + 1, anchor.errorMillis)
    }

    @Test
    fun timestampsWithTheTopBitClearAreInEraOne() {
        val nonce = ByteArray(8) { 3 }
        val packet = response(ByteArray(48).also { nonce.copyInto(it, 40) })
        writeU32(packet, 32, 1)
        writeU32(packet, 36, 0)
        writeU32(packet, 40, 1)
        writeU32(packet, 44, 0)
        val anchor = SntpClient.parseResponse(packet, 48, nonce, 0, 0)!!
        assertEquals(Instant.parse("2036-02-07T06:28:17Z").toEpochMilli(), anchor.unixEpochMillis)
    }

    @Test
    fun aSilentServerTimesOut() {
        val socket = server { null }
        assertThrows(SocketTimeoutException::class.java) {
            SntpClient(clock(1_000, 1_100)).requestTime(loopback, socket.localPort, 200)
        }
    }

    @Test
    fun sourceTriesTheNextServerWhenOneFails() {
        val socket = server()
        val source = SntpTimeSource(
            servers = { listOf("unresolvable.invalid", "time.test", "time.test") },
            client = SntpClient(clock(1_000, 1_100)),
            resolve = { if (it == "time.test") loopback else throw UnknownHostException(it) },
            port = socket.localPort,
        )
        assertEquals(serverReceive + 60, source.read()!!.unixEpochMillis)
    }

    @Test
    fun sourceWithoutAnyAnswerHasNoTime() {
        val source = SntpTimeSource(servers = { listOf("a.invalid", "b.invalid") }, resolve = { throw UnknownHostException(it) })
        assertNull(source.read())
    }
}
