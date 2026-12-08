/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.contactkeys

import com.google.android.gms.contactkeys.E2eeAccountContactKeyParcelable
import com.google.android.gms.contactkeys.E2eeSelfKeyParcelable
import java.math.BigInteger
import java.security.MessageDigest
import java.util.Locale

/** A SHA-256 digest (32 bytes), compared by content. */
internal class Digest private constructor(private val bytes: ByteArray) {
    fun toByteArray(): ByteArray = bytes.copyOf()

    internal fun writeTo(target: ByteArray, offset: Int) = bytes.copyInto(target, offset)

    override fun equals(other: Any?) = other is Digest && other.bytes.contentEquals(bytes)
    override fun hashCode() = bytes.contentHashCode()
    override fun toString() = bytes.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    companion object {
        const val SIZE = 32

        fun of(data: ByteArray): Digest = Digest(MessageDigest.getInstance("SHA-256").digest(data))
        fun of(text: String): Digest = of(text.toByteArray(Charsets.UTF_8))

        /** The digest stored at [offset] of [source]. */
        fun read(source: ByteArray, offset: Int): Digest = Digest(source.copyOfRange(offset, offset + SIZE))
    }
}

/**
 * One key as the verification code carries it: SHA-256 of its account, device, owning app and key bytes. Strings are
 * hashed as UTF-8. The entry is the four digests in that order (128 bytes).
 */
internal class KeyHash(val accountId: Digest, val deviceId: Digest, val packageName: Digest, val key: Digest) {
    fun toByteArray(): ByteArray = ByteArray(SIZE).also {
        accountId.writeTo(it, 0)
        deviceId.writeTo(it, Digest.SIZE)
        packageName.writeTo(it, 2 * Digest.SIZE)
        key.writeTo(it, 3 * Digest.SIZE)
    }

    companion object {
        const val SIZE = 4 * Digest.SIZE

        fun of(ownerPackageName: String, deviceId: String, accountId: String, keyValue: ByteArray) =
            KeyHash(Digest.of(accountId), Digest.of(deviceId), Digest.of(ownerPackageName), Digest.of(keyValue))

        fun of(key: E2eeSelfKeyParcelable) = of(key.ownerPackageName, key.deviceId, key.accountId, key.keyValue)
        fun of(key: E2eeAccountContactKeyParcelable) = of(key.ownerPackageName, key.deviceId, key.accountId, key.keyValue)
    }
}

/** A device key of a scanned account: hashes of its device ID and key bytes. */
internal data class ScannedKey(val deviceId: Digest, val key: Digest)

/** The keys a scanned code lists for one account of one app, identified by hashes only. */
internal data class ScannedAccount(val packageName: Digest, val accountId: Digest, val keys: Set<ScannedKey>) {
    companion object {
        /** Joins scans of several codes (pages), so the keys of an account are compared all at once. */
        fun merge(scans: Collection<ScannedAccount>): List<ScannedAccount> =
            scans.groupBy { it.packageName to it.accountId }.map { (ids, group) ->
                ScannedAccount(ids.first, ids.second, group.flatMapTo(LinkedHashSet()) { it.keys })
            }
    }
}

/** One code to show: its text, its place among all codes, and what it holds. */
internal class QrCodePage(val text: String, val index: Int, val count: Int, val keys: List<E2eeSelfKeyParcelable>)

/**
 * The key verification code of Android Key Verifier, so codes shown here can be scanned by phones with Google's app
 * and the other way round.
 *
 * Payload: version (1), hash algorithm (1 = SHA-256), page number (from 1), page count, then up to [KEYS_PER_CODE]
 * [KeyHash] entries. The text is [PREFIX] followed by the payload behind a 0x01 marker byte (which keeps leading zero
 * bytes) as one unsigned base-36 number in upper case, so the QR code can use alphanumeric mode.
 */
internal object ContactKeyQrCodec {
    const val PREFIX = "CONTACTKEYS://"
    const val VERSION = 1
    const val HASH_SHA256 = 1
    const val HEADER_SIZE = 4
    const val KEYS_PER_CODE = 10
    const val MAX_CODES = 255

    /** The most characters a QR code holds in alphanumeric mode at error correction level L. */
    const val MAX_TEXT_LENGTH = 4296

    class TooManyKeys(count: Int) : Exception("$count keys need more than $MAX_CODES codes")
    class InvalidCode(message: String) : Exception(message)

    /** The codes for [keys], [KEYS_PER_CODE] per code in the given order; none when there are no keys. */
    fun encode(keys: List<E2eeSelfKeyParcelable>): List<QrCodePage> {
        if (keys.isEmpty()) return emptyList()
        val pages = keys.chunked(KEYS_PER_CODE)
        if (pages.size > MAX_CODES) throw TooManyKeys(keys.size)
        return pages.mapIndexed { i, pageKeys ->
            val payload = payload(i + 1, pages.size, pageKeys.map(KeyHash::of))
            val text = PREFIX + toBase36(payload)
            check(text.length <= MAX_TEXT_LENGTH) { "Code of ${text.length} characters" }
            QrCodePage(text, i + 1, pages.size, pageKeys)
        }
    }

