/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.mirroring

import kotlin.math.abs

/**
 * Adapts the video to the network: how many bits per second the encoder produces, and how often it may be asked for a key
 * frame, which is many times larger than other frames.
 *
 * @param now a clock in milliseconds
 */
internal class MirroringRateController(private val now: () -> Long) {
    private var rate = MAX_BIT_RATE
    private var frames = 0
    private var drops = 0
    private var lastKeyFrameRequest: Long? = null

    /** What the encoder produces. */
    var bitRate = MAX_BIT_RATE
        private set

    /**
     * Counts a frame.
     *
     * @param dropped whether the frame was not sent because the network is too slow
     * @param bandwidth the estimated bandwidth in bits per second, 0 if unknown
     * @return the new [bitRate], or `null` if it stays the same
     */
    fun onFrame(dropped: Boolean, bandwidth: Int): Int? {
        frames++
        if (dropped) drops++
        if (frames < FRAMES_PER_STEP) return null
        rate = (if (drops > 0) rate / 10 * 7 else rate / 10 * 11).coerceIn(MIN_BIT_RATE, MAX_BIT_RATE)
        frames = 0
        drops = 0
        val target = (if (bandwidth > 0) minOf(rate, bandwidth) else rate).coerceIn(MIN_BIT_RATE, MAX_BIT_RATE)
        if (target == bitRate || abs(target - bitRate) < MIN_CHANGE && target != MAX_BIT_RATE) return null
        bitRate = target
        return target
    }

    /** Whether to ask the encoder for a key frame, which this assumes the caller does then. */
    fun mayRequestKeyFrame(): Boolean {
        val time = now()
        if (lastKeyFrameRequest?.let { time - it < KEY_FRAME_INTERVAL_MS } == true) return false
        lastKeyFrameRequest = time
        return true
    }

    companion object {
        const val MIN_BIT_RATE = 1_000_000
        const val MAX_BIT_RATE = MirroringStream.MAX_BIT_RATE
        private const val MIN_CHANGE = 500_000
        private const val FRAMES_PER_STEP = 30
        private const val KEY_FRAME_INTERVAL_MS = 1000L
    }
}
