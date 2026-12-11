/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.mirroring

import com.google.android.gms.cast.CastDevice
import com.google.android.gms.cast_mirroring.internal.ICastMirroringCallbacks
import com.google.android.gms.cast_mirroring.internal.ICastMirroringService
import com.google.android.gms.cast_mirroring.internal.ICastMirroringSessionCallbacks
import com.google.android.gms.common.api.ApiMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class CastMirroringServiceTest {
    private val controller = MirroringController { }
    private val devices = listOf(testDevice("tv"), testDevice("speaker"))
    private val events = mutableListOf<String>()

    private fun service(clientVersion: Int = 26_000_000) = CastMirroringServiceImpl(
        clientVersion, { controller }, { id, onResult -> onResult(devices.find { it.deviceId == id }) }, { it() }
    )

    private fun callbacks(name: String) = object : ICastMirroringCallbacks.Stub() {
        override fun onStarted(metadata: ApiMetadata?) = add("started")
        override fun onError(statusCode: Int, metadata: ApiMetadata?) = add("error $statusCode")
        override fun onStopped(metadata: ApiMetadata?) = add("stopped")
        override fun onMirroring(device: CastDevice, metadata: ApiMetadata?) = add("mirroring to ${device.deviceId}")
        private fun add(event: String) {
            events += "$name: $event"
        }
    }

    private val sessionCallbacks = object : ICastMirroringSessionCallbacks.Stub() {
        override fun onEnded(statusCode: Int) {
            events += "ended $statusCode"
        }
    }

    private fun start(deviceId: String = "tv", name: String = "start") = service().startMirroring(callbacks(name), sessionCallbacks, deviceId, null, ApiMetadata.DEFAULT)

    private fun expect(vararg expected: String) {
        assertEquals(expected.toList(), events)
        events.clear()
    }

    @Test
    fun transactionCodes() {
        assertEquals(
            listOf(
                "4 oneway void startMirroring(ICastMirroringCallbacks, ICastMirroringSessionCallbacks, String, PendingIntent, ApiMetadata)",
                "5 oneway void stopMirroring(ICastMirroringCallbacks, ApiMetadata)",
                "6 oneway void isMirroring(ICastMirroringCallbacks, ApiMetadata)",
            ), transactionsOf(ICastMirroringService::class.java)
        )
        assertEquals(
            listOf(
                "1 oneway void onStarted(ApiMetadata)",
                "2 oneway void onError(int, ApiMetadata)",
                "3 oneway void onStopped(ApiMetadata)",
                "4 oneway void onMirroring(CastDevice, ApiMetadata)",
            ), transactionsOf(ICastMirroringCallbacks::class.java)
        )
        assertEquals(listOf("1 oneway void onEnded(int)"), transactionsOf(ICastMirroringSessionCallbacks::class.java))
    }

    @Test
    fun startsAndStops() {
        start()
        expect()
        val mirroring = controller.current!!
        assertSame(devices[0], mirroring.device)
        controller.connected(mirroring, 3)
        expect("start: started")
        service().stopMirroring(callbacks("stop"), ApiMetadata.DEFAULT)
        expect("ended 0", "stop: stopped")
        assertNull(controller.current)
    }

    @Test
    fun endsWithoutBeingToldTo() {
        start()
        val mirroring = controller.current!!
        controller.connected(mirroring, 3)
        controller.end(mirroring, MirroringEnd.FAILED)
        expect("start: started", "ended 2206")
    }

    @Test
    fun doesNotStart() {
        start()
        controller.end(controller.current!!, MirroringEnd.FAILED)
        expect("start: error 2203", "ended 2206")
        start()
        controller.end(controller.current!!, MirroringEnd.DENIED)
        expect("start: error 2209", "ended 0")
        start("gone")
        expect("start: error 2205")
    }

    @Test
    fun newStartReplacesPendingOne() {
        start("tv", "first")
        start("speaker", "second")
        expect("first: error 2203", "ended 0")
        controller.connected(controller.current!!, 3)
        expect("second: started")
    }

    @Test
    fun stopsNothing() {
        service().stopMirroring(callbacks("stop"), ApiMetadata.DEFAULT)
        expect("stop: error 2208")
    }

    @Test
    fun tellsWhatIsMirrored() {
        fun ask(clientVersion: Int) = service(clientVersion).isMirroring(callbacks("ask"), ApiMetadata.DEFAULT)
        ask(26_000_000)
        expect("ask: stopped")
        start()
        ask(26_000_000)
        expect("ask: stopped")
        controller.connected(controller.current!!, 3)
        events.clear()
        ask(26_000_000)
        expect("ask: mirroring to tv")
        ask(5_999_999)
        expect("ask: started")
    }
}
