/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package org.microg.test.adshield

import android.util.Base64
import com.google.crypto.tink.shaded.protobuf.CodedInputStream

internal data class SignalStructure(val decodedBytes: Int, val blockCount: Int, val metadataBytes: Int)

/** Inspect only the outer PAL 20.0.1 envelope. Never log or retain a signal. */
internal fun parseSignalStructure(signal: String): SignalStructure {
    val flags = Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
    val raw = Base64.decode(signal, flags)
    check(Base64.encodeToString(raw, flags) == signal)
    val input = CodedInputStream.newInstance(raw)
    var blocks = 0
    var metadataBytes = 0
    while (!input.isAtEnd) {
        when (input.readTag()) {
            10 -> { // Field 1, repeated opaque blocks
                val size = input.readUInt32()
                check(size == 256)
                input.skipRawBytes(size)
                blocks++
            }
            18 -> { // Field 2, a single companion digest
                check(metadataBytes == 0)
                metadataBytes = input.readUInt32()
                check(metadataBytes == 16)
                input.skipRawBytes(metadataBytes)
            }
            24, 32 -> input.readEnum()
            else -> error("Unexpected PAL signal field")
        }
    }
    check(blocks > 0 && metadataBytes > 0)
    return SignalStructure(raw.size, blocks, metadataBytes)
}

internal fun Map<Int, Int>.histogram() = entries.joinToString(",") { "${it.key}x${it.value}" }
