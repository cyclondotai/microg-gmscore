/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.protocol

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream

/** The peer sent something that isn't CastV2. */
class CastProtocolException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** A `CastMessage` with either a text or a binary payload. */
class CastMessage private constructor(
    val sourceId: String,
    val destinationId: String,
    val namespace: String,
    val payloadUtf8: String?,
    val payloadBinary: ByteArray?
) {
    constructor(sourceId: String, destinationId: String, namespace: String, payload: String) : this(sourceId, destinationId, namespace, payload, null)
    constructor(sourceId: String, destinationId: String, namespace: String, payload: ByteArray) : this(sourceId, destinationId, namespace, null, payload)

    fun encode(): ByteArray = ProtoWriter().apply {
        varint(FIELD_PROTOCOL_VERSION, PROTOCOL_VERSION_CASTV2_1_0)
        string(FIELD_SOURCE_ID, sourceId)
        string(FIELD_DESTINATION_ID, destinationId)
        string(FIELD_NAMESPACE, namespace)
        if (payloadBinary != null) {
            varint(FIELD_PAYLOAD_TYPE, PAYLOAD_TYPE_BINARY)
            bytes(FIELD_PAYLOAD_BINARY, payloadBinary)
        } else {
            varint(FIELD_PAYLOAD_TYPE, PAYLOAD_TYPE_STRING)
            string(FIELD_PAYLOAD_UTF8, payloadUtf8.orEmpty())
        }
    }.toByteArray()

    override fun toString(): String =
        "CastMessage($sourceId -> $destinationId, $namespace, ${payloadUtf8?.let { "${it.length} chars" } ?: "${payloadBinary?.size} bytes"})"

    companion object {
        private const val FIELD_PROTOCOL_VERSION = 1
        private const val FIELD_SOURCE_ID = 2
        private const val FIELD_DESTINATION_ID = 3
        private const val FIELD_NAMESPACE = 4
        private const val FIELD_PAYLOAD_TYPE = 5
        private const val FIELD_PAYLOAD_UTF8 = 6
        private const val FIELD_PAYLOAD_BINARY = 7

        private const val PROTOCOL_VERSION_CASTV2_1_0 = 0L
        private const val PAYLOAD_TYPE_STRING = 0L
        private const val PAYLOAD_TYPE_BINARY = 1L

        @Throws(CastProtocolException::class)
        fun decode(data: ByteArray): CastMessage {
            var sourceId: String? = null
            var destinationId: String? = null
            var namespace: String? = null
            var payloadType = -1L
            var payloadUtf8: String? = null
            var payloadBinary: ByteArray? = null
            ProtoReader(data).forEachField { field, reader ->
                when (field) {
                    FIELD_SOURCE_ID -> sourceId = reader.string()
                    FIELD_DESTINATION_ID -> destinationId = reader.string()
                    FIELD_NAMESPACE -> namespace = reader.string()
                    FIELD_PAYLOAD_TYPE -> payloadType = reader.varint()
                    FIELD_PAYLOAD_UTF8 -> payloadUtf8 = reader.string()
                    FIELD_PAYLOAD_BINARY -> payloadBinary = reader.bytes()
                    else -> reader.skip()
                }
            }
            val source = sourceId ?: throw CastProtocolException("Message without source_id")
            val destination = destinationId ?: throw CastProtocolException("Message without destination_id")
            val ns = namespace ?: throw CastProtocolException("Message without namespace")
            return when (payloadType) {
                PAYLOAD_TYPE_STRING -> CastMessage(source, destination, ns, payloadUtf8.orEmpty())
                PAYLOAD_TYPE_BINARY -> CastMessage(source, destination, ns, payloadBinary ?: ByteArray(0))
                else -> throw CastProtocolException("Message with payload_type $payloadType")
            }
        }
    }
}

/** The messages exchanged on [CastNamespaces.DEVICE_AUTH]. */
object DeviceAuthMessage {
    const val SIGNATURE_RSASSA_PKCS1V15 = 1
    const val SIGNATURE_RSASSA_PSS = 2
    const val HASH_SHA1 = 0
    const val HASH_SHA256 = 1

    private const val FIELD_CHALLENGE = 1
    private const val FIELD_RESPONSE = 2
    private const val FIELD_ERROR = 3

    class Challenge(
        val signatureAlgorithm: Int = SIGNATURE_RSASSA_PKCS1V15,
        val senderNonce: ByteArray = ByteArray(0),
        val hashAlgorithm: Int = HASH_SHA256
    ) {
        fun encode(): ByteArray = ProtoWriter().apply {
            bytes(FIELD_CHALLENGE, ProtoWriter().apply {
                varint(1, signatureAlgorithm.toLong())
                if (senderNonce.isNotEmpty()) bytes(2, senderNonce)
                varint(3, hashAlgorithm.toLong())
            }.toByteArray())
        }.toByteArray()
    }

