/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.time

import android.os.SystemClock
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.security.SecureRandom

/**
 * A simple SNTP client (RFC 4330) that measures with the elapsed realtime clock, so the phone's wall clock never
 * enters the result. The request carries a random transmit timestamp that the server has to echo, and the socket is
 * connected, so only that server's answer to this request is accepted.
 */
internal class SntpClient(
    private val elapsedRealtime: () -> Long = SystemClock::elapsedRealtime,
    private val random: SecureRandom = SecureRandom(),
) {
    /** One exchange with [address]; null when the answer is not usable. Blocks for at most [timeoutMillis]. */
    @Throws(IOException::class)
    fun requestTime(address: InetAddress, port: Int = NTP_PORT, timeoutMillis: Int = DEFAULT_TIMEOUT_MILLIS): TimeAnchor? =
        DatagramSocket().use { socket ->
            socket.soTimeout = timeoutMillis
            socket.connect(address, port)
            val nonce = ByteArray(8).also(random::nextBytes)
            val request = ByteArray(NTP_PACKET_SIZE)
            request[0] = ((NTP_VERSION shl 3) or NTP_MODE_CLIENT).toByte()
            nonce.copyInto(request, TRANSMIT_OFFSET)
            val requestTicks = elapsedRealtime()
            socket.send(DatagramPacket(request, request.size))
            val buffer = ByteArray(MAX_RESPONSE_SIZE)
            val response = DatagramPacket(buffer, buffer.size)
            socket.receive(response)
            val responseTicks = elapsedRealtime()
            parseResponse(buffer, response.length, nonce, requestTicks, responseTicks)
        }

    companion object {
        const val NTP_PORT = 123
        const val DEFAULT_TIMEOUT_MILLIS = 5_000
        const val NTP_PACKET_SIZE = 48
        private const val MAX_RESPONSE_SIZE = 512
        private const val NTP_VERSION = 4
        private const val NTP_MODE_CLIENT = 3
        private const val NTP_MODE_SERVER = 4
        private const val NTP_LEAP_UNSYNCHRONIZED = 3
        private const val ROOT_DELAY_OFFSET = 4
        private const val ROOT_DISPERSION_OFFSET = 8
        private const val ORIGINATE_OFFSET = 24
        private const val RECEIVE_OFFSET = 32
        const val TRANSMIT_OFFSET = 40

        /** Seconds from the NTP era 0 origin (1900-01-01) to the Unix epoch. */
        private const val NTP_TO_UNIX_SECONDS = 2_208_988_800L

        /**
         * The time at [responseTicks] from a server answer, with an error bound of half the network delay, half the
         * server's root delay, its root dispersion and 1 ms of timestamp resolution.
         */
        fun parseResponse(packet: ByteArray, length: Int, nonce: ByteArray, requestTicks: Long, responseTicks: Long): TimeAnchor? {
            if (length < NTP_PACKET_SIZE) return null
            val leap = (packet[0].toInt() shr 6) and 3
            val mode = packet[0].toInt() and 7
            val stratum = packet[1].toInt() and 0xff
            if (leap == NTP_LEAP_UNSYNCHRONIZED || mode != NTP_MODE_SERVER || stratum !in 1..15) return null
            if (!packet.copyOfRange(ORIGINATE_OFFSET, ORIGINATE_OFFSET + 8).contentEquals(nonce)) return null
            val receive = readTimestamp(packet, RECEIVE_OFFSET) ?: return null
            val transmit = readTimestamp(packet, TRANSMIT_OFFSET) ?: return null
            val roundTrip = responseTicks - requestTicks
            if (roundTrip < 0) return null
            val delay = (roundTrip - (transmit - receive).coerceAtLeast(0)).coerceAtLeast(0)
            val error = delay / 2 + readShortFormatMillis(packet, ROOT_DELAY_OFFSET) / 2 +
                    readShortFormatMillis(packet, ROOT_DISPERSION_OFFSET) + 1
            return TimeAnchor(transmit + delay / 2, responseTicks, error, TimeAnchor.SOURCE_SNTP)
        }

        /** An NTP timestamp as Unix epoch milliseconds; null for the all-zero "unknown" timestamp. */
        private fun readTimestamp(packet: ByteArray, offset: Int): Long? {
            val seconds = readUnsigned32(packet, offset)
            val fraction = readUnsigned32(packet, offset + 4)
            if (seconds == 0L && fraction == 0L) return null
            // Timestamps with the top bit clear are in NTP era 1, which starts in 2036.
            val eraSeconds = if ((seconds and 0x8000_0000L) == 0L) seconds + 0x1_0000_0000L else seconds
            return (eraSeconds - NTP_TO_UNIX_SECONDS) * 1000L + (fraction * 1000L ushr 32)
        }

        /** An NTP short format (16.16 fixed point seconds) value in milliseconds. */
        private fun readShortFormatMillis(packet: ByteArray, offset: Int): Long = readUnsigned32(packet, offset) * 1000L ushr 16

        private fun readUnsigned32(packet: ByteArray, offset: Int): Long =
            ((packet[offset].toLong() and 0xff) shl 24) or ((packet[offset + 1].toLong() and 0xff) shl 16) or
                    ((packet[offset + 2].toLong() and 0xff) shl 8) or (packet[offset + 3].toLong() and 0xff)
    }
}
