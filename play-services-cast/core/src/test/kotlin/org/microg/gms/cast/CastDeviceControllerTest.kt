/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast

import android.os.Binder
import android.os.Bundle
import android.os.DeadObjectException
import android.os.IBinder
import com.google.android.gms.cast.ApplicationMetadata
import com.google.android.gms.cast.ApplicationStatus
import com.google.android.gms.cast.CastDevice
import com.google.android.gms.cast.CastDeviceStatus
import com.google.android.gms.cast.CastStatusCodes
import com.google.android.gms.cast.EqualizerBandSettings
import com.google.android.gms.cast.EqualizerSettings
import com.google.android.gms.cast.JoinOptions
import com.google.android.gms.cast.LaunchOptions
import com.google.android.gms.cast.internal.IBundleCallback
import com.google.android.gms.cast.internal.ICastDeviceControllerListener
import com.google.android.gms.common.api.ApiMetadata
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.internal.BinderWrapper
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.cast.protocol.CastClientTls
import org.microg.gms.cast.protocol.CastConnectionPool
import org.microg.gms.cast.protocol.CastExecutors
import org.microg.gms.cast.protocol.CastMessage
import org.microg.gms.cast.protocol.CastNamespaces
import org.microg.gms.cast.protocol.CastSocketStatus
import org.microg.gms.cast.protocol.CastTransportConfig
import org.microg.gms.cast.protocol.DEFAULT_MEDIA_RECEIVER
import org.microg.gms.cast.protocol.FakeCastReceiver
import org.microg.gms.cast.protocol.LOCALHOST
import org.microg.gms.cast.protocol.eventually
import org.microg.gms.cast.protocol.fastConfig
import org.microg.gms.cast.protocol.unusedPort
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A binder whose owner can die. */
open class MortalBinder : Binder() {
    val recipients = CopyOnWriteArrayList<IBinder.DeathRecipient>()

    @Volatile
    var isDead = false

    override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {
        if (isDead) throw DeadObjectException()
        recipients.add(recipient)
    }

    override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean = recipients.remove(recipient)

    fun die() {
        isDead = true
        recipients.forEach { it.binderDied() }
    }
}

class RecordingListener : ICastDeviceControllerListener.Stub() {
    val binder = MortalBinder()
    val events = CopyOnWriteArrayList<String>()
    val metadata = CopyOnWriteArrayList<ApplicationMetadata>()
    val statuses = CopyOnWriteArrayList<CastDeviceStatus>()

    override fun asBinder(): IBinder = binder

    private fun add(event: String) {
        if (binder.isDead) throw DeadObjectException()
        events.add(event)
    }

    override fun onDisconnected(reason: Int) = add("disconnected $reason")

    override fun onApplicationConnectionSuccess(metadata: ApplicationMetadata, applicationStatus: String?, sessionId: String?, wasLaunched: Boolean) {
        this.metadata.add(metadata)
        add("app connected ${metadata.applicationId} $applicationStatus $wasLaunched")
    }

    override fun onApplicationConnectionFailure(statusCode: Int) = add("app failed $statusCode")
    override fun onStatusReceived(string: String?, double1: Double, boolean1: Boolean) = add("status received")
    override fun onTextMessageReceived(namespace: String?, message: String?) = add("text $namespace $message")
    override fun onBinaryMessageReceived(namespace: String?, data: ByteArray?) = add("binary $namespace ${data?.toList()}")
    override fun onApplicationDisconnectFailed(statusCode: Int) = add("leave failed $statusCode")
    override fun onStopApplicationFailed(statusCode: Int) = add("stop failed $statusCode")
    override fun onApplicationDisconnected(statusCode: Int) = add("app disconnected $statusCode")
    override fun onSendMessageFailure(response: String?, requestId: Long, statusCode: Int) = add("send failed $response $requestId $statusCode")
    override fun onSendMessageSuccess(response: String?, requestId: Long) = add("sent $response $requestId")
    override fun onApplicationStatusChanged(applicationStatus: ApplicationStatus) = add("app status ${applicationStatus.applicationStatus}")
    override fun onConnectedWithResult(statusCode: Int) = add("connected $statusCode")
    override fun onConnectionSuspended(reason: Int) = add("suspended $reason")

