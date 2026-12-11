/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.mirroring

import android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
import android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.io.IOException

private const val TAG = "CastMirroring"

/** The screen and what apps play. */
internal class ScreenMedia(private val projection: MediaProjection) : MirroringMedia {
    private var isClosed = false
    private var thread: HandlerThread? = null
    private var encoder: MirroringVideoEncoder? = null
    private var display: VirtualDisplay? = null
    private var audio: MirroringAudioCapture? = null

    @Synchronized
    override fun start(transport: MirroringTransport, offer: MirroringOffer, answer: MirroringAnswer, onError: (Exception) -> Unit): Int {
        if (isClosed) throw IOException("Closed")
        var hasVideo = false
        for (stream in offer.streams) {
            val receiverSsrc = answer.receiverSsrc(stream) ?: continue
            if (stream is MirroringStream.Video) {
                startVideo(transport, stream, transport.createSink(stream, receiverSsrc, offer), onError)
                hasVideo = true
            }
        }
        for (stream in offer.streams) {
            val receiverSsrc = answer.receiverSsrc(stream) ?: continue
            if (stream !is MirroringStream.Audio) continue
            val onAudioError = { e: Exception ->
                Log.w(TAG, "Mirroring without sound", e)
                // A picture without sound is better than nothing.
                if (!hasVideo) onError(e)
            }
            try {
                val sender = AudioFrameSender(transport.createSink(stream, receiverSsrc, offer), stream.timebase)
                audio = MirroringAudioCapture(sender::onFrame, onAudioError)
            } catch (e: Exception) {
                onAudioError(e)
            }
        }
        return display?.display?.displayId ?: -1
    }

    private fun startVideo(transport: MirroringTransport, stream: MirroringStream, sink: FrameSink, onError: (Exception) -> Unit) {
        val thread = HandlerThread("CastMirroringVideo", Process.THREAD_PRIORITY_URGENT_DISPLAY).also { it.start() }
        this.thread = thread
        val handler = Handler(thread.looper)
        lateinit var sender: VideoFrameSender
        val encoder = MirroringVideoEncoder(handler, { sender.onFrame(it) }, onError)
        this.encoder = encoder
        sender = VideoFrameSender(
            sink, stream.timebase, MirroringRateController(SystemClock::elapsedRealtime), encoder,
            bandwidth = { transport.estimatedBandwidth },
            retryLater = { handler.postDelayed(it, 1) },
        )
        encoder.start()
        display = projection.createVirtualDisplay(
            "Cast Receiver", MirroringStream.WIDTH, MirroringStream.HEIGHT, DENSITY_DPI,
            VIRTUAL_DISPLAY_FLAG_PUBLIC or VIRTUAL_DISPLAY_FLAG_PRESENTATION, encoder.surface, null, handler
        ) ?: throw IOException("No virtual display")
    }

    @Synchronized
    override fun close() {
        isClosed = true
        audio?.close()
        display?.release()
        encoder?.close()
        thread?.quitSafely()
        audio = null
        display = null
        encoder = null
        thread = null
    }

    companion object {
        /** Like that of a TV, for which a screen is 540 dp high. */
        private const val DENSITY_DPI = 213
    }
}
