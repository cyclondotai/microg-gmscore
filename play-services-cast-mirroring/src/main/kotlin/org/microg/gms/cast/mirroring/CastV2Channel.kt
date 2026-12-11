/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.mirroring

import com.google.android.gms.cast.CastDevice
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.SocketFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread

/** A message with text. Mirroring needs no binary ones. */
internal class CastV2Message(val source: String, val destination: String, val namespace: String, val payload: String)

/** A connection to a receiver. Its methods block. */
internal interface CastV2Channel : Closeable {
    /** The messages of the receiver. Closed with an [IOException] when the connection is lost. */
    val messages: ReceiveChannel<CastV2Message>

    /** @throws IOException */
    fun send(message: CastV2Message)

    fun interface Factory {
        /** @throws IOException */
        fun open(device: CastDevice): CastV2Channel
    }
}

/** Speaks CastV2 over TLS. */
internal class TlsCastV2Channel private constructor(private val socket: SSLSocket) : CastV2Channel {
    private val received = Channel<CastV2Message>(Channel.UNLIMITED)
    override val messages: ReceiveChannel<CastV2Message> get() = received
    private val sendLock = Any()

    init {
        thread(name = "CastMirroringReceiver") {
            try {
                val input = DataInputStream(socket.inputStream)
                while (true) {
                    val size = input.readInt()
                    if (size !in 0..MAX_MESSAGE_SIZE) throw IOException("Message has $size bytes")
                    CastV2Codec.decode(ByteArray(size).also(input::readFully))?.let(received::trySend)
                }
            } catch (e: IOException) {
                received.close(e)
            } finally {
                close()
            }
        }
    }

    override fun send(message: CastV2Message) {
        val bytes = CastV2Codec.encode(message)
        val size = bytes.size
        val header = byteArrayOf((size shr 24).toByte(), (size shr 16).toByte(), (size shr 8).toByte(), size.toByte())
        synchronized(sendLock) {
            socket.outputStream.write(header + bytes)
            socket.outputStream.flush()
        }
    }

    override fun close() = try {
        socket.close()
    } catch (e: IOException) {
        // It is closed then.
    }

    companion object Factory : CastV2Channel.Factory {
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val MAX_MESSAGE_SIZE = 1 shl 16

        override fun open(device: CastDevice): CastV2Channel {
            val socket: Socket = (device.network?.socketFactory ?: SocketFactory.getDefault()).createSocket()
            try {
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(device.address, device.servicePort), CONNECT_TIMEOUT_MS)
                val tls = tlsContext.socketFactory.createSocket(socket, device.address, device.servicePort, true) as SSLSocket
                tls.soTimeout = CONNECT_TIMEOUT_MS
                tls.startHandshake()
                tls.soTimeout = 0
                return TlsCastV2Channel(tls)
            } catch (e: IOException) {
                socket.close()
                throw e
            }
        }

        /** Receivers have certificates they signed themselves. */
        private val tlsContext: SSLContext by lazy {
            val trustAll = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(trustAll), SecureRandom()) }
        }
    }
}

/** The protobuf message `CastMessage`, as far as text messages need it. */
internal object CastV2Codec {
    private const val FIELD_PROTOCOL_VERSION = 1
    private const val FIELD_SOURCE = 2
    private const val FIELD_DESTINATION = 3
    private const val FIELD_NAMESPACE = 4
    private const val FIELD_PAYLOAD_TYPE = 5
    private const val FIELD_PAYLOAD = 6
    private const val WIRE_VARINT = 0
    private const val WIRE_FIXED64 = 1
    private const val WIRE_BYTES = 2
    private const val WIRE_FIXED32 = 5

    fun encode(message: CastV2Message): ByteArray = ByteArrayOutputStream().apply {
        writeNumber(FIELD_PROTOCOL_VERSION, 0)
        writeText(FIELD_SOURCE, message.source)
        writeText(FIELD_DESTINATION, message.destination)
        writeText(FIELD_NAMESPACE, message.namespace)
        writeNumber(FIELD_PAYLOAD_TYPE, 0)
        writeText(FIELD_PAYLOAD, message.payload)
    }.toByteArray()

    private fun ByteArrayOutputStream.writeNumber(field: Int, value: Int) {
        writeVarint(field shl 3 or WIRE_VARINT)
        writeVarint(value)
    }

    private fun ByteArrayOutputStream.writeText(field: Int, value: String) {
        val bytes = value.toByteArray()
        writeVarint(field shl 3 or WIRE_BYTES)
        writeVarint(bytes.size)
        write(bytes)
    }

    private fun ByteArrayOutputStream.writeVarint(value: Int) {
        var rest = value
        while (rest >= 0x80) {
            write(rest and 0x7f or 0x80)
            rest = rest ushr 7
        }
        write(rest)
    }

    /**
     * @return `null` for a binary message
     * @throws IOException for anything else
     */
    fun decode(bytes: ByteArray): CastV2Message? {
        var position = 0
        fun readVarint(): Long {
            var value = 0L
            for (shift in 0 until 64 step 7) {
                val byte = bytes.getOrNull(position++)?.toInt() ?: throw IOException("Truncated message")
                value = value or ((byte and 0x7f).toLong() shl shift)
                if (byte and 0x80 == 0) return value
            }
            throw IOException("Malformed message")
        }

        fun skip(size: Long): Int {
            val start = position
            if (size < 0 || size > bytes.size - start) throw IOException("Truncated message")
            position += size.toInt()
            return start
        }

        val texts = mutableMapOf<Int, String>()
        while (position < bytes.size) {
            val tag = readVarint()
            val field = (tag ushr 3).toInt()
            when ((tag and 7).toInt()) {
                WIRE_VARINT -> readVarint()
                WIRE_FIXED64 -> skip(8)
                WIRE_BYTES -> {
                    val size = readVarint()
                    texts[field] = String(bytes, skip(size), size.toInt())
                }
                WIRE_FIXED32 -> skip(4)
                else -> throw IOException("Malformed message")
            }
        }
        val payload = texts[FIELD_PAYLOAD] ?: return null
        return CastV2Message(texts[FIELD_SOURCE].orEmpty(), texts[FIELD_DESTINATION].orEmpty(), texts[FIELD_NAMESPACE].orEmpty(), payload)
    }
}