    override fun onDeviceStatusChanged(deviceStatus: CastDeviceStatus) {
        statuses.add(deviceStatus)
    }

    fun await(event: String, count: Int = 1) = eventually("$count times $event in $events") { events.count { it == event } >= count }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class CastDeviceControllerTest {
    private val namespace = "urn:x-cast:test"
    private val receiver = FakeCastReceiver()
    private var pool = CastConnectionPool(fastConfig())
    private val controllers = ArrayList<CastDeviceControllerImpl>()
    private val listener = RecordingListener()
    private val callbacks = MortalBinder()

    @After
    fun tearDown() {
        controllers.forEach { it.dispose() }
        receiver.close()
        eventually { pool.connectionCount == 0 }
    }

    private fun extras(port: Int = receiver.port) = Bundle().apply {
        CastDevice("device", "Living Room", InetAddress.getByName(LOCALHOST), port, "05", "Living Room", "Chromecast", null, 0, 5).putInBundle(this)
        putString("connectionless_client_record_id", "0")
    }

    private fun controller(extras: Bundle? = extras(), binder: IBinder? = callbacks, packageName: String = "org.example"): CastDeviceControllerImpl =
        CastDeviceControllerImpl(packageName, extras, binder, pool).also { controllers.add(it) }

    private fun connected(listener: RecordingListener = this.listener, binder: IBinder? = callbacks): CastDeviceControllerImpl = controller(binder = binder).also {
        it.registerListener(listener, null)
        it.connect(null)
        listener.await("connected 0")
    }

    private fun CastDeviceControllerImpl.launch(appId: String = DEFAULT_MEDIA_RECEIVER): CastDeviceControllerImpl {
        val count = listener.metadata.size
        launchApplication(appId, LaunchOptions(), null)
        eventually("launch in ${listener.events}") { listener.metadata.size > count }
        return this
    }

    /** Waits until all that was asked for before has been handled, which may take several steps. */
    private fun settle() = repeat(5) {
        val done = CountDownLatch(1)
        CastExecutors.onControl { done.countDown() }
        assertTrue(done.await(5, TimeUnit.SECONDS))
    }

    // Connection

    @Test
    fun `connects only when asked to`() {
        val controller = controller()
        controller.registerListener(listener, null)
        settle()
        assertEquals(0, pool.connectionCount)
        controller.connect(null)
        listener.await("connected 0")
        val status = eventually { listener.statuses.firstOrNull() }
        assertEquals(0.5, status.volume, 0.0)
        assertFalse(status.isMute)
        assertEquals(1, status.activeInputState)
        assertEquals(0, status.standbyState)
        assertEquals(0.05, status.stepInterval, 0.0)
        assertNull(status.applicationMetadata)
        assertNull(status.equalizerSettings)
        assertEquals(listOf("connected 0"), listener.events)

        // Nothing new
        controller.connect(null)
        listener.await("connected 0", 2)
        assertEquals(1, receiver.connections.size)
        assertEquals("org.example", receiver.awaitReceived(CastNamespaces.CONNECTION, "CONNECT").json!!.getJSONObject("origin").getString("package"))
    }

    @Test
    fun `receiver that can not be reached`() {
        val controller = controller(extras(unusedPort()))
        controller.registerListener(listener, null)
        controller.connect(null)
        listener.await("connected ${CastSocketStatus.IO_ERROR}")
        assertEquals(1, listener.events.size)
        assertEquals(0, pool.connectionCount)
    }

    @Test
    fun `receiver is missing`() {
        for (extras in listOf(null, Bundle())) {
            val listener = RecordingListener()
            val controller = controller(extras)
            controller.registerListener(listener, null)
            controller.connect(null)
            listener.await("connected ${CommonStatusCodes.DEVELOPER_ERROR}")
            controller.launchApplication("A", null, null)
            listener.await("app failed ${CommonStatusCodes.DEVELOPER_ERROR}")
            controller.sendMessage(namespace, "{}", 5, null)
            listener.await("send failed $namespace 5 ${CommonStatusCodes.DEVELOPER_ERROR}")
        }
    }

    @Test
    fun `nothing blocks the binder thread`() = ServerSocket(0, 5, InetAddress.getByName(LOCALHOST)).use { silent ->
        pool = CastConnectionPool(CastTransportConfig(tls = CastClientTls(handshakeTimeoutMs = 60_000)))
        val started = System.nanoTime()
        val controller = controller(extras(silent.localPort))
        controller.registerListener(listener, null)
        controller.connect(null)
        controller.registerNamespace(namespace, null)
        controller.launchApplication("A", LaunchOptions(), null)
        controller.joinApplication("A", null, JoinOptions(), null)
        controller.sendMessage(namespace, "{}", 1, null)
        controller.setVolume(0.5, 0.0, false, null)
        controller.setMute(true, 0.0, false, null)
        controller.requestStatus(null)
        controller.stopApplication(null, null)
        controller.leaveApplication(null)
        controller.unregisterNamespace(namespace, null)
        controller.unregisterListener(null)
        controller.disconnect(null)
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 1_000)
        eventually { pool.connectionCount == 0 }
        Unit
    }

