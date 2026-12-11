/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast

import android.app.Activity
import android.app.ActivityManager
import android.os.Bundle
import androidx.mediarouter.media.MediaRouter
import androidx.preference.PreferenceManager
import com.google.android.gms.cast.CastDevice
import com.google.android.gms.cast.firstparty.internal.ICastFirstPartyService
import com.google.android.gms.cast.firstparty.internal.ICastSettingsCallback
import com.google.android.gms.cast.internal.IBundleCallback
import com.google.android.gms.cast.internal.ICastService
import com.google.android.gms.common.api.ApiMetadata
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.cast.protocol.CastAppAvailabilityCache
import org.microg.gms.cast.protocol.CastNamespaces
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/**
 * All of Cast at once: an app with the module that it loads from GMS, the media route provider and the services of GMS that it uses, and
 * receivers it connects to over the network. Nothing in between is replaced, and what apps and GMS tell each other is parceled.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = LabApplication::class)
class CastEndToEndTest {
    private val context = RuntimeEnvironment.getApplication()
    private val lab = CastLab()
    private val receivers = LabReceivers()
    private val tv = receivers.tv
    private lateinit var app: LabApp

    private val crashes = CopyOnWriteArrayList<Throwable>()
    private val previousHandler = Thread.getDefaultUncaughtExceptionHandler()

    @Before
    fun setUp() {
        Thread.setDefaultUncaughtExceptionHandler { _, e -> crashes.add(e) }
        RemoteBinder.failures.clear()
        CastAppAvailabilityCache.instance.clear()
        lab.gms.install()
        receivers.all.forEach { lab.mdns.announce(it.device) }
    }

    @After
    fun tearDown() {
        try {
            if (::app.isInitialized) app.close()
            lab.gms.destroy()
            await("end of everything") {
                lab.gms.pool.connectionCount == 0 && receivers.all.all { it.connections.isEmpty() } && CastSessionRegistry.getSessions().isEmpty()
                        && !lab.mdns.isMulticastLockHeld && !lab.mdns.isDiscovering
            }
            assertEquals(emptyList<Throwable>(), crashes + RemoteBinder.failures)
        } finally {
            receivers.close()
            Thread.setDefaultUncaughtExceptionHandler(previousHandler)
        }
    }

    // What apps and their users do

    private fun await(what: String, block: () -> Boolean) = lab.await(what, { state() }, block = block)

    private fun state(): String {
        if (!::app.isInitialized) return ""
        val routes = app.router.routes.map { "${it.name} ${it.supportsControlCategory(LabApp.CATEGORY)} ${it.connectionState} ${it.volume}" }
        return "events=${app.events} ${app.castState} client=${app.sessions.lastOrNull()?.client?.events} routes=$routes selected=${app.router.selectedRoute.name} received=${tv.received.filter { it.type != "PING" }.takeLast(6)}"
    }

    private fun select(receiver: LabReceiver = tv) {
        val name = receiver.device.name
        await("route to $name") { name in app.routeNames }
        app.select(name)
    }

    private fun connect(receiver: LabReceiver = tv): LabApp.Session {
        select(receiver)
        await("connection to ${receiver.device.name}") { app.isConnected }
        assertEquals(receiver.app!!.sessionId, app.session!!.session.sessionId)
        await("cast state") { app.castState == "CONNECTED" }
        return app.session!!
    }

    private fun end(stopCasting: Boolean) {
        app.end(stopCasting)
        await("end of session") { app.session == null && lab.gms.pool.connectionCount == 0 }
        assertTrue(app.router.selectedRoute.isDefault)
    }

    private fun LabApp.Session.echo(text: String) {
        client!!.registerNamespace(LAB_NAMESPACE)
        val id = send(text)
        await("echo of $text") { "echo of $text" in messages && id in client!!.sent }
    }

    private fun LabApp.Session.load() {
        media(
            "LOAD", "autoplay" to true, "currentTime" to 0,
            "media" to JSONObject().put("contentId", "https://example.org/video.mp4").put("contentType", "video/mp4").put("streamType", "BUFFERED")
        )
        awaitPlayerState("PLAYING")
    }

    private fun LabApp.Session.awaitPlayerState(state: String) = await("player that is $state") { media?.optString("playerState") == state }

    private fun launches(receiver: LabReceiver = tv) = receiver.received("LAUNCH").size

    /** The app is started again after its process died. */
    private fun startAgain(tellsChanges: Boolean = true) {
        inForeground(false)
        app = LabApp(lab.gms, tellsChanges = tellsChanges)
        lab.pass(100)
        assertEquals(emptyList<String>(), app.events)
        inForeground(true)
        Robolectric.buildActivity(Activity::class.java).create().start().resume()
    }

    private fun inForeground(inForeground: Boolean) {
        val process = ActivityManager.RunningAppProcessInfo(context.packageName, 1234, null)
        process.importance =
            if (inForeground) ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND else ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED
        shadowOf(context.getSystemService(ActivityManager::class.java)).setProcesses(listOf(process))
    }

    private val savedSession: JSONObject?
        get() = PreferenceManager.getDefaultSharedPreferences(context).getString("googlecast-savedSessionState", null)?.let { JSONObject(it) }

    // Devices

    @Test
    fun `offers receivers that can run the app`() {
        app = LabApp(lab.gms)
        assertEquals("NO_DEVICES_AVAILABLE", app.castState)
        await("devices") { app.routeNames.size == 3 && app.castState == "NOT_CONNECTED" }
        await("answer of legacy device") { receivers.legacy.received("GET_APP_AVAILABILITY").isNotEmpty() && receivers.legacy.connections.isEmpty() }
        lab.pass(300)
        assertEquals(listOf("Home Group", "Kitchen Speaker", "Living Room TV"), app.routeNames)
        assertEquals(listOf("NOT_CONNECTED"), app.castStates)
        // It is there, but not for this app
        assertFalse(app.route("Legacy Display")!!.supportsControlCategory(LabApp.CATEGORY))
        // They are not asked, as they can do what their members can do
        assertEquals(0, receivers.group.received("GET_APP_AVAILABILITY").size)

        val device = CastDevice.getFromBundle(app.route("Living Room TV")!!.extras)
        assertEquals(tv.device.id, device.deviceId)
        assertEquals("Chromecast", device.modelName)
        assertEquals(tv.device.port, device.servicePort)
        assertTrue(device.hasCapability(CastDevice.CAPABILITY_VIDEO_OUT))
    }

    @Test
    fun `notices devices that leave and come back`() {
        // There is only a button, nobody has opened its dialog
        app = LabApp(lab.gms, isActivelyScanning = false)
        await("devices") { app.routeNames.size == 3 }
        assertTrue(lab.mdns.isMulticastLockHeld)
        lab.mdns.withdraw(receivers.speaker.device)
        await("goodbye") { app.routeNames == listOf("Home Group", "Living Room TV") }
        lab.mdns.announce(receivers.speaker.device)
        await("return") { app.routeNames == listOf("Home Group", "Kitchen Speaker", "Living Room TV") }

        lab.mdns.withdraw(*receivers.all.map { it.device }.toTypedArray())
        await("nothing") { app.routeNames.isEmpty() && app.castState == "NO_DEVICES_AVAILABLE" }
        lab.mdns.announce(tv.device)
        await("return of TV") { app.routeNames == listOf("Living Room TV") && app.castState == "NOT_CONNECTED" }
        connect().echo("still there")
    }

    @Test
    fun `receiver that is in use stays`() {
        app = LabApp(lab.gms)
        val session = connect()
        lab.mdns.withdraw(tv.device)
        lab.pass(500)
        assertTrue("Living Room TV" in app.routeNames)
        session.echo("still there")
        end(true)
        await("goodbye") { "Living Room TV" !in app.routeNames }
    }

    /** Apps with a recent Cast SDK that don't use `MediaRouter2` are not told once a receiver turns out to be able to run their app. */
    @Test
    fun `devices that can run the app become available later`() {
        tv.availabilityDelayMs = 1_000
        lab.mdns.withdraw(receivers.speaker.device, receivers.group.device, receivers.legacy.device)
        app = LabApp(lab.gms, tellsChanges = false, isActivelyScanning = false)
        await("route that is not offered yet") { app.route("Living Room TV") != null }
        assertEquals(emptyList<String>(), app.routeNames)
        assertEquals("NO_DEVICES_AVAILABLE", app.castState)
        await("cast state") { app.castState == "NOT_CONNECTED" }
        assertEquals(listOf("Living Room TV"), app.routeNames)
        connect().echo("found")
    }

    // Sessions

    private fun playMedia(metadata: ApiMetadata?) {
        app = LabApp(lab.gms, metadata)
        val session = connect()
        assertEquals(listOf("starting", "started"), app.events)
        assertEquals(listOf("NOT_CONNECTED", "CONNECTING", "CONNECTED"), app.castStates)
        val metadataOfApp = session.client!!.appMetadata!!
        assertEquals(LAB_APP, metadataOfApp.applicationId)
        assertEquals("Default Media Receiver", metadataOfApp.name)
        assertEquals(listOf(CastNamespaces.MEDIA, LAB_NAMESPACE), metadataOfApp.supportedNamespaces)
        await("status of route") { app.router.selectedRoute.connectionState == MediaRouter.RouteInfo.CONNECTION_STATE_CONNECTED }

        session.load()
        session.media("PAUSE")
        session.awaitPlayerState("PAUSED")
        session.media("SEEK", "currentTime" to 45)
        await("seek") { session.media!!.getInt("currentTime") == 45 }
        session.media("PLAY")
        session.awaitPlayerState("PLAYING")
        assertEquals(45, session.media!!.getInt("currentTime"))
        session.echo("hello")

        // All of it to the app itself, which was connected to before
        val connects = tv.received("CONNECT").map { it.message.destinationId }
        assertEquals(listOf("receiver-0", tv.app!!.transportId), connects.distinct().takeLast(2))
        assertTrue(tv.received("LOAD").single().message.sourceId.startsWith(context.packageName))
        assertEquals(1, launches())

        end(true)
        assertEquals(listOf("starting", "started", "ending", "ended 2161"), app.events)
        await("end of app") { tv.app == null }
        assertEquals(1, tv.received("STOP").size)
    }

    @Test
    fun `plays media`() = playMedia(ApiMetadata.DEFAULT)

    @Test
    fun `plays media with an old Cast SDK`() = playMedia(null)

    @Test
    fun `plays media with a Cast SDK that skips its metadata`() = playMedia(ApiMetadata.SKIP)

    @Test
    fun `exchanges messages with app`() {
        app = LabApp(lab.gms)
        val session = connect()
        // Nobody wants to know
        session.send("ignored")
        await("message") { tv.received.any { it.message.payloadUtf8 == "ignored" } }
        lab.pass(200)
        session.echo("text 📺")
        assertFalse("echo of ignored" in session.messages)
        session.send(byteArrayOf(1, 2, 3, -1))
        await("binary message") { "[-1, 3, 2, 1]" in session.messages }

        session.client!!.unregisterNamespace(LAB_NAMESPACE)
        val count = session.messages.size
        val id = session.send("unheard")
        await("message") { id in session.client!!.sent }
        lab.pass(200)
        assertEquals(count, session.messages.size)

        // Not for apps
        val requestId = 4711L
        session.client!!.send(CastNamespaces.RECEIVER, "{\"type\":\"STOP\"}", requestId)
        await("failure") { session.client!!.events.any { it.startsWith("send failed $requestId") } }
        assertNotNull(tv.app)
    }

    @Test
    fun `changes volume`() {
        app = LabApp(lab.gms)
        val session = connect()
        val client = session.client!!
        val route = app.router.selectedRoute
        await("volume of route") { route.volume == 10 && route.volumeMax == 20 && route.volumeHandling == MediaRouter.RouteInfo.PLAYBACK_VOLUME_VARIABLE }

        // By the app
        await("status") { client.statuses.isNotEmpty() }
        client.setVolume(0.35)
        await("volume set by app") { tv.level == 0.35 && client.statuses.last().volume == 0.35 && route.volume == 7 }
        client.setMute(true)
        await("mute") { tv.isMuted && client.statuses.last().isMute && route.volume == 0 }
        client.setMute(false)
        await("unmute") { !tv.isMuted && !client.statuses.last().isMute && route.volume == 7 }

        // By the volume keys
        route.requestSetVolume(12)
        await("volume set by route") { Math.abs(tv.level - 0.6) < 0.001 && Math.abs(client.statuses.last().volume - 0.6) < 0.001 && route.volume == 12 }
        client.setMute(true)
        await("mute") { tv.isMuted && route.volume == 0 }
        route.requestUpdateVolume(1)
        await("louder") { !tv.isMuted && Math.abs(tv.level - 0.65) < 0.001 && route.volume == 13 }
    }

    @Test
    fun `many changes of volume`() {
        tv.level = 0.3
        app = LabApp(lab.gms)
        connect()
        val route = app.router.selectedRoute
        await("volume of route") { route.volume == 6 }
        repeat(10) {
            app.router.selectedRoute.requestUpdateVolume(1)
            lab.pass(20)
        }
        await("volume") { Math.abs(tv.level - 0.8) < 0.001 && route.volume == 16 }
        lab.pass(500)
        assertEquals(16, route.volume)
        val levels = tv.received("SET_VOLUME").map { it.json!!.getJSONObject("volume").getDouble("level") }
        assertTrue("$levels", levels.size in 1..10)
        assertEquals(levels.sorted(), levels)

        // The last one counts
        repeat(10) { app.router.selectedRoute.requestSetVolume(15 - it) }
        await("volume") { Math.abs(tv.level - 0.3) < 0.001 && route.volume == 6 }
        lab.pass(300)
        assertEquals(0.3, tv.level, 0.001)
        assertTrue(tv.received("SET_VOLUME").size - levels.size < 10)
    }

    @Test
    fun `resumes after connection was lost`() {
        app = LabApp(lab.gms)
        val session = connect()
        session.load()
        val transportId = tv.app!!.transportId
        tv.dropConnections()
        await("suspension") { app.events.any { it.startsWith("suspended") } }
        await("resumption") { app.events.last() == "resumed true" && app.castState == "CONNECTED" }
        assertEquals(listOf("CONNECTED", "CONNECTING", "CONNECTED"), app.castStates.takeLast(3))
        assertTrue(app.router.selectedRoute.name == "Living Room TV")
        await("connection to app") { tv.connections.single().virtualConnections.any { it.second == transportId } }

        session.echo("again")
        session.media("PAUSE")
        session.awaitPlayerState("PAUSED")
        assertEquals(1, launches())
        assertEquals(session, app.session)
    }

    @Test
    fun `resumes after message that is too long`() {
        app = LabApp(lab.gms)
        val session = connect()
        session.echo("before")
        tv.sendOversizedFrame(128 * 1024)
        await("resumption") { app.events.last() == "resumed true" }
        assertTrue(app.events.any { it.startsWith("suspended") })
        session.echo("after")
        assertEquals(1, launches())
    }

    @Test
    fun `connection that is lost for good`() {
        app = LabApp(lab.gms)
        connect()
        tv.close()
        await("suspension") { app.events.any { it.startsWith("suspended") } }
        end(true)
        assertTrue(app.events.last().startsWith("ended"))
    }

    @Test
    fun `speaker group has a port of its own`() {
        app = LabApp(lab.gms)
        val session = connect(receivers.group)
        val port = receivers.group.device.port
        assertTrue(port != 8009)
        assertEquals(port, CastDevice.getFromBundle(app.router.selectedRoute.extras).servicePort)
        assertEquals(port, CastSessionRegistry.getSessions().single().port)
        session.echo("group")
        assertEquals(1, receivers.group.connections.size)
        assertEquals(0, tv.connections.size)
        end(true)
        assertNull(receivers.group.app)
    }

    @Test
    fun `joins app that is already running`() {
        val sessionId = tv.launch().sessionId
        app = LabApp(lab.gms)
        val session = connect()
        assertEquals(sessionId, session.session.sessionId)
        assertEquals("app connected false", session.client!!.events.single { it.startsWith("app connected") })
        session.echo("joined")
        assertEquals(0, launches())
    }

    @Test
    fun `launch that takes long`() {
        tv.launchDelayMs = 2_500
        tv.sendsLaunchStatus = true
        app = LabApp(lab.gms)
        val session = connect()
        assertEquals(listOf("starting", "started"), app.events)
        assertEquals(1, launches())
        assertEquals(listOf("app connected true"), session.client!!.events.filter { it.startsWith("app connected") || it.startsWith("app failed") })
        session.echo("patience")
        lab.pass(500)
        assertEquals(listOf("starting", "started"), app.events)
    }

    @Test
    fun `resumes session after process died`() {
        app = LabApp(lab.gms)
        connect().load()
        val sessionId = tv.app!!.sessionId
        assertEquals(sessionId, savedSession!!.getString("SESSION_ID"))
        assertEquals(LabApp.CATEGORY, savedSession!!.getString("CATEGORY"))
        app.die()
        await("disconnection") { tv.connections.isEmpty() && lab.gms.pool.connectionCount == 0 }
        assertEquals(sessionId, tv.app!!.sessionId)

        startAgain()
        await("resumption") { app.isConnected && app.castState == "CONNECTED" }
        assertEquals(listOf("resuming", "resumed false"), app.events)
        assertEquals(sessionId, app.session!!.session.sessionId)
        assertEquals("Living Room TV", app.router.selectedRoute.name)
        app.session!!.run {
            echo("back")
            media("GET_STATUS")
            awaitPlayerState("PLAYING")
        }
        assertEquals(1, launches())

        end(true)
        assertNull(tv.app)
        assertNull(savedSession)
    }

    /** See `devices that can run the app become available later`. */
    @Test
    fun `resumes session once its device can run the app`() {
        app = LabApp(lab.gms, tellsChanges = false)
        val sessionId = connect().session.sessionId
        app.die()
        lab.mdns.withdraw(tv.device)
        await("disconnection") { tv.connections.isEmpty() && lab.gms.pool.connectionCount == 0 }
        CastAppAvailabilityCache.instance.clear()
        tv.availabilityDelayMs = 1_000

        startAgain(tellsChanges = false)
        await("attempt") { app.events == listOf("resuming") }
        lab.pass(500)
        lab.mdns.announce(tv.device)
        await("route that is not offered yet") { app.route("Living Room TV") != null }
        assertEquals(listOf("resuming"), app.events)
        await("resumption") { app.isConnected }
        assertEquals(listOf("resuming", "resumed false"), app.events)
        assertEquals(sessionId, app.session!!.session.sessionId)
        app.session!!.echo("back")
        assertEquals(1, launches())
    }

    @Test
    fun `does not resume session whose app is gone`() {
        app = LabApp(lab.gms)
        connect()
        app.die()
        await("disconnection") { tv.connections.isEmpty() }
        val other = tv.launch()
        startAgain()
        await("failure") { app.events.lastOrNull()?.startsWith("resume failed") == true && app.session == null }
        assertNull(savedSession)
        assertEquals(1, launches())
        assertEquals(other, tv.app)
        connect()
    }

    @Test
    fun `app keeps running`() {
        app = LabApp(lab.gms)
        val sessionId = connect().session.sessionId
        end(false)
        lab.pass(300)
        assertEquals(sessionId, tv.app!!.sessionId)
        assertEquals(0, tv.received("STOP").size)
        assertEquals(sessionId, connect().session.sessionId)
        assertEquals(1, launches())
        end(true)
        assertNull(tv.app)
    }

    /** With `MediaRouter2`, the route of a session that ends is always stopped. */
    @Test
    fun `app keeps running if its route is stopped`() {
        app = LabApp(lab.gms, stopsRoute = true)
        val sessionId = connect().session.sessionId
        app.end(false)
        app.router.unselect(MediaRouter.UNSELECT_REASON_STOPPED)
        await("end of session") { app.session == null && lab.gms.pool.connectionCount == 0 }
        lab.pass(300)
        assertEquals(sessionId, tv.app!!.sessionId)
        assertEquals(0, tv.received("STOP").size)

        assertEquals(sessionId, connect().session.sessionId)
        end(true)
        assertNull(tv.app)
        assertEquals(1, tv.received("STOP").size)
    }

    @Test
    fun `switches to another receiver`() {
        app = LabApp(lab.gms)
        connect()
        connect(receivers.speaker).echo("speaker")
        await("disconnection") { tv.connections.isEmpty() }
        assertTrue("${app.events}", app.events.any { it.startsWith("ended") })
        assertEquals("started", app.events.last())
    }

    @Test
    fun `app that ends on its own`() {
        app = LabApp(lab.gms)
        connect()
        tv.launch()
        await("end of session") { app.session == null }
        assertEquals("ended 2055", app.events.last())
        await("route") { app.router.selectedRoute.isDefault }
        connect().echo("again")
    }

    @Test
    fun `selects and ends in quick succession`() {
        app = LabApp(lab.gms)
        await("devices") { app.routeNames.size == 3 }
        repeat(20) {
            app.select(if (it % 4 == 3) "Kitchen Speaker" else "Living Room TV")
            lab.pass(if (it % 3 == 0) 120L else 15L)
            app.end(it % 2 == 0)
            lab.pass(if (it % 5 == 0) 60L else 5L)
        }
        await("end of session") { app.session == null && lab.gms.pool.connectionCount == 0 }
        await("disconnection") { receivers.all.all { it.connections.isEmpty() } }
        connect().echo("still works")
    }

    @Test
    fun `apps share a receiver`() {
        app = LabApp(lab.gms)
        val session = connect()
        val device = CastDevice.getFromBundle(app.router.selectedRoute.extras)
        val other = LabClient(lab.gms, device, "org.example.other")
        other.connect()
        await("connection") { "connected 0" in other.events }
        other.launch()
        await("app") { other.sessionId != null }
        assertEquals(tv.app!!.sessionId, other.sessionId)
        assertEquals(1, launches())
        assertEquals(1, tv.connections.size)
        assertEquals(1, lab.gms.pool.connectionCount)

        other.die()
        await("death") { CastSessionRegistry.getSessions().single().packageNames.count { it == "org.example.other" } == 0 }
        session.echo("alive")
        assertEquals(listOf("starting", "started"), app.events)
        assertEquals(1, tv.connections.size)
        app.die()
        await("end") { lab.gms.pool.connectionCount == 0 && tv.connections.isEmpty() }
        assertNotNull(tv.app)
    }

    // Services

    private class Bundles : IBundleCallback.Stub() {
        val bundles = ArrayList<Bundle>()
        val remote: IBundleCallback = IBundleCallback.Stub.asInterface(RemoteBinder(this))

        override fun onBundle(bundle: Bundle, metadata: ApiMetadata?) {
            bundles.add(bundle)
        }
    }

    private class Settings : ICastSettingsCallback.Stub() {
        val settings = ArrayList<Bundle>()
        val remote: ICastSettingsCallback = ICastSettingsCallback.Stub.asInterface(RemoteBinder(this))

        override fun onCastSettings(settings: Bundle, metadata: ApiMetadata?) {
            this.settings.add(settings)
        }
    }

    @Test
    fun `services of GMS`() {
        for (metadata in listOf(null, ApiMetadata.DEFAULT, ApiMetadata.SKIP)) {
            val cast = LabConnection(lab.gms.controllerService, 161, context.packageName)
            assertEquals(0, cast.statusCode)
            val callback = Bundles()
            val flag = "com.google.android.gms.cast.FLAG_OUTPUT_SWITCHER_ENABLED"
            ICastService.Stub.asInterface(cast.binder).getFeatureFlags(callback.remote, arrayOf(flag), metadata)
            assertTrue(callback.bundles.single().containsKey(flag))

            val firstParty = LabConnection(lab.gms.firstPartyService, 122, context.packageName)
            assertEquals(0, firstParty.statusCode)
            val settings = Settings()
            ICastFirstPartyService.Stub.asInterface(firstParty.binder).getCastSettings(settings.remote, metadata)
            assertEquals(1, settings.settings.size)
        }
    }
}
