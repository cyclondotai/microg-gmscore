/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.protocol

import android.os.Build.VERSION.SDK_INT
import android.util.Log
import com.google.android.gms.cast.CastStatusCodes
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "GmsCastTransport"

sealed class CastResult<out T> {
    class Success<T>(val value: T) : CastResult<T>()

    /** @param statusCode one of `CastStatusCodes` or [CastSocketStatus] */
    class Failure(val statusCode: Int) : CastResult<Nothing>()
}

class CastTransportConfig(
    val tls: CastClientTls = CastClientTls(),
    val deviceAuthMode: CastDeviceAuthMode = CastDeviceAuthMode.LOG_ONLY,
    val heartbeatIntervalMs: Long = 5_000,
    val heartbeatTimeoutMs: Long = 15_000,
    /** How long to wait before each attempt to reconnect. The connection is given up after the last one. */
    val reconnectDelaysMs: List<Long> = listOf(500, 2_000, 5_000, 10_000, 15_000),
    val requestTimeoutMs: Long = 10_000,
    val launchTimeoutMs: Long = 30_000,
    val volumeTimeoutMs: Long = 2_000,
    /** How much data may wait for being sent. */
    val maxQueuedBytes: Int = 512 * 1024
)

internal object CastExecutors {
    /** Everything that keeps state about receivers happens on this thread, therefore nothing on it may block. */
    val control: ScheduledExecutorService = ScheduledThreadPoolExecutor(1) { ControlThread(it) }.apply {
        if (SDK_INT >= 21) removeOnCancelPolicy = true
    }

    private class ControlThread(target: Runnable) : Thread(target, "CastControl") {
        init {
            isDaemon = true
        }
    }

    fun daemonThreads(name: String) = ThreadFactory { Thread(it, name).apply { isDaemon = true } }

    /** Runs [block] after everything that was passed to this before, even if this is called on [control] already. */
    fun onControl(block: () -> Unit) = control.execute(guarded(block))

    /** Runs [block] right away if this is called on [control] already. */
    fun runOnControl(block: () -> Unit) = if (Thread.currentThread() is ControlThread) block() else onControl(block)

    fun onControlAfter(delayMs: Long, block: () -> Unit): ScheduledFuture<*> = control.schedule(guarded(block), delayMs, TimeUnit.MILLISECONDS)

    /** Executors swallow exceptions of their tasks. */
    private fun guarded(block: () -> Unit) = Runnable {
        try {
            block()
        } catch (e: Exception) {
            Log.w(TAG, "Unexpected failure", e)
        }
    }
}

/**
 * The connection to a single receiver. It is kept until [close] is called, or the receiver can't be reached anymore.
 *
 * All methods can be called from any thread and never block.
 */
