/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.cast.framework.internal

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.AsyncTask
import android.os.Looper
import com.google.android.gms.cast.framework.media.internal.IFetchBitmapTask
import com.google.android.gms.cast.framework.media.internal.IFetchBitmapTaskProgressPublisher
import com.google.android.gms.dynamic.ObjectWrapper
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

private class Response(val status: String, val body: ByteArray = ByteArray(0), val headers: List<String> = emptyList(), val sendsLength: Boolean = true)

/** Answers requests with the responses in order, then with the last one. */
private class HttpServer(private vararg val responses: Response) : AutoCloseable {
    private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val requests: MutableList<String> = Collections.synchronizedList(mutableListOf())

    private val acceptThread = thread(isDaemon = true) {
        while (true) runCatching { socket.accept() }.onSuccess { client -> runCatching { client.use(::answer) } }.onFailure { return@thread }
    }

    private fun answer(client: Socket) {
        val lines = client.getInputStream().bufferedReader().lineSequence().takeWhile { it.isNotEmpty() }.toList()
        val response = responses[minOf(requests.size, responses.size - 1)]
        requests += lines.first().split(" ")[1]
        val headers = response.headers + "Connection: close" + (if (response.sendsLength) listOf("Content-Length: ${response.body.size}") else emptyList())
        with(client.getOutputStream()) {
            write(("HTTP/1.1 ${response.status}\r\n" + headers.joinToString("") { "$it\r\n" } + "\r\n").toByteArray())
            write(response.body)
            flush()
        }
    }

    fun uri(path: String): Uri = Uri.parse("http://127.0.0.1:${socket.localPort}$path")

    override fun close() {
        socket.close()
        acceptThread.join(1000)
    }
}

@Suppress("DEPRECATION")
private class FetchTask(private val doFetch: () -> Bitmap?) : AsyncTask<Uri, Long, Bitmap?>() {
    override fun doInBackground(vararg params: Uri): Bitmap? = doFetch()
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Suppress("DEPRECATION")
class FetchBitmapTaskImplTest {
    private val module = CastDynamiteModuleImpl()
    private val task = FetchTask { null }
    private val progress = mutableListOf<Pair<Long, Long>>()
    private val servers = mutableListOf<HttpServer>()

    private val publisher = object : IFetchBitmapTaskProgressPublisher.Stub() {
        override fun publishProgress(bytesRead: Long, bytesTotal: Long) {
            progress += bytesRead to bytesTotal
        }

        override fun getSupportedVersion(): Int = 12451000
    }

    @After
    fun stopServers() = servers.forEach { it.close() }

    private fun server(vararg responses: Response) = HttpServer(*responses).also { servers += it }

    /** With the arguments of the Cast SDK, except for the delays. */
    private fun fetchTask(width: Int = 0, height: Int = 0, exactSize: Boolean = false, maxBytes: Long = 2097152, maxRetries: Int = 5): IFetchBitmapTask =
        module.newFetchBitmapTaskImpl(ObjectWrapper.wrap(task), publisher, width, height, exactSize, maxBytes, maxRetries, 1, 10)

    private fun png(width: Int, height: Int, color: Int = Color.RED): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    private fun ok(body: ByteArray) = Response("200 OK", body, listOf("Content-Type: image/png"))

    private fun assertSize(width: Int, height: Int, bitmap: Bitmap?) = assertEquals(width to height, bitmap!!.width to bitmap.height)

    @Test
    fun download() {
        val png = png(48, 32)
        val server = server(ok(png))
        val bitmap = fetchTask().doFetch(server.uri("/image.png?size=1"))
        assertSize(48, 32, bitmap)
        assertEquals(Color.RED, bitmap.getPixel(24, 16))
        assertEquals(listOf("/image.png?size=1"), server.requests)
        assertEquals(png.size.toLong() to png.size.toLong(), progress.last())
    }

    @Test
    fun scaledDown() {
        val server = server(ok(png(800, 400)))
        // At least as large as needed
        assertSize(100, 50, fetchTask(100, 50).doFetch(server.uri("/")))
        assertSize(200, 100, fetchTask(101, 50).doFetch(server.uri("/")))
        assertSize(400, 200, fetchTask(100, 101).doFetch(server.uri("/")))
        assertSize(800, 400, fetchTask(800, 400).doFetch(server.uri("/")))
    }

