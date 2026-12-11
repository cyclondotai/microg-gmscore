/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.mirroring

import android.app.PendingIntent
import android.content.Context
import androidx.annotation.MainThread
import com.google.android.gms.cast.CastDevice

/** Why mirroring ended. */
internal enum class MirroringEnd {
    /** Someone stopped it, here or on the receiver. */
    STOPPED,

    /** The user does not want the screen to be captured. */
    DENIED,
    FAILED,
}

/** Mirroring to a device, from when it was asked for. */
internal class Mirroring(
    val device: CastDevice,
    /** Opens the app that started it. */
    val contentIntent: PendingIntent? = null,
    /** Called before the observers of the controller. */
    val observer: MirroringController.Observer? = null,
) {
    val id = ++lastId

    /** Whether the receiver shows something. */
    var isConnected = false
        internal set

    /** The display that shows what the receiver shows, -1 if there is none. */
    var displayId = -1
        internal set

    /** `null` until it ended. */
    var end: MirroringEnd? = null
        internal set

    companion object {
        private var lastId = 0
    }
}

/**
 * Knows what is mirrored. There is one in the process, as there can only be one mirroring at a time.
 *
 * @param begin asks the user and then runs the session
 */
@MainThread
internal class MirroringController(private val begin: (Mirroring) -> Unit) {
    fun interface Observer {
        /** Something started, was connected or ended. */
        fun onMirroringChanged(mirroring: Mirroring)
    }

    private val observers = LinkedHashSet<Observer>()

    /** `null` if nothing is mirrored. */
    var current: Mirroring? = null
        private set

    fun observe(observer: Observer) {
        observers += observer
    }

    fun unobserve(observer: Observer) {
        observers -= observer
    }

    /** Mirrors to a device instead of the current one. */
    fun start(device: CastDevice, contentIntent: PendingIntent? = null, observer: Observer? = null): Mirroring {
        stop()
        val mirroring = Mirroring(device, contentIntent, observer)
        current = mirroring
        notify(mirroring)
        if (current == mirroring) begin(mirroring)
        return mirroring
    }

    fun connected(mirroring: Mirroring, displayId: Int) {
        if (mirroring.end != null) return
        mirroring.isConnected = true
        mirroring.displayId = displayId
        notify(mirroring)
    }

    fun stop() {
        current?.let { end(it, MirroringEnd.STOPPED) }
    }

    /** Does nothing if it ended already. */
    fun end(mirroring: Mirroring, end: MirroringEnd) {
        if (mirroring.end != null) return
        mirroring.end = end
        if (current == mirroring) current = null
        notify(mirroring)
    }

    private fun notify(mirroring: Mirroring) {
        for (observer in listOfNotNull(mirroring.observer) + observers) observer.onMirroringChanged(mirroring)
    }

    companion object {
        private var instance: MirroringController? = null

        fun get(context: Context): MirroringController = instance ?: run {
            val appContext = context.applicationContext
            MirroringController { CastMirroringConsentActivity.start(appContext, it) }.also { instance = it }
        }
    }
}