    class Response(
        val signature: ByteArray = ByteArray(0),
        val clientAuthCertificate: ByteArray = ByteArray(0),
        val intermediateCertificates: List<ByteArray> = emptyList(),
        val signatureAlgorithm: Int = SIGNATURE_RSASSA_PKCS1V15,
        val senderNonce: ByteArray = ByteArray(0),
        val hashAlgorithm: Int = HASH_SHA1,
        val crl: ByteArray = ByteArray(0)
    ) {
        fun encode(): ByteArray = ProtoWriter().apply {
            bytes(FIELD_RESPONSE, ProtoWriter().apply {
                bytes(1, signature)
                bytes(2, clientAuthCertificate)
                intermediateCertificates.forEach { bytes(3, it) }
                varint(4, signatureAlgorithm.toLong())
                if (senderNonce.isNotEmpty()) bytes(5, senderNonce)
                varint(6, hashAlgorithm.toLong())
                if (crl.isNotEmpty()) bytes(7, crl)
            }.toByteArray())
        }.toByteArray()
    }

    class Error(val errorType: Int) {
        fun encode(): ByteArray = ProtoWriter().apply {
            bytes(FIELD_ERROR, ProtoWriter().apply { varint(1, errorType.toLong()) }.toByteArray())
        }.toByteArray()
    }

    /** Returns a [Challenge], [Response] or [Error]. */
    @Throws(CastProtocolException::class)
    fun decode(data: ByteArray): Any {
        var result: Any? = null
        ProtoReader(data).forEachField { field, reader ->
            when (field) {
                FIELD_CHALLENGE -> result = decodeChallenge(reader.bytes())
                FIELD_RESPONSE -> result = decodeResponse(reader.bytes())
                FIELD_ERROR -> result = decodeError(reader.bytes())
                else -> reader.skip()
            }
        }
        return result ?: throw CastProtocolException("Empty device auth message")
    }

    private fun decodeChallenge(data: ByteArray): Challenge {
        var signatureAlgorithm = SIGNATURE_RSASSA_PKCS1V15
        var senderNonce = ByteArray(0)
        var hashAlgorithm = HASH_SHA1
        ProtoReader(data).forEachField { field, reader ->
            when (field) {
                1 -> signatureAlgorithm = reader.varint().toInt()
                2 -> senderNonce = reader.bytes()
                3 -> hashAlgorithm = reader.varint().toInt()
                else -> reader.skip()
            }
        }
        return Challenge(signatureAlgorithm, senderNonce, hashAlgorithm)
    }

    private fun decodeResponse(data: ByteArray): Response {
        var signature = ByteArray(0)
        var clientAuthCertificate = ByteArray(0)
        val intermediateCertificates = arrayListOf<ByteArray>()
        var signatureAlgorithm = SIGNATURE_RSASSA_PKCS1V15
        var senderNonce = ByteArray(0)
        var hashAlgorithm = HASH_SHA1
        var crl = ByteArray(0)
        ProtoReader(data).forEachField { field, reader ->
            when (field) {
                1 -> signature = reader.bytes()
                2 -> clientAuthCertificate = reader.bytes()
                3 -> intermediateCertificates.add(reader.bytes())
                4 -> signatureAlgorithm = reader.varint().toInt()
                5 -> senderNonce = reader.bytes()
                6 -> hashAlgorithm = reader.varint().toInt()
                7 -> crl = reader.bytes()
                else -> reader.skip()
            }
        }
        return Response(signature, clientAuthCertificate, intermediateCertificates, signatureAlgorithm, senderNonce, hashAlgorithm, crl)
    }

    private fun decodeError(data: ByteArray): Error {
        var errorType = 0
        ProtoReader(data).forEachField { field, reader -> if (field == 1) errorType = reader.varint().toInt() else reader.skip() }
        return Error(errorType)
    }
}

/** Each message is preceded by its length as a 32 bit big-endian integer. */
object CastFraming {
    const val MAX_MESSAGE_LENGTH = 65536
    private const val HEADER_LENGTH = 4

    /** The length prefix and body in one array, so that they are written at once. */
    fun frame(body: ByteArray): ByteArray {
        val frame = ByteArray(HEADER_LENGTH + body.size)
        for (i in 0 until HEADER_LENGTH) frame[i] = (body.size ushr (8 * (HEADER_LENGTH - 1 - i))).toByte()
        System.arraycopy(body, 0, frame, HEADER_LENGTH, body.size)
        return frame
    }

    /**
     * Reads the body of the next frame, without ever allocating more than [MAX_MESSAGE_LENGTH] bytes for it.
     *
     * @throws java.io.EOFException when the stream ended
     * @throws CastProtocolException when the frame is too large; there is no way to continue after that
     */
    @Throws(IOException::class)
    fun readFrame(input: InputStream): ByteArray {
        val data = input as? DataInputStream ?: DataInputStream(input)
        val length = data.readInt()
        if (length < 0 || length > MAX_MESSAGE_LENGTH) {
            throw CastProtocolException("Frame of ${length.toLong() and 0xffffffffL} bytes exceeds the limit of $MAX_MESSAGE_LENGTH")
        }
        return ByteArray(length).also { data.readFully(it) }
    }
}

