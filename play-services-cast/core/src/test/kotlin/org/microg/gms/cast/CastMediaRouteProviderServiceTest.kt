/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast

import android.content.Intent
import android.media.MediaRoute2Info
import android.media.MediaRoute2ProviderService
import android.media.RouteDiscoveryPreference
import android.media.RoutingSessionInfo
import androidx.mediarouter.media.MediaRouteProviderService
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.media.CastMediaRouteProviderService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.cast.protocol.CastAppAvailabilityCache
import org.microg.gms.cast.protocol.LOCALHOST
import org.microg.gms.cast.protocol.eventually
import org.microg.gms.cast.protocol.unusedPort
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.w3c.dom.Element
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import javax.xml.parsers.DocumentBuilderFactory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class CastMediaRouteProviderServiceTest {
    private val network = FakeNetwork()
    private val controller = Robolectric.buildService(CastMediaRouteProviderService::class.java).create()
    private val service = controller.get()

    @After
    fun tearDown() {
        CastAppAvailabilityCache.instance.clear()
        idleMain()
    }

    /** What the system gets to see. */
    private fun bindMediaRouter2(): MediaRoute2ProviderService {
        assertNotNull(service.onBind(Intent(MediaRoute2ProviderService.SERVICE_INTERFACE)))
        val impl = MediaRouteProviderService::class.java.getDeclaredField("mImpl").apply { isAccessible = true }.get(service)!!
        return impl.javaClass.getDeclaredField("mMR2ProviderServiceAdapter").apply { isAccessible = true }.get(impl) as MediaRoute2ProviderService
    }

    private fun MediaRoute2ProviderService.routes(): Map<String, MediaRoute2Info> {
        val info = MediaRoute2ProviderService::class.java.getDeclaredField("mProviderInfo").apply { isAccessible = true }.get(this) ?: return emptyMap()
        @Suppress("UNCHECKED_CAST")
        val routes = info.javaClass.getMethod("getRoutes").invoke(info) as Collection<MediaRoute2Info>
        return routes.associateBy { it.name.toString() }
    }

    private fun MediaRoute2ProviderService.request(vararg features: String) {
        onDiscoveryPreferenceChanged(RouteDiscoveryPreference.Builder(features.toList(), false).build())
        idleMain()
    }

    private fun MediaRoute2ProviderService.createSession(routeId: String) {
        val requestId = 1L
        MediaRoute2ProviderService::class.java.getDeclaredMethod("addRequestId", Long::class.java).apply { isAccessible = true }.invoke(this, requestId)
        onCreateSession(requestId, "org.example", routeId, null)
        idleMain()
    }

    /** The devices of `CastLab`. */
    private fun announceAll(tvPort: Int = unusedPort()) {
        // There is no need to ask them
        val app = CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID
        for (id in listOf("tv", "speaker")) CastAppAvailabilityCache.instance.putAll(id, mapOf(app to true))
        CastAppAvailabilityCache.instance.putAll("legacy", mapOf(app to false))
        network.announce(
            castService("TV", castRecords("tv", "Living Room TV") + ("ca" to "5"), InetAddress.getByName(LOCALHOST), tvPort),
            castService("Speaker", castRecords("speaker", "Kitchen Speaker", model = "Nest Audio") + ("ca" to "4"), port = 8010),
            castService("Group", castRecords("group", "Home Group", model = "Google Cast Group") + ("ca" to "36"), port = 32123),
            castService("Legacy", castRecords("legacy", "Legacy Display") + ("ca" to "5"))
        )
    }

    @Test
    fun `can be bound by both kinds of routers`() {
        assertNotNull(service.onBind(Intent(MediaRouteProviderService.SERVICE_INTERFACE)))
        assertNotNull(service.onBind(Intent(MediaRoute2ProviderService.SERVICE_INTERFACE)))
        assertTrue(service.mediaRouteProvider is CastMediaRouteProvider)
        controller.destroy()
    }

    @Test
    fun `system gets to know the routes`() {
        val router = bindMediaRouter2()
        val category = CastMediaControlIntent.categoryForCast(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID)
        router.request(category, MediaRoute2Info.FEATURE_REMOTE_PLAYBACK)
        announceAll()

        val routes = router.routes()
        val (tv, speaker, group) = listOf("Living Room TV", "Kitchen Speaker", "Home Group").map { routes[it]!! }
        val common = setOf(
            category, CastMediaControlIntent.CATEGORY_CAST, CastMediaControlIntent.CATEGORY_CAST_REMOTE_PLAYBACK, MediaRoute2Info.FEATURE_REMOTE_PLAYBACK
        )
        val audio = MediaRoute2Info.FEATURE_REMOTE_AUDIO_PLAYBACK
        assertEquals(common + audio + MediaRoute2Info.FEATURE_REMOTE_VIDEO_PLAYBACK, tv.features.toSet())
        assertEquals(tv.features.distinct(), tv.features)
        assertEquals(common + audio, speaker.features.toSet())
        assertEquals(speaker.features.distinct(), speaker.features)
        assertEquals(common + "android.media.route.feature.REMOTE_GROUP_PLAYBACK", group.features.toSet())
        assertEquals(group.features.distinct(), group.features)
        assertEquals(listOf(20, 50, 50), listOf(tv, speaker, group).map { it.volumeMax })
        assertEquals(listOf(MediaRoute2Info.TYPE_REMOTE_TV, MediaRoute2Info.TYPE_REMOTE_SPEAKER, MediaRoute2Info.TYPE_GROUP), listOf(tv, speaker, group).map { it.type })
        assertEquals(listOf("Chromecast Ultra", "Nest Audio", "Google Cast Group"), listOf(tv, speaker, group).map { it.description.toString() })
        for (route in listOf(tv, speaker, group)) {
            assertEquals(MediaRoute2Info.PLAYBACK_VOLUME_FIXED, route.volumeHandling)
            assertEquals(MediaRoute2Info.CONNECTION_STATE_DISCONNECTED, route.connectionState)
        }
        assertEquals(setOf("tv"), tv.deduplicationIds)

        // It can't run what was asked for. Note that MediaRouter adds features to everything that is a TV.
        assertEquals(emptySet<String>(), routes["Legacy Display"]!!.features.toSet() intersect setOf(category, MediaRoute2Info.FEATURE_REMOTE_PLAYBACK))

        controller.destroy()
        idleMain()
    }

    @Test
    fun `output switcher can select and release routes`() {
        val router = bindMediaRouter2()
        router.request(MediaRoute2Info.FEATURE_REMOTE_PLAYBACK)
        // It never answers, the connection would otherwise fail at some point
        val tv = ServerSocket(0, 1, InetAddress.getByName(LOCALHOST))
        announceAll(tv.localPort)
        val route = router.routes()["Living Room TV"]!!
        router.createSession(route.id)
        val session: RoutingSessionInfo = router.allSessionInfo.single()
        assertEquals(listOf(route.id), session.selectedRoutes)
        assertEquals("Living Room TV", session.name)
        assertEquals(20, session.volumeMax)
        assertNotNull(CastSessionRegistry.getSession("tv"))
        router.onReleaseSession(MediaRoute2ProviderService.REQUEST_ID_NONE, session.id)
        idleMain()
        assertEquals(emptyList<RoutingSessionInfo>(), router.allSessionInfo)
        eventually("connection to be closed") { CastSessionRegistry.getSession("tv") == null }
        tv.close()
        controller.destroy()
        idleMain()
    }

    @Test
    fun `nothing is left when it is destroyed`() {
        bindMediaRouter2().request(MediaRoute2Info.FEATURE_REMOTE_PLAYBACK)
        assertEquals(1, network.discoveryListeners.size)
        assertTrue(network.isMulticastLockHeld)
        controller.destroy()
        idleMain()
        assertEquals(0, network.discoveryListeners.size)
        assertFalse(network.isMulticastLockHeld)
    }

    // Manifest

    private val manifest = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(File("src/main/AndroidManifest.xml")).documentElement

    private fun Element.children(name: String): List<Element> = getElementsByTagName(name).let { list -> (0 until list.length).map { list.item(it) as Element } }

    private fun Element.android(name: String): String = getAttributeNS("http://schemas.android.com/apk/res/android", name)

    private fun declaration(className: String): Element = manifest.children("service").single { it.android("name") == className }

    @Test
    fun `services are declared`() {
        val expected = mapOf(
            CastMediaRouteProviderService::class.java to setOf("android.media.MediaRouteProviderService", "android.media.MediaRoute2ProviderService"),
            CastDeviceControllerService::class.java to setOf("com.google.android.gms.cast.service.BIND_CAST_DEVICE_CONTROLLER_SERVICE"),
            CastFirstPartyService::class.java to setOf("com.google.android.gms.cast.firstparty.START")
        )
        for ((service, actions) in expected) {
            val declaration = declaration(service.name)
            assertEquals(service.name, "true", declaration.android("exported"))
            assertEquals(actions, declaration.children("action").map { it.android("name") }.toSet())
        }
        assertEquals(MediaRouteProviderService.SERVICE_INTERFACE, "android.media.MediaRouteProviderService")
        assertEquals(MediaRoute2ProviderService.SERVICE_INTERFACE, "android.media.MediaRoute2ProviderService")
    }

    @Test
    fun `permissions are declared`() {
        assertTrue("android.permission.CHANGE_WIFI_MULTICAST_STATE" in manifest.children("uses-permission").map { it.android("name") })
    }
}
