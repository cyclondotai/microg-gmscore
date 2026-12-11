/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.mirroring

import android.util.Log
import com.google.android.gms.cast.CastDevice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.Closeable
import java.io.IOException

private const val TAG = "CastMirroring"

/** Captures and encodes what a session sends. Nothing is captured any more once it is closed. */
internal interface MirroringMedia : Closeable {
    /**
     * Sends the streams that the receiver takes.
     *
     * @param onError called on any thread when there is nothing more to send
     * @return the id of the display that shows what is sent, -1 if there is none
     * @throws IOException
     */
    fun start(transport: MirroringTransport, offer: MirroringOffer, answer: MirroringAnswer, onError: (Exception) -> Unit): Int
}

/** Mirrors to a device. */
internal class MirroringSession(
    private val device: CastDevice,
    private val media: MirroringMedia,
    private val channels: CastV2Channel.Factory = TlsCastV2Channel,
    private val transports: (String, Int) -> MirroringTransport = ::OpenScreenSession,
) {
    /**
     * Mirrors until the receiver ends it. Cancel it to end it here. Either way, everything is cleaned up when it returns.
     *
     * @param onStarted called with the result of [MirroringMedia.start]
     * @throws IOException if it can not mirror or the connection is lost
     */
    suspend fun run(onStarted: suspend (Int) -> Unit) = withContext(Dispatchers.IO) {
        media.use {
            channels.open(device).use { channel -> run(MirroringReceiver(channel), onStarted) }
        }
    }

    private suspend fun run(receiver: MirroringReceiver, onStarted: suspend (Int) -> Unit) {
        val offer = MirroringOffer.create(device.canMirrorVideo())
        try {
            coroutineScope {
                launch { receiver.keepAlive() }
                val answer = try {
                    withTimeout(START_TIMEOUT_MS) {
                        receiver.launch(offer.appId)
                        receiver.negotiate(offer)
                    }
                } catch (e: TimeoutCancellationException) {
                    throw IOException("The receiver does not answer", e)
                }
                Log.d(TAG, "Mirroring ${offer.streams.filter { answer.receiverSsrc(it) != null }.map { it.codecName }}")
                transports(device.address, answer.udpPort).use { transport ->
                    // Before the transport is closed.
                    media.use { stream(receiver, transport, offer, answer, onStarted) }
                }
                coroutineContext.cancelChildren()
            }
        } finally {
            try {
                receiver.stop()
            } catch (e: IOException) {
                Log.d(TAG, "The connection was lost before the receiver was told to stop", e)
            }
        }
    }

    private suspend fun stream(receiver: MirroringReceiver, transport: MirroringTransport, offer: MirroringOffer, answer: MirroringAnswer, onStarted: suspend (Int) -> Unit) = coroutineScope {
        val failure = CompletableDeferred<Nothing>()
        val displayId = media.start(transport, offer, answer) { failure.completeExceptionally(it) }
        onStarted(displayId)
        val end = async { receiver.awaitEnd() }
        select {
            end.onAwait { }
            failure.onAwait { }
        }
        coroutineContext.cancelChildren()
    }

    companion object {
        private const val START_TIMEOUT_MS = 45_000L
    }
}