    @Test
    fun `disconnects and connects again`() {
        val controller = connected().launch()
        val connection = receiver.awaitConnection()
        controller.disconnect(null)
        eventually { !connection.isOpen }
        assertEquals(0, pool.connectionCount)
        val transportId = receiver.app!!.getString("transportId")
        assertEquals(listOf(transportId), receiver.received(CastNamespaces.CONNECTION, "CLOSE").map { it.message.destinationId })
        assertEquals("App keeps running", DEFAULT_MEDIA_RECEIVER, receiver.app?.getString("appId"))
        settle()
        val events = listener.events.toList()
        assertFalse(events.toString(), events.any { it.startsWith("disconnected") || it.startsWith("app disconnected") })

        val again = RecordingListener()
        controller.registerListener(again, null)
        controller.connect(null)
        again.await("connected 0")
        eventually { again.statuses.isNotEmpty() }
        assertEquals(events, listener.events)
    }

    @Test
    fun `listener that is unregistered`() {
        val controller = connected()
        eventually { listener.statuses.isNotEmpty() }
        controller.unregisterListener(null)
        controller.setVolume(0.1, 0.5, false, null)
        eventually { receiver.level == 0.1 }
        settle()
        assertEquals(1, listener.statuses.size)
        assertEquals(0, listener.binder.recipients.size)
    }

    @Test
    fun `connection that is lost and reestablished`() {
        val controller = connected().launch()
        controller.registerNamespace(namespace, null)
        val sessionId = receiver.app!!.getString("sessionId")
        receiver.dropConnections()
        listener.await("suspended ${CastSocketStatus.CHANNEL_CLOSED}")
        listener.await("connected 0", 2)
        // As the Cast SDK does
        controller.joinApplication(DEFAULT_MEDIA_RECEIVER, sessionId, JoinOptions(), null)
        listener.await("app connected $DEFAULT_MEDIA_RECEIVER Ready false")
        receiver.awaitConnection().send(CastMessage(receiver.app!!.getString("transportId"), "*", namespace, "still here"))
        listener.await("text $namespace still here")
        assertTrue(listener.events.none { it.startsWith("app disconnected") || it.startsWith("disconnected") })
    }

    @Test
    fun `connection that is lost for good`() {
        pool = CastConnectionPool(fastConfig(reconnectDelaysMs = listOf(10, 20, 30, 40, 50)))
        connected().launch()
        receiver.stop()
        listener.await("suspended ${CastSocketStatus.CHANNEL_CLOSED}")
        listener.await("disconnected ${CastSocketStatus.IO_ERROR}")
        assertEquals(0, pool.connectionCount)
    }

    // Death of the client

    @Test
    fun `connection is closed when listener dies`() {
        connected().launch()
        val connection = receiver.awaitConnection()
        assertEquals(1, listener.binder.recipients.size)
        listener.binder.die()
        eventually { !connection.isOpen }
        assertEquals(0, pool.connectionCount)
        assertEquals("Says goodbye to the app", 1, receiver.received(CastNamespaces.CONNECTION, "CLOSE").size)
        assertEquals(0, callbacks.recipients.size)
    }

