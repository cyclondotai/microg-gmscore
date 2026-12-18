/*
 * SPDX-FileCopyrightText: 2022 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.fido.core.protocol.msgs

import com.upokecenter.cbor.CBOREncodeOptions
import com.upokecenter.cbor.CBORObject
import com.upokecenter.cbor.CBORType
import java.io.ByteArrayInputStream
import java.io.InputStream

abstract class Ctap2Command<Q: Ctap2Request, R: Ctap2Response>(val request: Q) {
    val hasParameters: Boolean
        get() = request.parameters != null
    open val timeout: Long
        get() = 1000
    fun decodeResponse(bytes: ByteArray, offset: Int = 0): R =
        decodeResponse(ByteArrayInputStream(bytes, offset, bytes.size - offset))
    open fun decodeResponse(i: InputStream) = decodeResponse(CBORObject.Read(i))
    abstract fun decodeResponse(obj: CBORObject): R
}

abstract class Ctap2Response {
    abstract fun encodePayloadAsCbor(): CBORObject
    fun encodePayload(): ByteArray = encodePayloadAsCbor().EncodeToBytes()

    override fun toString(): String = "Ctap2Response(${encodePayloadAsCbor()})"
}

abstract class Ctap2Request(val commandCode: Ctap2CommandCode, val parameters: CBORObject? = null) {
    val commandByte: Byte
        get() = commandCode.byte

    open fun encodeParametersAsCbor() = parameters
    fun encodeParameters(): ByteArray = encodeParametersAsCbor()?.let(::encodeCtapCanonical) ?: ByteArray(0)

    override fun toString(): String = "Ctap2Request(command=0x${commandByte.toString(16)}, parameters=$parameters)"
}

/**
 * Encodes a CTAP2 CBOR object using CTAP2 canonical map-key ordering (major type ascending, then
 * encoded byte length ascending, then unsigned lexicographical byte order) without the legacy
 * CTAP 2.0 max-depth-4 restriction in [CBOREncodeOptions.DefaultCtap2Canonical], which otherwise
 * rejects CTAP 2.1/2.2 nested extensions such as `prf.evalByCredential`.
 */
internal fun encodeCtapCanonical(obj: CBORObject): ByteArray =
    canonicalizeCtapCbor(obj).EncodeToBytes(CBOREncodeOptions.Default)

private fun canonicalizeCtapCbor(obj: CBORObject): CBORObject = when (obj.type) {
    CBORType.Map -> {
        val sortedEntries = obj.entries.map { (k, v) ->
            val ck = canonicalizeCtapCbor(k)
            val cv = canonicalizeCtapCbor(v)
            Triple(ck.EncodeToBytes(CBOREncodeOptions.Default), ck, cv)
        }.sortedWith { a, b -> compareCtapCanonicalKeys(a.first, b.first) }
        CBORObject.NewOrderedMap().apply {
            for ((_, k, v) in sortedEntries) {
                set(k, v)
            }
        }
    }
    CBORType.Array -> CBORObject.NewArray().apply {
        for (i in 0 until obj.size()) {
            Add(canonicalizeCtapCbor(obj[i]))
        }
    }
    else -> obj
}

private fun compareCtapCanonicalKeys(a: ByteArray, b: ByteArray): Int {
    val majorA = (a[0].toInt() and 0xE0) ushr 5
    val majorB = (b[0].toInt() and 0xE0) ushr 5
    if (majorA != majorB) return majorA.compareTo(majorB)
    if (a.size != b.size) return a.size.compareTo(b.size)
    for (i in a.indices) {
        val diff = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
        if (diff != 0) return diff
    }
    return 0
}

enum class Ctap2CommandCode(val byte: Byte) {
    AuthenticatorMakeCredential(0x01),
    AuthenticatorGetAssertion(0x02),
    AuthenticatorGetNextAssertion(0x08),
    AuthenticatorGetInfo(0x04),
    AuthenticatorClientPIN(0x06),
    AuthenticatorReset(0x07),
    AuthenticatorBioEnrollment(0x09),
    AuthenticatorCredentialManagement(0x0a),
    AuthenticatorSelection(0x0b),
    AuthenticatorLargeBlobs(0x0c),
    AuthenticatorConfig(0x0d),
}