    fun payload(page: Int, pageCount: Int, keys: List<KeyHash>): ByteArray {
        require(page in 1..MAX_CODES && pageCount in page..MAX_CODES) { "Page $page of $pageCount" }
        val payload = ByteArray(HEADER_SIZE + keys.size * KeyHash.SIZE)
        payload[0] = VERSION.toByte()
        payload[1] = HASH_SHA256.toByte()
        payload[2] = page.toByte()
        payload[3] = pageCount.toByte()
        keys.forEachIndexed { i, key -> key.toByteArray().copyInto(payload, HEADER_SIZE + i * KeyHash.SIZE) }
        return payload
    }

    /** A decoded QR page together with its header pagination (1-based). */
    data class DecodedQrPage(val page: Int, val pageCount: Int, val accounts: List<ScannedAccount>)

    /**
     * The accounts and keys of a scanned code. Takes the code's text as scanned (the prefix in either case, as some
     * scanners lower-case links). Anything else, or a payload that is not a version 1 SHA-256 code, is an [InvalidCode].
     */
    fun decode(text: String): List<ScannedAccount> = decodePage(text).accounts

    fun decodePage(text: String): DecodedQrPage {
        val trimmed = text.trim()
        if (!trimmed.startsWith(PREFIX, ignoreCase = true)) throw InvalidCode("Not a key verification code")
        return decodePayloadPage(fromBase36(trimmed.substring(PREFIX.length)))
    }

    fun decodePayload(payload: ByteArray): List<ScannedAccount> = decodePayloadPage(payload).accounts

    fun decodePayloadPage(payload: ByteArray): DecodedQrPage {
        if (payload.isEmpty()) throw InvalidCode("Empty code")
        if (payload[0].toInt() != VERSION) throw InvalidCode("Unsupported code version ${payload[0].toInt() and 0xff}")
        if (payload.size < 2) throw InvalidCode("Code too short")
        if (payload[1].toInt() != HASH_SHA256) throw InvalidCode("Unsupported hash algorithm ${payload[1].toInt() and 0xff}")
        if (payload.size < HEADER_SIZE) throw InvalidCode("Code too short")
        val body = payload.size - HEADER_SIZE
        if (body % KeyHash.SIZE != 0) throw InvalidCode("Code of $body key bytes, not a multiple of ${KeyHash.SIZE}")
        val rawPage = payload[2].toInt() and 0xff
        val rawCount = payload[3].toInt() and 0xff
        val (page, pageCount) = if (rawPage in 1..rawCount && rawCount <= MAX_CODES) rawPage to rawCount else 1 to 1
        val groups = LinkedHashMap<Pair<Digest, Digest>, LinkedHashSet<ScannedKey>>()
        for (i in 0 until body / KeyHash.SIZE) {
            val offset = HEADER_SIZE + i * KeyHash.SIZE
            val accountId = Digest.read(payload, offset)
            val deviceId = Digest.read(payload, offset + Digest.SIZE)
            val packageName = Digest.read(payload, offset + 2 * Digest.SIZE)
            val key = Digest.read(payload, offset + 3 * Digest.SIZE)
            groups.getOrPut(packageName to accountId) { LinkedHashSet() } += ScannedKey(deviceId, key)
        }
        return DecodedQrPage(page, pageCount, groups.map { (ids, keys) -> ScannedAccount(ids.first, ids.second, keys) })
    }

    fun toBase36(payload: ByteArray): String {
        require(payload.isNotEmpty()) { "Empty payload" }
        return BigInteger(1, byteArrayOf(MARKER) + payload).toString(36).uppercase(Locale.ROOT)
    }

    fun fromBase36(text: String): ByteArray {
        if (text.isEmpty()) throw InvalidCode("Empty code")
        // QR codes hold at most 7089 characters; longer text is not a scanned code.
        if (text.length > MAX_SCANNED_LENGTH) throw InvalidCode("Code of ${text.length} characters")
        if (!text.all { it in '0'..'9' || it in 'a'..'z' || it in 'A'..'Z' }) throw InvalidCode("Not a base-36 code")
        val bytes = BigInteger(text.lowercase(Locale.ROOT), 36).toByteArray()
        if (bytes.size < 2 || bytes[0] != MARKER) throw InvalidCode("Code without its marker byte")
        return bytes.copyOfRange(1, bytes.size)
    }

    private const val MARKER: Byte = 1
    private const val MAX_SCANNED_LENGTH = 7089
}