    @Test
    fun `connection is closed when client dies without listener`() {
        val controller = connected()
        controller.unregisterListener(null)
        settle()
        val connection = receiver.awaitConnection()
        callbacks.die()
        eventually { !connection.isOpen }
        assertEquals(0, pool.connectionCount)
        // Must not come back
        controller.registerListener(listener, null)
        controller.connect(null)
        settle()
        assertEquals(0, pool.connectionCount)
    }

    @Test
    fun `connection is kept when another client dies`() {
        val other = RecordingListener()
        val otherCallbacks = MortalBinder()
        val controller = connected()
        connected(other, otherCallbacks)
        eventually { listener.statuses.isNotEmpty() && other.statuses.isNotEmpty() }
        assertEquals(1, pool.connectionCount)
        val connection = receiver.awaitConnection()
        eventually { connection.virtualConnections.size == 2 }
        assertEquals(2, CastSessionRegistry.getSession("device")!!.packageNames.size)
        otherCallbacks.die()
        eventually { CastSessionRegistry.getSession("device")!!.packageNames.size == 1 }
        settle()
        // The receiver must not be told in a way that makes it end the connection for everyone
        assertEquals(1, listener.statuses.size)
        controller.requestStatus(null)
        eventually { listener.statuses.size == 2 }
        assertEquals(0, receiver.received(CastNamespaces.CONNECTION, "CLOSE").size)
        assertTrue(connection.isOpen)
        assertEquals(1, pool.connectionCount)
        listener.binder.die()
        eventually { !connection.isOpen }
    }

    @Test
    fun `client that is dead already`() {
        callbacks.die()
        controller().connect(null)
        val dead = RecordingListener().apply { binder.die() }
        val controller = controller(binder = MortalBinder())
        controller.registerListener(dead, null)
        controller.connect(null)
        settle()
        assertEquals(0, pool.connectionCount)
    }

    // Clients that use GoogleApiClient

    private fun legacyExtras(port: Int = receiver.port) = extras(port).apply { putParcelable("listener", BinderWrapper(listener.binder)) }

    /** Makes the listener reachable through its binder. */
    private fun legacyController(port: Int = receiver.port): CastDeviceControllerImpl {
        listener.binder.attachInterface(listener, ICastDeviceControllerListener::class.java.name)
        return controller(legacyExtras(port))
    }

    @Test
    fun `legacy client is connected by binding`() {
        val controller = legacyController()
        listener.await("connected 0")
        controller.launchApplicationLegacy(DEFAULT_MEDIA_RECEIVER, false, null)
        listener.await("app connected $DEFAULT_MEDIA_RECEIVER Ready true")
        controller.joinApplicationLegacy(DEFAULT_MEDIA_RECEIVER, null, null)
        listener.await("app connected $DEFAULT_MEDIA_RECEIVER Ready false")
        // Does not have to join again
        controller.registerNamespace(namespace, null)
        receiver.dropConnections()
        listener.await("connected 0", 2)
        val transportId = receiver.app!!.getString("transportId")
        eventually { receiver.awaitConnection().virtualConnections.any { it.second == transportId } }
        receiver.awaitConnection().send(CastMessage(transportId, "*", namespace, "hello"))
        listener.await("text $namespace hello")
    }

    @Test
    fun `legacy client whose receiver can not be reached`() {
        legacyController(unusedPort())
        listener.await("disconnected ${CastSocketStatus.IO_ERROR}")
    }

    // Apps

    @Test
    fun `launches app`() {
        val controller = connected()
        controller.launchApplication(DEFAULT_MEDIA_RECEIVER, LaunchOptions().apply { language = "fr-FR" }, null)
        listener.await("app connected $DEFAULT_MEDIA_RECEIVER Ready true")
        val metadata = listener.metadata.single()
        assertEquals("App $DEFAULT_MEDIA_RECEIVER", metadata.name)
        assertEquals(listOf(CastNamespaces.MEDIA, namespace), metadata.namespaces)
        assertEquals("org.example.sender", metadata.senderAppIdentifier)
        assertEquals("example://app", metadata.senderAppLaunchUri.toString())
        assertEquals("http://example.org/icon.png", metadata.iconUrl)
        assertNull(metadata.applicationType)
        assertEquals(true, metadata.senderConnected)
        assertEquals(false, metadata.launchedFromCloud)
        eventually { listener.statuses.lastOrNull()?.applicationMetadata?.applicationId == DEFAULT_MEDIA_RECEIVER }
        listener.await("app status Ready")
        assertTrue("The launch is reported first", listener.events.indexOf("app connected $DEFAULT_MEDIA_RECEIVER Ready true") < listener.events.indexOf("app status Ready"))
        assertEquals("fr-FR", receiver.received(CastNamespaces.RECEIVER, "LAUNCH").single().json!!.getString("language"))
    }

