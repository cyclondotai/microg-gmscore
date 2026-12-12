/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.mirroring

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class MirroringControllerTest {
    private val begun = mutableListOf<Mirroring>()
    private val controller = MirroringController { begun += it }
    private val events = mutableListOf<String>()

    init {
        controller.observe { events += "${it.device.deviceId} ${it.isConnected} ${it.end}" }
    }

    @Test
    fun startsConnectsAndStops() {
        val mirroring = controller.start(testDevice())
        assertEquals(listOf(mirroring), begun)
        assertSame(mirroring, controller.current)
        controller.connected(mirroring, 7)
        assertEquals(7, mirroring.displayId)
        controller.stop()
        controller.stop()
        assertNull(controller.current)
        assertEquals(listOf("tv false null", "tv true null", "tv true STOPPED"), events)
    }

    @Test
    fun endsOnce() {
        val mirroring = controller.start(testDevice())
        controller.end(mirroring, MirroringEnd.FAILED)
        controller.end(mirroring, MirroringEnd.STOPPED)
        controller.connected(mirroring, 7)
        assertEquals(listOf("tv false null", "tv false FAILED"), events)
        assertFalse(mirroring.isConnected)
    }

    @Test
    fun earlierMirroringDoesNotEndLaterOne() {
        val first = controller.start(testDevice("first"))
        val second = controller.start(testDevice("second"))
        assertEquals(MirroringEnd.STOPPED, first.end)
        controller.end(first, MirroringEnd.FAILED)
        assertSame(second, controller.current)
        assertNull(second.end)
    }

    @Test
    fun observersMayStopIt() {
        controller.observe { if (it.end == null) controller.stop() }
        val mirroring = controller.start(testDevice())
        assertEquals(MirroringEnd.STOPPED, mirroring.end)
        assertEquals("It is not begun any more", emptyList<Mirroring>(), begun)
    }
}