object CastNamespaces {
    const val CONNECTION = "urn:x-cast:com.google.cast.tp.connection"
    const val HEARTBEAT = "urn:x-cast:com.google.cast.tp.heartbeat"
    const val DEVICE_AUTH = "urn:x-cast:com.google.cast.tp.deviceauth"
    const val RECEIVER = "urn:x-cast:com.google.cast.receiver"
    const val RECEIVER_DISCOVERY = "urn:x-cast:com.google.cast.receiver.discovery"
    const val SETUP = "urn:x-cast:com.google.cast.setup"
    const val MULTIZONE = "urn:x-cast:com.google.cast.multizone"
    const val MEDIA = "urn:x-cast:com.google.cast.media"

    const val MAX_LENGTH = 128

    private const val TRANSPORT_PREFIX = "urn:x-cast:com.google.cast.tp"
    private val RESERVED = setOf(
        RECEIVER, SETUP, MULTIZONE,
        "urn:x-cast:com.google.cast.receiver.debug",
        "urn:x-cast:com.google.cast.resource",
        "urn:x-cast:com.google.cast.system",
        "urn:x-cast:com.google.cast.webrtc"
    )

    /** Whether apps may use the namespace, i.e. it is not one that Google Play Services itself uses to control the receiver. */
    @JvmStatic
    fun isUsableByApps(namespace: String?): Boolean =
        !namespace.isNullOrEmpty() && namespace.length <= MAX_LENGTH && !namespace.startsWith(TRANSPORT_PREFIX) && namespace !in RESERVED
}

internal class ProtoWriter {
    private val out = ByteArrayOutputStream()

    fun varint(field: Int, value: Long) {
        writeVarint((field.toLong() shl 3) or ProtoReader.WIRE_VARINT.toLong())
        writeVarint(value)
    }

    fun string(field: Int, value: String) = bytes(field, value.toByteArray(Charsets.UTF_8))

    fun bytes(field: Int, value: ByteArray) {
        writeVarint((field.toLong() shl 3) or ProtoReader.WIRE_LENGTH_DELIMITED.toLong())
        writeVarint(value.size.toLong())
        out.write(value, 0, value.size)
    }

    private fun writeVarint(value: Long) {
        var rest = value
        while (rest and 0x7fL.inv() != 0L) {
            out.write((rest and 0x7f).toInt() or 0x80)
            rest = rest ushr 7
        }
        out.write(rest.toInt())
    }

    fun toByteArray(): ByteArray = out.toByteArray()
}

internal class ProtoReader(private val data: ByteArray) {
    private var position = 0
    private var wireType = 0

    /** [block] must consume the value of each field, see [skip]. */
    inline fun forEachField(block: (field: Int, reader: ProtoReader) -> Unit) {
        while (hasMore()) block(nextField(), this)
    }

    fun hasMore(): Boolean = position < data.size

    fun nextField(): Int {
        val tag = readVarint()
        wireType = (tag and 7).toInt()
        val field = tag ushr 3
        if (field < 1 || field > MAX_FIELD) throw CastProtocolException("Invalid field number $field")
        return field.toInt()
    }

    fun varint(): Long {
        if (wireType != WIRE_VARINT) throw CastProtocolException("Expected varint, found wire type $wireType")
        return readVarint()
    }

    fun bytes(): ByteArray {
        if (wireType != WIRE_LENGTH_DELIMITED) throw CastProtocolException("Expected bytes, found wire type $wireType")
        val length = readVarint()
        val start = position
        advance(length)
        return data.copyOfRange(start, position)
    }

    fun string(): String = String(bytes(), Charsets.UTF_8)

    fun skip() = when (wireType) {
        WIRE_VARINT -> { readVarint(); Unit }
        WIRE_FIXED64 -> advance(8)
        WIRE_LENGTH_DELIMITED -> advance(readVarint())
        WIRE_FIXED32 -> advance(4)
        else -> throw CastProtocolException("Unsupported wire type $wireType")
    }

    private fun advance(length: Long) {
        if (length < 0 || length > data.size - position) throw CastProtocolException("Truncated field")
        position += length.toInt()
    }

    private fun readVarint(): Long {
        var result = 0L
        var shift = 0
        while (shift < 64) {
            if (position >= data.size) throw CastProtocolException("Truncated varint")
            val byte = data[position++].toInt()
            result = result or ((byte and 0x7f).toLong() shl shift)
            if (byte and 0x80 == 0) return result
            shift += 7
        }
        throw CastProtocolException("Varint is too long")
    }

    companion object {
        const val WIRE_VARINT = 0
        const val WIRE_FIXED64 = 1
        const val WIRE_LENGTH_DELIMITED = 2
        const val WIRE_FIXED32 = 5
        private const val MAX_FIELD = (1 shl 29) - 1
    }
}
