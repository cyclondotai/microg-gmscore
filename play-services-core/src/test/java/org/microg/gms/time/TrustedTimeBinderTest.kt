/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.time

import android.os.Parcel
import com.google.android.gms.common.api.ApiMetadata
import com.google.android.gms.common.api.Status
import com.google.android.gms.time.trustedtime.dto.GlobalState
import com.google.android.gms.time.trustedtime.dto.TimeSignalResult
import com.google.android.gms.time.trustedtime.internal.IOnLatestTimeSignalCallback
import com.google.android.gms.time.trustedtime.internal.IOnRetrieveGlobalStateCallback
import com.google.android.gms.time.trustedtime.internal.ITrustedTimeService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class TrustedTimeBinderTest {
    private var now = 2_000_000L
    private val network = FakeNetworkSource()
    private val executor = QueueExecutor()
    private val engine = TrustedTimeEngine({ now }, network, emptyList(), AnchorCache(testPrefs()) { 1 }, executor) {}
    private val impl = TrustedTimeServiceImpl(engine, "com.google.android.apps.messaging")

    private class SignalCallback : IOnLatestTimeSignalCallback.Stub() {
        val results = mutableListOf<Pair<Status, TimeSignalResult?>>()
        override fun onLatestTimeSignal(status: Status?, result: TimeSignalResult?, apiMetadata: ApiMetadata?) {
            results += status!! to result
        }
    }

    private class StateCallback : IOnRetrieveGlobalStateCallback.Stub() {
        val results = mutableListOf<Pair<Status, GlobalState?>>()
        override fun onRetrieveGlobalState(status: Status?, globalState: GlobalState?, apiMetadata: ApiMetadata?) {
            results += status!! to globalState
        }
    }

    /** The service and the callbacks as another process sees them: every call crosses a parcel. */
    private val serviceTap = TapBinder(impl)
    private val client = ITrustedTimeService.Stub.asInterface(serviceTap)

    @Test
    fun messagesInitOrderUsesTransactionsOneAndFour() {
        val stateCallback = StateCallback()
        val signalCallback = SignalCallback()
        val stateTap = TapBinder(stateCallback)
        val signalTap = TapBinder(signalCallback)
        network.answers += TimeAnchor(1_796_644_800_000, now - 10, 30, TimeAnchor.SOURCE_SNTP)

        client.retrieveGlobalState(IOnRetrieveGlobalStateCallback.Stub.asInterface(stateTap), ApiMetadata.DEFAULT)
        executor.runAll() // the fix retrieveGlobalState started
        client.getLatestTimeSignal(IOnLatestTimeSignalCallback.Stub.asInterface(signalTap), ApiMetadata.DEFAULT)

        assertEquals(listOf(1, 4), serviceTap.codes)
        assertEquals(listOf(1), stateTap.codes)
        assertEquals(listOf(1), signalTap.codes)

        val (stateStatus, state) = stateCallback.results.single()
        assertTrue(stateStatus.isSuccess)
        assertEquals(GlobalState.ACTION_NEW_TIME_SIGNAL, state!!.timeSignalIntentAction)
        assertEquals(50L, state.basicPhysicalTickerErrorRateMicrosPerSecond)

        val (signalStatus, signal) = signalCallback.results.single()
        assertTrue(signalStatus.isSuccess)
        assertEquals(1_796_644_800_000L, signal!!.currentTime.toEpochMilli())
        assertEquals(now - 10, signal.acquisitionTicks.value)
        assertEquals(1_796_644_800_010L, signal.projectAt(now))
    }

    @Test
    fun noSignalYetIsSuccessWithoutAResult() {
        val callback = SignalCallback()
        client.getLatestTimeSignal(IOnLatestTimeSignalCallback.Stub.asInterface(TapBinder(callback)), ApiMetadata.DEFAULT)
        val (status, signal) = callback.results.single()
        assertEquals(0, status.statusCode)
        assertNull(signal)
    }

    @Test
    fun rawTransactionsAtTheClientsCodesAreAnswered() {
        val callback = SignalCallback()
        network.answers += TimeAnchor(1_796_644_800_000, now, 30, TimeAnchor.SOURCE_SNTP)
        engine.refreshIfStale()
        executor.runAll()
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(TRUSTED_TIME_DESCRIPTOR)
            data.writeStrongBinder(callback)
            data.writeApiMetadata()
            data.setDataPosition(0)
            assertTrue(impl.transact(4, data, reply, 0))
            reply.setDataPosition(0)
            reply.readException()
        } finally {
            data.recycle()
            reply.recycle()
        }
        assertEquals(1_796_644_800_000L, callback.results.single().second!!.currentTime.toEpochMilli())
    }

    @Test
    fun unusedCodesAreNotHandled() {
        for (code in listOf(2, 3, 5)) {
            val data = Parcel.obtain()
            try {
                data.writeInterfaceToken(TRUSTED_TIME_DESCRIPTOR)
                data.setDataPosition(0)
                assertFalse(impl.transact(code, data, null, 0))
            } finally {
                data.recycle()
            }
        }
    }

    @Test
    fun featureIsTrustedTimeVersionOne() {
        assertEquals(listOf("trusted_time" to 1L), TRUSTED_TIME_FEATURES.map { it.name to it.version })
    }
}
