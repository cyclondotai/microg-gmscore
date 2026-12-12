/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.vending.billing.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class HttpClientDownloadTest {

    private fun withSingleHttpResponse(
        statusLine: String,
        headers: Map<String, String> = emptyMap(),
        body: String,
        block: suspend (baseUrl: String) -> Unit,
    ) = runBlocking {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val responder = thread(start = true, isDaemon = true) {
                runCatching {
                    server.accept().use { socket ->
                        val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val bodyBytes = body.toByteArray(Charsets.UTF_8)
                        val responseHeader = buildString {
                            append("HTTP/1.1 ").append(statusLine).append("\r\n")
                            append("Content-Length: ").append(bodyBytes.size).append("\r\n")
                            append("Connection: close\r\n")
                            headers.forEach { (k, v) -> append(k).append(": ").append(v).append("\r\n") }
                            append("\r\n")
                        }.toByteArray(Charsets.UTF_8)
                        socket.getOutputStream().apply {
                            write(responseHeader)
                            write(bodyBytes)
                            flush()
                        }
                    }
                }
            }
            try {
                block("http://127.0.0.1:${server.localPort}")
            } finally {
                responder.join(2000)
            }
        }
    }

    @Test
    fun failedDownloadDoesNotLeakSignedUrlOrResponseBody() {
        val secretToken = "TOP_SECRET_SIGNED_TOKEN_98765"
        val secretBody = "SENSITIVE_SERVER_ERROR_BODY"

        withSingleHttpResponse(statusLine = "403 Forbidden", body = secretBody) { baseUrl ->
            var thrown: HttpDownloadException? = null
            try {
                HttpClient().download(
                    url = "$baseUrl/signed-split.apk?token=$secretToken",
                    downloadTo = ByteArrayOutputStream(),
                )
            } catch (e: HttpDownloadException) {
                thrown = e
            }

            assertEquals(403, thrown?.statusCode)
            assertNull("sanitized exception must not wrap raw Ktor cause", thrown?.cause)
            val rendered = "${thrown?.message} | ${thrown?.toString()}"
            assertFalse("must not leak signed query token", rendered.contains(secretToken))
            assertFalse("must not leak signed path", rendered.contains("signed-split.apk"))
            assertFalse("must not leak server response body", rendered.contains(secretBody))
        }
    }

    @Test
    fun resumedDownloadRejects200OkAndMismatchedContentRangeAndAcceptsValid206() {
        // 1. Server ignores Range and replies 200 OK -> fail instead of appending full body.
        withSingleHttpResponse(statusLine = "200 OK", body = "0123456789") { baseUrl ->
            var ignoredRangeError: HttpDownloadException? = null
            try {
                HttpClient().download(
                    url = "$baseUrl/ignores-range",
                    downloadTo = ByteArrayOutputStream(),
                    downloadedBytes = 4,
                    expectedBytes = 10,
                )
            } catch (e: HttpDownloadException) {
                ignoredRangeError = e
            }
            assertEquals(200, ignoredRangeError?.statusCode)
            assertTrue(ignoredRangeError?.message?.contains("206") == true)
        }

        // 2. Server returns 206 with missing Content-Range -> fail.
        withSingleHttpResponse(
            statusLine = "206 Partial Content",
            body = "456789",
        ) { baseUrl ->
            var missingRangeError: HttpDownloadException? = null
            try {
                HttpClient().download(
                    url = "$baseUrl/missing-range",
                    downloadTo = ByteArrayOutputStream(),
                    downloadedBytes = 4,
                    expectedBytes = 10,
                )
            } catch (e: HttpDownloadException) {
                missingRangeError = e
            }
            assertEquals(206, missingRangeError?.statusCode)
        }

        // 3. Server returns 206 with mismatched start or total in Content-Range -> fail.
        for (badHeader in listOf("bytes 0-9/10", "bytes 4-8/10", "bytes 4-9/99")) {
            withSingleHttpResponse(
                statusLine = "206 Partial Content",
                headers = mapOf("Content-Range" to badHeader),
                body = "456789",
            ) { baseUrl ->
                var wrongRangeError: HttpDownloadException? = null
                try {
                    HttpClient().download(
                        url = "$baseUrl/wrong-range",
                        downloadTo = ByteArrayOutputStream(),
                        downloadedBytes = 4,
                        expectedBytes = 10,
                    )
                } catch (e: HttpDownloadException) {
                    wrongRangeError = e
                }
                assertEquals("header $badHeader must fail", 206, wrongRangeError?.statusCode)
            }
        }

        // 4. Server returns valid 206 with matching Content-Range and exact remaining bytes -> succeeds.
        withSingleHttpResponse(
            statusLine = "206 Partial Content",
            headers = mapOf("Content-Range" to "bytes 4-9/10"),
            body = "456789",
        ) { baseUrl ->
            val out = ByteArrayOutputStream()
            HttpClient().download(
                url = "$baseUrl/valid-range",
                downloadTo = out,
                downloadedBytes = 4,
                expectedBytes = 10,
            )
            assertEquals("456789", out.toString(Charsets.UTF_8.name()))
        }

        // 4. Truncated response with wrong final byte count -> fail.
        withSingleHttpResponse(statusLine = "200 OK", body = "01234") { baseUrl ->
            var truncatedError: HttpDownloadException? = null
            try {
                HttpClient().download(
                    url = "$baseUrl/truncated",
                    downloadTo = ByteArrayOutputStream(),
                    expectedBytes = 10,
                )
            } catch (e: HttpDownloadException) {
                truncatedError = e
            }
            assertEquals(200, truncatedError?.statusCode)
            assertTrue(truncatedError?.message?.contains("mismatch") == true)
        }
    }
}