    @Test
    fun `app has the id that senders know`() {
        receiver.standIns["UNIVERSAL"] = "TV_APP"
        val controller = connected()
        controller.launch("UNIVERSAL")
        listener.await("app connected UNIVERSAL Ready true")
        assertEquals("ANDROID_TV", listener.metadata.last().applicationType)
        eventually { listener.statuses.last().applicationMetadata?.applicationId == "UNIVERSAL" }
        controller.joinApplication("UNIVERSAL", null, JoinOptions(), null)
        listener.await("app connected UNIVERSAL Ready false")
    }

    @Test
    fun `app that can not be launched`() {
        val controller = connected()
        receiver.launchError = JSONObject().put("reason", "NOT_FOUND")
        controller.launchApplication("A", LaunchOptions(), null)
        listener.await("app failed ${CastStatusCodes.APPLICATION_NOT_FOUND}")
        controller.launchApplication("", LaunchOptions(), null)
        listener.await("app failed 2470")
        controller.launchApplication(null, null, null)
        listener.await("app failed 2470", 2)
    }

    @Test
    fun `app that can not be joined`() {
        val controller = connected()
        controller.joinApplication("A", null, JoinOptions(), null)
        listener.await("app failed ${CastStatusCodes.APPLICATION_NOT_FOUND}")
        receiver.startApp("A")
        controller.joinApplication("A", "other", null, null)
        listener.await("app failed ${CastStatusCodes.APPLICATION_NOT_FOUND}", 2)
        assertEquals(0, receiver.received(CastNamespaces.RECEIVER, "LAUNCH").size)
        controller.joinApplication("A", receiver.app!!.getString("sessionId"), null, null)
        listener.await("app connected A Ready false")
    }

    @Test
    fun `leaves app`() {
        val controller = connected().launch()
        controller.leaveApplication(null)
        listener.await("app disconnected 0")
        controller.leaveApplication(null)
        listener.await("leave failed ${CastStatusCodes.INVALID_REQUEST}")
        assertEquals(DEFAULT_MEDIA_RECEIVER, receiver.app?.getString("appId"))
    }

    @Test
    fun `stops app`() {
        val controller = connected().launch()
        controller.stopApplication("other", null)
        listener.await("stop failed ${CastStatusCodes.INVALID_REQUEST}")
        controller.stopApplication(receiver.app!!.getString("sessionId"), null)
        listener.await("app disconnected 0")
        assertNull(receiver.app)
        eventually { listener.statuses.last().applicationMetadata == null }
        assertEquals(1, listener.events.count { it.startsWith("app disconnected") })
    }

    @Test
    fun `stops app and disconnects right after`() {
        val controller = connected().launch()
        val connection = receiver.awaitConnection()
        // This is what happens when a session ends, and it may be faster than anything in background
        val release = CountDownLatch(1)
        CastExecutors.onControl { release.await() }
        controller.stopApplication(receiver.app!!.getString("sessionId"), null)
        controller.disconnect(null)
        release.countDown()
        eventually { !connection.isOpen }
        receiver.awaitReceived(CastNamespaces.RECEIVER, "STOP")
        assertNull(receiver.app)
    }

    @Test
    fun `changes volume and disconnects right after`() {
        val controller = connected()
        eventually { listener.statuses.isNotEmpty() }
        val release = CountDownLatch(1)
        CastExecutors.onControl { release.await() }
        controller.setVolume(0.25, 0.5, false, null)
        controller.disconnect(null)
        release.countDown()
        eventually { receiver.level == 0.25 }
    }

