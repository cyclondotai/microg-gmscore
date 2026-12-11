/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.mirroring

import android.os.Bundle
import androidx.mediarouter.media.MediaControlIntent
import androidx.mediarouter.media.MediaRouteDescriptor
import androidx.mediarouter.media.MediaRouteProvider
import androidx.mediarouter.media.MediaRouteProviderDescriptor
import androidx.mediarouter.media.MediaRouter
import android.content.IntentFilter
import com.android.media.remotedisplay.RemoteDisplay
import com.android.media.remotedisplay.RemoteDisplayProvider
import com.google.android.gms.cast.CastDevice
import com.google.android.gms.cast.CastMediaControlIntent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CastRemoteDisplayProviderTest {
    private class Routes : MediaRouteProvider(RuntimeEnvironment.getApplication()) {
        fun publish(vararg devices: Pair<CastDevice, String>) {
            val routes = devices.map { (device, category) ->
                MediaRouteDescriptor.Builder(device.deviceId, device.friendlyName)
                    .addControlFilter(IntentFilter().apply { addCategory(category) })
                    .setExtras(Bundle().also(device::putInBundle))
                    .build()
            }
            descriptor = MediaRouteProviderDescriptor.Builder().addRoutes(routes).build()
            ShadowLooper.idleMainLooper()
        }
    }

    private val context = RuntimeEnvironment.getApplication()
    private val controller = MirroringController { }
    private lateinit var routes: Routes
    private lateinit var provider: CastRemoteDisplayProvider

    private val tv = testDevice("tv") to CastMediaControlIntent.categoryForCast("674A0243")
    private val speaker = testDevice("speaker", CastDevice.CAPABILITY_AUDIO_OUT) to CastMediaControlIntent.categoryForCast("8E6C866D")
    private val other = testDevice("other") to MediaControlIntent.CATEGORY_REMOTE_PLAYBACK

    @Before
    fun setUp() {
        routes = Routes()
        MediaRouter.getInstance(context).addProvider(routes)
        provider = CastRemoteDisplayProvider(context, controller)
    }

    @After
    fun tearDown() {
        provider.close()
        MediaRouter.getInstance(context).removeProvider(routes)
        // It outlives the test, but the system's router that it uses does not.
        MediaRouter.resetGlobalRouter()
    }

    private fun shown() = provider.displays.associate { it.id to it.status }
    private fun display(id: String) = provider.findRemoteDisplay(id)

    private fun discover(mode: Int = RemoteDisplayProvider.DISCOVERY_MODE_ACTIVE) = provider.setDiscoveryModeForTest(mode)

    @Test
    fun listsDevicesWhileAsked() {
        routes.publish(tv, speaker, other)
        assertEquals(emptyMap<String, Int>(), shown())
        discover(RemoteDisplayProvider.DISCOVERY_MODE_PASSIVE)
        assertEquals(mapOf("tv" to RemoteDisplay.STATUS_AVAILABLE, "speaker" to RemoteDisplay.STATUS_AVAILABLE), shown())
        assertEquals("Name of tv", display("tv").name)
        assertEquals("Model of tv", display("tv").description)
        routes.publish(speaker)
        assertEquals(setOf("speaker"), shown().keys)
        discover(RemoteDisplayProvider.DISCOVERY_MODE_NONE)
        assertEquals(emptyMap<String, Int>(), shown())
    }

    @Test
    fun connects() {
        routes.publish(tv, speaker)
        discover()
        provider.onConnect(display("tv"))
        assertEquals("tv", controller.current!!.device.deviceId)
        assertEquals("The system waits for this only for 5 seconds", RemoteDisplay.STATUS_CONNECTING, display("tv").status)
        controller.connected(controller.current!!, 42)
        assertEquals(RemoteDisplay.STATUS_CONNECTED, display("tv").status)
        assertEquals(42, display("tv").presentationDisplayId)
        assertEquals(RemoteDisplay.STATUS_AVAILABLE, display("speaker").status)
        provider.onDisconnect(display("tv"))
        assertNull(controller.current)
        assertEquals(RemoteDisplay.STATUS_AVAILABLE, display("tv").status)
        assertEquals(-1, display("tv").presentationDisplayId)
    }

    @Test
    fun keepsConnectedDisplayWhenItIsNotFoundAnyMore() {
        routes.publish(tv)
        discover()
        provider.onConnect(display("tv"))
        routes.publish()
        discover(RemoteDisplayProvider.DISCOVERY_MODE_NONE)
        assertEquals(mapOf("tv" to RemoteDisplay.STATUS_CONNECTING), shown())
        controller.end(controller.current!!, MirroringEnd.DENIED)
        assertEquals(emptyMap<String, Int>(), shown())
    }

    @Test
    fun switchesBetweenDevices() {
        routes.publish(tv, speaker)
        discover()
        provider.onConnect(display("tv"))
        provider.onConnect(display("speaker"))
        provider.onDisconnect(display("tv"))
        assertEquals(mapOf("tv" to RemoteDisplay.STATUS_AVAILABLE, "speaker" to RemoteDisplay.STATUS_CONNECTING), shown())
    }

    @Test
    fun doesNotStartAgainWhatRuns() {
        routes.publish(tv)
        discover()
        provider.onConnect(display("tv"))
        val mirroring = controller.current
        provider.onConnect(display("tv"))
        assertEquals(mirroring, controller.current)
    }

    @Test
    fun knowsWhatStartedBeforeIt() {
        controller.connected(controller.start(tv.first), 42)
        val later = CastRemoteDisplayProvider(context, controller)
        assertEquals(listOf("tv" to RemoteDisplay.STATUS_CONNECTED), later.displays.map { it.id to it.status })
        later.close()
    }
}
