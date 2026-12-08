/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.contactkeys

import com.google.android.gms.contactkeys.E2eeAccountContactKeyParcelable
import com.google.android.gms.contactkeys.E2eeSelfKeyParcelable
import java.math.BigInteger
import java.security.MessageDigest

/** A key that goes into a comparison code. */
internal class ComparedKey(val ownerPackageName: String, val deviceId: String, val accountId: String, val keyValue: ByteArray) {
    constructor(key: E2eeSelfKeyParcelable) : this(key.ownerPackageName, key.deviceId, key.accountId, key.keyValue)
    constructor(key: E2eeAccountContactKeyParcelable) : this(key.ownerPackageName, key.deviceId, key.accountId, key.keyValue)
}

/**
 * The 60-digit comparison code of Android Key Verifier: both people see the same digits when each phone holds the
 * other's current keys, so they can compare them by reading aloud instead of scanning. The code depends only on the
 * two key sets, never on which side computes it.
 */
internal object ContactKeyNumbers {
    const val DIGITS = 60
    const val MESSAGES_PACKAGE = "com.google.android.apps.messaging"

    /** A libsignal identity public key: 33 bytes, type byte 5 (Curve25519). */
    fun isIdentityKey(keyValue: ByteArray) = keyValue.size == 33 && keyValue[0] == IDENTITY_KEY_TYPE

    /**
     * Google Messages also stores non-identity keys; when its contact has only identity keys (or none), it compares
     * its own identity keys only, if it has any. Other apps compare all their keys.
     */
    fun selectSelfKeys(owner: String, self: List<E2eeSelfKeyParcelable>, contact: List<E2eeAccountContactKeyParcelable>): List<E2eeSelfKeyParcelable> {
        if (owner != MESSAGES_PACKAGE) return self
        if (contact.any { !isIdentityKey(it.keyValue) }) return self
        return self.filter { isIdentityKey(it.keyValue) }.ifEmpty { self }
    }

    /** The code for the own [self] keys and the contact's [contact] keys, or null when either side has none. */
    fun compute(self: List<ComparedKey>, contact: List<ComparedKey>): String? {
        if (self.isEmpty() || contact.isEmpty()) return null
        val own = self.singleOrNull()
        val theirs = contact.singleOrNull()
        if (own != null && theirs != null && isIdentityKey(own.keyValue) && isIdentityKey(theirs.keyValue)) {
            return identityCode(own, theirs)
        }
        val ownDigest = sha256(concat(self.map { KeyHash.of(it.ownerPackageName, it.deviceId, it.accountId, it.keyValue).toByteArray() }.sortedWith(DESCENDING)))
        val theirDigest = sha256(concat(contact.map { KeyHash.of(it.ownerPackageName, it.deviceId, it.accountId, it.keyValue).toByteArray() }.sortedWith(DESCENDING)))
        val (first, second) = listOf(ownDigest, theirDigest).sortedWith(DESCENDING)
        val digest = sha256(concat(listOf(byteArrayOf(1), first, SEPARATOR, second)))
        val digits = BigInteger(1, byteArrayOf(1) + digest).toString(10)
        return if (digits.length < DIGITS) null else digits.substring(0, DIGITS)
    }

    /** Two single identity keys: each side's 30-digit fingerprint, in ascending order. */
    private fun identityCode(own: ComparedKey, theirs: ComparedKey): String? {
        val a = fingerprint(own.keyValue, stableId(own) ?: return null)
        val b = fingerprint(theirs.keyValue, stableId(theirs) ?: return null)
        return if (a < b) a + b else b + a
    }

    private fun stableId(key: ComparedKey): ByteArray? {
        val account = key.accountId.toByteArray(Charsets.UTF_8)
        if (account.size > 255) return null
        return byteArrayOf(account.size.toByte()) + account + key.deviceId.toByteArray(Charsets.UTF_8)
    }

    /** 512 rounds of SHA-512, then six 5-byte big-endian numbers modulo 100000. */
    private fun fingerprint(keyValue: ByteArray, stableId: ByteArray): String {
        val sha512 = MessageDigest.getInstance("SHA-512")
        var hash = byteArrayOf(0, 0) + keyValue + stableId
        repeat(512) { hash = sha512.digest(hash + keyValue) }
        return buildString(30) {
            for (chunk in 0 until 6) {
                var value = 0L
                for (i in 0 until 5) value = (value shl 8) or (hash[chunk * 5 + i].toLong() and 0xff)
                append((value % 100_000).toString().padStart(5, '0'))
            }
        }
    }

    /** Groups of five digits, as people read them out. */
    fun format(code: String) = code.chunked(5).joinToString(" ")

    /** Descending by signed bytes; on an equal prefix the shorter array comes first. */
    val DESCENDING = Comparator<ByteArray> { a, b ->
        for (i in 0 until minOf(a.size, b.size)) {
            if (a[i] != b[i]) return@Comparator if (a[i] > b[i]) -1 else 1
        }
        a.size - b.size
    }

    private fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    private fun concat(parts: List<ByteArray>): ByteArray {
        val out = ByteArray(parts.sumOf { it.size })
        var offset = 0
        for (part in parts) {
            part.copyInto(out, offset)
            offset += part.size
        }
        return out
    }

    private const val IDENTITY_KEY_TYPE: Byte = 5
    private val SEPARATOR = "||".toByteArray(Charsets.UTF_8)
}