    @Test
    fun `app is stopped by someone else`() {
        connected().launch()
        receiver.app = null
        receiver.broadcastStatus()
        listener.await("app disconnected 2055")
    }

    // Messages

    @Test
    fun `sent messages are confirmed`() {
        val controller = connected().launch()
        controller.sendMessage(namespace, "{\"type\":\"HELLO\"}", 42, null)
        listener.await("sent $namespace 42")
        assertEquals(receiver.app!!.getString("transportId"), receiver.awaitReceived(namespace, "HELLO").message.destinationId)
        controller.sendBinaryMessage(namespace, byteArrayOf(1, -1), 43, null)
        listener.await("sent $namespace 43")
        eventually { receiver.received.any { it.message.payloadBinary?.toList() == listOf<Byte>(1, -1) } }
        controller.sendMessageToTransport(namespace, "{\"type\":\"DIRECT\"}", 44, "transport", null)
        listener.await("sent $namespace 44")
        assertEquals("transport", receiver.awaitReceived(namespace, "DIRECT").message.destinationId)

        // Not by what is received
        receiver.awaitConnection().send(
            receiver.app!!.getString("transportId"), "*", namespace, JSONObject().put("requestId", 45)
        )
        controller.registerNamespace(namespace, null)
        receiver.awaitConnection().send(CastMessage(receiver.app!!.getString("transportId"), "*", namespace, "end"))
        listener.await("text $namespace end")
        assertEquals(listOf("sent $namespace 42", "sent $namespace 43", "sent $namespace 44"), listener.events.filter { it.startsWith("sent ") })
    }

    @Test
    fun `messages that can not be sent`() {
        val controller = connected()
        controller.sendMessage(namespace, "no app", 1, null)
        listener.await("send failed $namespace 1 ${CastStatusCodes.INVALID_REQUEST}")
        controller.launch()
        controller.sendMessage(namespace, "x".repeat(70_000), 2, null)
        listener.await("send failed $namespace 2 ${CastStatusCodes.MESSAGE_TOO_LARGE}")
        controller.sendMessage(CastNamespaces.RECEIVER, "{\"type\":\"STOP\"}", 3, null)
        listener.await("send failed ${CastNamespaces.RECEIVER} 3 ${CastStatusCodes.INVALID_REQUEST}")
        controller.sendMessage(null, "", 4, null)
        listener.await("send failed null 4 ${CastStatusCodes.INVALID_REQUEST}")
        controller.sendMessage(namespace, null, 5, null)
        listener.await("send failed $namespace 5 ${CastStatusCodes.INVALID_REQUEST}")
        assertEquals(0, receiver.received(CastNamespaces.RECEIVER, "STOP").size)
        assertEquals(0, listener.events.count { it.startsWith("sent ") })
    }

    @Test
    fun `only messages of registered namespaces are received`() {
        val controller = connected().launch()
        val transportId = receiver.app!!.getString("transportId")
        val connection = receiver.awaitConnection()
        eventually { connection.virtualConnections.size == 2 }
        controller.registerNamespace(namespace, null)
        controller.registerNamespace("urn:x-cast:binary", null)
        settle()
        connection.send(CastMessage(transportId, "*", namespace, "one"))
        connection.send(CastMessage(transportId, "*", "urn:x-cast:other", "two"))
        connection.send(CastMessage(transportId, "*", "urn:x-cast:binary", byteArrayOf(3)))
        connection.send(CastMessage("other app", "*", namespace, "four"))
        connection.send(CastMessage(transportId, "someone-1", namespace, "five"))
        connection.send(CastMessage(transportId, "*", namespace, "six"))
        listener.await("text $namespace six")
        assertEquals(listOf("text $namespace one", "binary urn:x-cast:binary [3]", "text $namespace six"), listener.events.filter { it.startsWith("text") || it.startsWith("binary") })

        controller.unregisterNamespace(namespace, null)
        settle()
        connection.send(CastMessage(transportId, "*", namespace, "seven"))
        connection.send(CastMessage(transportId, "*", "urn:x-cast:binary", byteArrayOf(8)))
        listener.await("binary urn:x-cast:binary [8]")
        assertFalse("text $namespace seven" in listener.events)
    }

