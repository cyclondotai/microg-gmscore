/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.mirroring

import com.google.android.gms.cast.CastDevice
import kotlinx.coroutines.channels.ReceiveChannel
import java.io.Closeable
import java.io.IOException

/** A message with text. Mirroring needs no binary ones. */
internal class CastV2Message(val source: String, val destination: String, val namespace: String, val payload: String)

/** A connection to a receiver. */
internal interface CastV2Channel : Closeable {
    /** The messages of the receiver. Closed with an [IOException] when the connection is lost. */
    val messages: ReceiveChannel<CastV2Message>

    /** @throws IOException */
    fun send(message: CastV2Message)

    fun interface Factory {
        /** @throws IOException */
        suspend fun open(device: CastDevice): CastV2Channel
    }
}