class CastV2Transport(
    private val host: String,
    private val port: Int,
    private val config: CastTransportConfig,
    private val listener: Listener
) {
    /** Called from threads of the transport, in the order in which things happened. */
    interface Listener {
        fun onConnected()

        /** The connection could not be established in the first place, there are no further attempts. */
        fun onConnectionFailed(statusCode: Int)

        /** The connection was lost, but will be attempted to be established again. */
        fun onSuspended(reason: Int)

        fun onReconnected()

        /** The connection was lost for good. */
        fun onDisconnected(reason: Int)

        /** Any message that is not handled by the transport. Responses to requests are reported here as well, after the request. */
        fun onMessage(message: CastMessage)

        /** The receiver closed a virtual connection that was opened with [connectVirtual]. */
        fun onVirtualConnectionClosed(sourceId: String, destinationId: String)
    }

    enum class State { IDLE, CONNECTING, CONNECTED, SUSPENDED, CLOSED }

    private data class VirtualConnection(val sourceId: String, val destinationId: String)

    /** Request ids are only unique per namespace: those of apps are chosen by the apps. */
    private data class RequestKey(val namespace: String, val requestId: Long)

    private class PendingRequest(val destinationId: String, val accept: (JSONObject) -> Boolean, val callback: (CastResult<JSONObject>) -> Unit) {
        var timeout: ScheduledFuture<*>? = null
    }

    private val lock = Any()
    private val writeLock = Any()
    private val closed = CountDownLatch(1)
    private val nextRequestId = AtomicInteger(1)
    private val queuedBytes = AtomicInteger()
    private val virtualConnections = LinkedHashMap<VirtualConnection, String>()
    private val pendingRequests = HashMap<RequestKey, PendingRequest>()
    private val writer = ThreadPoolExecutor(1, 1, 10, TimeUnit.SECONDS, LinkedBlockingQueue(), CastExecutors.daemonThreads("CastV2Writer-$host:$port")).apply {
        allowCoreThreadTimeOut(true)
    }

    /** The connection that is open or being opened, and the same once messages can be sent on it. */
    private var current: CastClientTls.Connection? = null
    private var live: CastClientTls.Connection? = null
    private var dropReason = 0
    private var wasConnected = false

    @Volatile
    private var lastInbound = 0L

    @Volatile
    var state: State = State.IDLE
        private set

    fun connect() {
        synchronized(lock) {
            if (state != State.IDLE) return
            state = State.CONNECTING
        }
        Thread({ run() }, "CastV2-$host:$port").apply { isDaemon = true }.start()
    }

    /** Closes all virtual connections and then the connection. The listener is not told about it. */
    fun close() {
        val connection: CastClientTls.Connection?
        synchronized(lock) {
            if (state == State.CLOSED) return
            live?.let { live -> virtualConnections.keys.forEach { sendClose(live, it) } }
            virtualConnections.clear()
            state = State.CLOSED
            live = null
            connection = current
        }
        closed.countDown()
        if (connection != null) {
            // Also when the writer is stuck
            val abort = CastExecutors.onControlAfter(CLOSE_TIMEOUT_MS) { connection.abort() }
            onWriter {
                connection.abort()
                abort.cancel(false)
            }
        }
        writer.shutdown()
        failPendingRequests(CastStatusCodes.CANCELED)
    }

    /**
     * Opens a virtual connection, unless it is open already. Once opened it is kept, also when reconnecting, until
     * [closeVirtual] is called or the receiver closes it.
     */
    fun connectVirtual(sourceId: String, destinationId: String, payload: () -> String) {
        synchronized(lock) {
            val virtualConnection = VirtualConnection(sourceId, destinationId)
            if (state == State.CLOSED || virtualConnection in virtualConnections) return
            val message = payload().also { virtualConnections[virtualConnection] = it }
            live?.let { enqueue(it, CastMessage(sourceId, destinationId, CastNamespaces.CONNECTION, message)) }
        }
    }

    fun closeVirtual(sourceId: String, destinationId: String) {
        synchronized(lock) {
            val virtualConnection = VirtualConnection(sourceId, destinationId)
            if (virtualConnections.remove(virtualConnection) != null) {
                live?.let { sendClose(it, virtualConnection) }
            }
        }
    }

    /**
     * Receivers are free to end the whole connection when they are told that the virtual connection to the receiver itself is
     * closed, even though others still use it. Therefore they are only told about virtual connections to apps.
     */
    private fun sendClose(connection: CastClientTls.Connection, virtualConnection: VirtualConnection) {
        val (sourceId, destinationId) = virtualConnection
        if (destinationId == PLATFORM_RECEIVER) return
        enqueue(connection, CastMessage(sourceId, destinationId, CastNamespaces.CONNECTION, "{\"type\":\"CLOSE\"}"))
    }

    /** @param callback called with `CastStatusCodes.SUCCESS` once the message was sent, otherwise with the reason why it was not */
    fun send(message: CastMessage, callback: ((Int) -> Unit)? = null) {
        val connection = synchronized(lock) { live }
        if (connection != null) {
            enqueue(connection, message, callback)
        } else {
            callback?.invoke(CastSocketStatus.SEND_FAILED)
        }
    }

    /**
     * Sends a request and waits for the response to it.
     *
     * @param payload   the request, without its id
     * @param idField   the field that has the id in request and response
     * @param accept    whether a message with the right id is the final response. This is called from a thread of the transport.
     * @param callback  called exactly once
     */
    fun request(
        sourceId: String,
        destinationId: String,
        namespace: String,
        payload: JSONObject,
        idField: String = REQUEST_ID,
        timeoutMs: Long = config.requestTimeoutMs,
        accept: (JSONObject) -> Boolean = { true },
        callback: (CastResult<JSONObject>) -> Unit
    ) {
        val requestId = nextRequestId.getAndIncrement()
        val key = RequestKey(namespace, requestId.toLong())
        val request = PendingRequest(destinationId, accept, callback)
        synchronized(lock) {
            pendingRequests[key] = request
            request.timeout = CastExecutors.onControlAfter(timeoutMs) { complete(key, CastResult.Failure(CastStatusCodes.TIMEOUT)) }
        }
        val message = CastMessage(sourceId, destinationId, namespace, JSONObject(payload.toString()).put(idField, requestId).toString())
        send(message) { status -> if (status != CastStatusCodes.SUCCESS) complete(key, CastResult.Failure(status)) }
    }

    private fun complete(key: RequestKey, result: CastResult<JSONObject>) {
        val request = synchronized(lock) { pendingRequests.remove(key) } ?: return
        request.timeout?.cancel(false)
        request.callback(result)
    }

    private fun failPendingRequests(statusCode: Int) {
        synchronized(lock) { pendingRequests.keys.toList() }.forEach { complete(it, CastResult.Failure(statusCode)) }
    }

    private fun enqueue(connection: CastClientTls.Connection, message: CastMessage, callback: ((Int) -> Unit)? = null) {
        val body = message.encode()
        if (body.size > CastFraming.MAX_MESSAGE_LENGTH) {
            callback?.invoke(CastStatusCodes.MESSAGE_TOO_LARGE)
            return
        }
        if (queuedBytes.addAndGet(body.size) > config.maxQueuedBytes) {
            queuedBytes.addAndGet(-body.size)
            callback?.invoke(CastStatusCodes.MESSAGE_SEND_BUFFER_TOO_FULL)
            return
        }
        val accepted = onWriter {
            val sent = try {
                synchronized(writeLock) {
                    connection.output.write(CastFraming.frame(body))
                    connection.output.flush()
                }
                true
            } catch (e: Exception) {
                drop(connection, CastSocketStatus.SEND_FAILED)
                false
            } finally {
                queuedBytes.addAndGet(-body.size)
            }
            callback?.invoke(if (sent) CastStatusCodes.SUCCESS else CastSocketStatus.SEND_FAILED)
        }
        if (!accepted) {
            queuedBytes.addAndGet(-body.size)
            callback?.invoke(CastSocketStatus.SEND_FAILED)
        }
    }

    private fun onWriter(block: () -> Unit): Boolean = try {
        writer.execute(block)
        true
    } catch (e: RejectedExecutionException) {
        false
    }

    /** Ends the connection, if it is still the current one. The thread reading from it then finds out. */
    private fun drop(connection: CastClientTls.Connection, reason: Int) {
        synchronized(lock) {
            if (connection !== current) return
            if (dropReason == 0) dropReason = reason
        }
        connection.abort()
    }

    private fun run() {
        var attempt = 0
        while (true) {
            val started = System.nanoTime()
            val reason = runConnection()
            val suspended: Boolean
            synchronized(lock) {
                current = null
                live = null
                if (state == State.CLOSED) return
                suspended = state == State.CONNECTED
                if (suspended) state = State.SUSPENDED
            }
            Log.d(TAG, "Connection to $host:$port ended: $reason")
            failPendingRequests(reason)
            if (!wasConnected) {
                terminate()
                listener.onConnectionFailed(reason)
                return
            }
            if (suspended) {
                listener.onSuspended(reason)
                // A receiver that always drops the connection right away is not worth to be tried forever
                if (millisSince(started) >= config.heartbeatTimeoutMs) attempt = 0
            }
            val delay = config.reconnectDelaysMs.getOrNull(attempt++)
            if (delay == null) {
                terminate()
                listener.onDisconnected(reason)
                return
            }
            if (closed.await(delay, TimeUnit.MILLISECONDS)) return
        }
    }

    private fun terminate() {
        synchronized(lock) {
            state = State.CLOSED
            virtualConnections.clear()
        }
        closed.countDown()
        writer.shutdown()
        failPendingRequests(CastSocketStatus.SEND_FAILED)
    }

    /** Connects and then reads until the connection ends, for the returned reason. */
    private fun runConnection(): Int {
        val connection = config.tls.newConnection(host, port)
        synchronized(lock) {
            if (state == State.CLOSED) return CastStatusCodes.CANCELED
            current = connection
            dropReason = 0
        }
        var heartbeat: ScheduledFuture<*>? = null
        val failure: Exception = try {
            connection.connect()
            lastInbound = System.nanoTime()
            heartbeat = CastExecutors.control.scheduleWithFixedDelay(
                { heartbeat(connection) }, config.heartbeatIntervalMs, config.heartbeatIntervalMs, TimeUnit.MILLISECONDS
            )
            val nonce = CastDeviceAuth.newNonce()
            if (config.deviceAuthMode != CastDeviceAuthMode.OFF) {
                enqueue(connection, CastMessage(PLATFORM_SENDER, PLATFORM_RECEIVER, CastNamespaces.DEVICE_AUTH, CastDeviceAuth.challenge(nonce)))
            }
            if (config.deviceAuthMode != CastDeviceAuthMode.REQUIRED) onEstablished(connection)
            val input = DataInputStream(BufferedInputStream(connection.input))
            while (true) {
                val body = CastFraming.readFrame(input)
                lastInbound = System.nanoTime()
                val message = try {
                    CastMessage.decode(body)
                } catch (e: CastProtocolException) {
                    Log.w(TAG, "Ignoring invalid message: ${e.message}")
                    continue
                }
                handleMessage(connection, message, nonce)
            }
            @Suppress("UNREACHABLE_CODE")
            throw AssertionError()
        } catch (e: IOException) {
            e
        } catch (e: RuntimeException) {
            Log.w(TAG, "Unexpected failure", e)
            e
        }
        heartbeat?.cancel(false)
        connection.close()
        return synchronized(lock) { dropReason.takeIf { it != 0 } } ?: CastSocketStatus.of(failure)
    }

    private fun onEstablished(connection: CastClientTls.Connection) {
        val reconnected: Boolean
        synchronized(lock) {
            if (state == State.CLOSED) throw IOException("Closed")
            reconnected = wasConnected
            wasConnected = true
            state = State.CONNECTED
            live = connection
            virtualConnections.forEach { (virtualConnection, payload) ->
                enqueue(connection, CastMessage(virtualConnection.sourceId, virtualConnection.destinationId, CastNamespaces.CONNECTION, payload))
            }
        }
        if (reconnected) listener.onReconnected() else listener.onConnected()
    }

    private fun heartbeat(connection: CastClientTls.Connection) {
        val remaining = config.heartbeatTimeoutMs - millisSince(lastInbound)
        if (remaining <= 0) {
            Log.w(TAG, "No sign of life from $host:$port")
            drop(connection, CastSocketStatus.HEARTBEAT_TIMEOUT)
            return
        }
        enqueue(connection, CastMessage(PLATFORM_SENDER, PLATFORM_RECEIVER, CastNamespaces.HEARTBEAT, "{\"type\":\"PING\"}"))
        if (remaining < config.heartbeatIntervalMs) {
            CastExecutors.onControlAfter(remaining) {
                if (millisSince(lastInbound) >= config.heartbeatTimeoutMs) drop(connection, CastSocketStatus.HEARTBEAT_TIMEOUT)
            }
        }
    }

    private fun handleMessage(connection: CastClientTls.Connection, message: CastMessage, nonce: ByteArray) {
        when (message.namespace) {
            CastNamespaces.HEARTBEAT -> if (message.json()?.optString("type") == "PING") {
                val sourceId = if (message.destinationId == BROADCAST) PLATFORM_SENDER else message.destinationId
                enqueue(connection, CastMessage(sourceId, message.sourceId, CastNamespaces.HEARTBEAT, "{\"type\":\"PONG\"}"))
            }

            CastNamespaces.DEVICE_AUTH -> handleDeviceAuth(connection, message, nonce)

            CastNamespaces.CONNECTION -> if (message.json()?.optString("type") == "CLOSE") {
                val removed = synchronized(lock) {
                    virtualConnections.keys.filter {
                        it.destinationId == message.sourceId && (message.destinationId == BROADCAST || it.sourceId == message.destinationId)
                    }.onEach { virtualConnections.remove(it) }
                }
                removed.forEach { listener.onVirtualConnectionClosed(it.sourceId, it.destinationId) }
            }

            else -> {
                handleResponse(message)
                listener.onMessage(message)
            }
        }
    }

    private fun handleResponse(message: CastMessage) {
        if (synchronized(lock) { pendingRequests.keys.none { it.namespace == message.namespace } }) return
        val json = message.json() ?: return
        val requestId = json.optLong(REQUEST_ID, 0L).takeIf { it != 0L } ?: json.optLong(SETUP_REQUEST_ID, 0L)
        val key = RequestKey(message.namespace, requestId)
        val request = synchronized(lock) { pendingRequests[key] } ?: return
        if (request.destinationId == message.sourceId && request.accept(json)) complete(key, CastResult.Success(json))
    }

    private fun handleDeviceAuth(connection: CastClientTls.Connection, message: CastMessage, nonce: ByteArray) {
        val payload = message.payloadBinary ?: return
        val result = CastDeviceAuth.verify(payload, nonce, connection.peerCertificate)
        Log.d(TAG, "Device authentication of $host:$port: $result")
        if (config.deviceAuthMode == CastDeviceAuthMode.REQUIRED && synchronized(lock) { live } !== connection) {
            if (result != CastDeviceAuth.Result.VERIFIED) throw CastAuthenticationException("Device authentication failed: $result")
            onEstablished(connection)
        }
    }

    private fun CastMessage.json(): JSONObject? = payloadUtf8?.let { parseJsonObject(it) }

    private fun millisSince(nanoTime: Long): Long = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - nanoTime)

    companion object {
        const val PLATFORM_SENDER = "sender-0"
        const val PLATFORM_RECEIVER = "receiver-0"
        const val BROADCAST = "*"
        const val REQUEST_ID = "requestId"

        /** Used on [CastNamespaces.SETUP]. */
        const val SETUP_REQUEST_ID = "request_id"

        private const val CLOSE_TIMEOUT_MS = 1_000L
    }
}