    @Test
    fun neverScaledUp() {
        val server = server(ok(png(80, 40)))
        assertSize(80, 40, fetchTask(1920, 1080).doFetch(server.uri("/")))
        assertSize(80, 40, fetchTask(10, 1080).doFetch(server.uri("/")))
        assertSize(80, 40, fetchTask(0, 10).doFetch(server.uri("/")))
        assertSize(80, 40, fetchTask(-1, -1).doFetch(server.uri("/")))
    }

    @Test
    fun scaledExactly() {
        val server = server(ok(png(800, 400)))
        val bitmap = fetchTask(300, 300, exactSize = true).doFetch(server.uri("/"))
        assertSize(300, 300, bitmap)
        assertEquals(Color.RED, bitmap.getPixel(150, 150))
        assertSize(1000, 10, fetchTask(1000, 10, exactSize = true).doFetch(server.uri("/")))
        assertSize(800, 400, fetchTask(0, 0, exactSize = true).doFetch(server.uri("/")))
    }

    @Test
    fun progressOfLargeImage() {
        val body = png(100, 100) + ByteArray(100_000)
        assertSize(100, 100, fetchTask().doFetch(server(ok(body)).uri("/")))
        assertTrue(progress.size > 1)
        assertEquals(progress.sortedBy { it.first }, progress)
        assertTrue(progress.all { it.second == body.size.toLong() })
        assertEquals(body.size.toLong(), progress.last().first)
    }

    @Test
    fun progressOfUnknownLength() {
        val png = png(10, 10)
        assertSize(10, 10, fetchTask().doFetch(server(Response("200 OK", png, sendsLength = false)).uri("/")))
        assertEquals(png.size.toLong() to -1L, progress.last())
    }

    @Test
    fun withoutProgressPublisher() {
        val fetchTask = module.newFetchBitmapTaskImpl(ObjectWrapper.wrap(task), null, 0, 0, false, -1, 0, 0, 0)
        assertSize(10, 10, fetchTask.doFetch(server(ok(png(10, 10))).uri("/")))
    }

    @Test
    fun tooLarge() {
        val png = png(10, 10)
        assertNotNull(fetchTask(maxBytes = png.size.toLong()).doFetch(server(ok(png)).uri("/")))
        val known = server(ok(png))
        assertNull(fetchTask(maxBytes = png.size - 1L).doFetch(known.uri("/")))
        assertEquals(1, known.requests.size)
        val unknown = server(Response("200 OK", png, sendsLength = false))
        assertNull(fetchTask(maxBytes = png.size - 1L).doFetch(unknown.uri("/")))
        assertEquals(1, unknown.requests.size)
    }

    @Test
    fun tooLargeAnyway() {
        val large = server(Response("200 OK", png(10, 10), listOf("Content-Length: 16777217"), sendsLength = false))
        assertNull(fetchTask(maxBytes = -1).doFetch(large.uri("/")))
        assertNull(fetchTask(maxBytes = Long.MAX_VALUE).doFetch(large.uri("/")))
        assertEquals(2, large.requests.size)
    }

    @Test
    fun retriesAfterServerError() {
        val server = server(Response("503 Service Unavailable"), Response("500 Internal Server Error"), ok(png(10, 10)))
        assertSize(10, 10, fetchTask().doFetch(server.uri("/")))
        assertEquals(3, server.requests.size)
    }

    @Test
    fun givesUpAfterServerErrors() {
        val server = server(Response("503 Service Unavailable"))
        assertNull(fetchTask(maxRetries = 2).doFetch(server.uri("/")))
        assertEquals(3, server.requests.size)
        assertNull(fetchTask(maxRetries = 0).doFetch(server.uri("/")))
        assertEquals(4, server.requests.size)
    }

    @Test
    fun doesNotRetryAfterClientError() {
        val server = server(Response("404 Not Found", png(10, 10)))
        assertNull(fetchTask().doFetch(server.uri("/")))
        assertEquals(1, server.requests.size)
    }