    @Test
    fun `apps do not get to see each others messages`() {
        val controller = connected().launch()
        controller.registerNamespace(namespace, null)
        val other = RecordingListener()
        val otherController = connected(other, MortalBinder())
        otherController.registerNamespace(namespace, null)
        settle()
        receiver.awaitConnection().send(CastMessage(receiver.app!!.getString("transportId"), "*", namespace, "secret"))
        listener.await("text $namespace secret")
        settle()
        assertTrue(other.events.toString(), other.events.none { it.startsWith("text") })
    }

    // Device

    @Test
    fun `changes volume`() {
        val controller = connected()
        eventually { listener.statuses.isNotEmpty() }
        controller.setVolume(0.35, 0.5, false, null)
        eventually { listener.statuses.last().volume == 0.35 }
        controller.setMute(true, 0.35, false, null)
        eventually { listener.statuses.last().isMute }
        assertEquals(0.35, receiver.level, 0.0)
        assertTrue(receiver.muted)
    }

    @Test
    fun `rapid changes of volume are combined`() {
        receiver.volumeDelayMs = 300
        val controller = connected()
        eventually { listener.statuses.isNotEmpty() }
        for (step in 1..12) controller.setVolume(step / 12.0, 0.5, false, null)
        eventually { receiver.level == 1.0 }
        eventually { listener.statuses.last().volume == 1.0 }
        assertEquals(2, receiver.received(CastNamespaces.RECEIVER, "SET_VOLUME").size)
    }

    @Test
    fun `status is reported when it changes or is asked for`() {
        val controller = connected()
        eventually { listener.statuses.size == 1 }
        receiver.broadcastStatus()
        receiver.broadcastStatus()
        receiver.level = 0.6
        receiver.broadcastStatus()
        eventually { listener.statuses.size == 2 }
        controller.requestStatus(null)
        eventually { listener.statuses.size == 3 }
        assertEquals(listOf(0.5, 0.6, 0.6), listener.statuses.map { it.volume })
    }

    @Test
    fun `changes equalizer`() {
        val controller = connected()
        controller.setEqualizerSettings(EqualizerSettings(EqualizerBandSettings(150f, -1f, 2f), EqualizerBandSettings(4500f, -1f, -2f)), null)
        val equalizer = receiver.awaitReceived(CastNamespaces.RECEIVER, "SET_USER_EQ").json!!.getJSONObject("userEq")
        assertEquals(-2.0, equalizer.getJSONObject("high_shelf").getDouble("gain_db"), 0.0)
        controller.setEqualizerSettings(null, null)
    }

    @Test
    fun `cxless client rejoins app and sends message after socket drop`() {
        val controller = connected().launch()
        controller.registerNamespace(namespace, null)
        receiver.dropConnections()
        listener.await("suspended ${CastSocketStatus.CHANNEL_CLOSED}")
        listener.await("connected 0", 2)
        val transportId = receiver.app!!.getString("transportId")
        eventually { receiver.awaitConnection().virtualConnections.any { it.second == transportId } }

        controller.sendMessage(namespace, "{\"type\":\"AFTER_DROP\"}", 42, null)
        listener.await("sent $namespace 42")
        assertEquals(transportId, receiver.awaitReceived(namespace, "AFTER_DROP").message.destinationId)
        receiver.awaitConnection().send(CastMessage(transportId, "*", namespace, "pong"))
        listener.await("text $namespace pong")
    }

    @Test
    fun `callbacks only have metadata if the client sent some`() {
        val received = CopyOnWriteArrayList<ApiMetadata>()
        val callback = object : IBundleCallback.Stub() {
            override fun onBundle(bundle: Bundle, metadata: ApiMetadata) {
                received.add(metadata)
            }
        }
        val controller = controller()
        controller.getBundle(callback, arrayOf("key"), null)
        controller.getBundle(callback, null, ApiMetadata.SKIP)
        controller.getBundle(callback, arrayOf("key"), ApiMetadata.DEFAULT)
        controller.getBundle(null, null, null)
        assertEquals(3, received.size)
        assertSame(ApiMetadata.SKIP, received[0])
        assertSame(ApiMetadata.SKIP, received[1])
        assertSame(ApiMetadata.DEFAULT, received[2])
    }
}