    @Test
    fun redirects() {
        val server = server(Response("301 Moved Permanently", headers = listOf("Location: /other")), Response("302 Found", headers = listOf("Location: last")), ok(png(10, 10)))
        assertSize(10, 10, fetchTask().doFetch(server.uri("/first/image")))
        assertEquals(listOf("/first/image", "/other", "/last"), server.requests)
    }

    @Test
    fun redirectLoop() {
        val server = server(Response("302 Found", headers = listOf("Location: /")))
        assertNull(fetchTask().doFetch(server.uri("/")))
        assertEquals(6, server.requests.size)
    }

    @Test
    fun redirectToOtherProtocol() {
        val server = server(Response("302 Found", headers = listOf("Location: file:///etc/hosts")))
        assertNull(fetchTask().doFetch(server.uri("/")))
        assertEquals(1, server.requests.size)
    }

    @Test
    fun notAnImage() {
        assertNull(fetchTask().doFetch(server(ok("not an image".toByteArray())).uri("/")))
        assertNull(fetchTask(10, 10).doFetch(server(ok("not an image".toByteArray())).uri("/")))
        assertNull(fetchTask(10, 10).doFetch(server(ok(ByteArray(0))).uri("/")))
    }

    @Test
    fun noServer() {
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val uri = Uri.parse("http://127.0.0.1:$port/")
        assertNull(fetchTask(maxRetries = 1).doFetch(uri))
    }

    @Test
    fun otherUris() {
        for (uri in listOf(null, Uri.EMPTY, Uri.parse("content://com.example/image"), Uri.parse("file:///etc/hosts"), Uri.parse("image.png"), Uri.parse("http://"))) {
            assertNull(fetchTask(maxRetries = 0).doFetch(uri))
        }
    }

    @Test
    fun cancelledBefore() {
        val server = server(ok(png(10, 10)))
        task.cancel(true)
        assertNull(fetchTask().doFetch(server.uri("/")))
        assertEquals(0, server.requests.size)
    }

    @Test
    fun cancelledInBetween() {
        val server = server(ok(png(10, 10) + ByteArray(100_000)))
        val publisher = object : IFetchBitmapTaskProgressPublisher.Stub() {
            override fun publishProgress(bytesRead: Long, bytesTotal: Long) {
                progress += bytesRead to bytesTotal
                task.cancel(false)
            }

            override fun getSupportedVersion(): Int = 12451000
        }
        val fetchTask = module.newFetchBitmapTaskImpl(ObjectWrapper.wrap(task), publisher, 0, 0, false, 2097152, 5, 1, 10)
        assertNull(fetchTask.doFetch(server.uri("/")))
        assertEquals(1, progress.size)
        assertEquals(1, server.requests.size)
    }

    @Test
    fun interruptedWhileWaiting() {
        val server = server(Response("503 Service Unavailable"))
        var interrupted = false
        var bitmap: Bitmap? = null
        val waiting = thread {
            bitmap = module.newFetchBitmapTaskImpl(ObjectWrapper.wrap(task), publisher, 0, 0, false, 2097152, 5, 10_000, 10_000).doFetch(server.uri("/"))
            interrupted = Thread.interrupted()
        }
        while (waiting.state != Thread.State.TIMED_WAITING) Thread.sleep(1)
        waiting.interrupt()
        waiting.join(5000)
        assertFalse(waiting.isAlive)
        assertNull(bitmap)
        assertTrue(interrupted)
        assertEquals(1, server.requests.size)
    }

    /** What the Cast SDK does since its module has version 233700000. */
    @Test
    fun asyncTaskOfClient() {
        val server = server(ok(png(640, 480)))
        var thread: Thread? = null
        lateinit var fetchTask: IFetchBitmapTask
        val asyncTask = FetchTask {
            thread = Thread.currentThread()
            fetchTask.doFetch(server.uri("/"))
        }
        fetchTask = module.newFetchBitmapTaskImplV2(ObjectWrapper.wrap(RuntimeEnvironment.getApplication()), ObjectWrapper.wrap(asyncTask), publisher, 320, 240, false, 2097152, 5, 333, 10000)
        val executor = Executors.newSingleThreadExecutor()
        assertSize(320, 240, asyncTask.executeOnExecutor(executor, server.uri("/")).get(10, TimeUnit.SECONDS))
        assertNotSame(Looper.getMainLooper().thread, thread)
        executor.shutdown()
    }
}
