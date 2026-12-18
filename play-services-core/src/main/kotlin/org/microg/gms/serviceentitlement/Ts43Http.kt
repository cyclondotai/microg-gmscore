/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.serviceentitlement

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLConnection

/** One HTTP request to an entitlement server. Redirects are not followed by the transport. */
data class Ts43HttpRequest(
    val method: String,
    val url: String,
    val headers: List<Pair<String, String>>,
    val body: String? = null,
    val timeoutSeconds: Int = DEFAULT_TIMEOUT_SECONDS,
) {
    fun header(name: String): String? = headers.firstOrNull { it.first.equals(name, ignoreCase = true) }?.second
    fun headers(name: String): List<String> = headers.filter { it.first.equals(name, ignoreCase = true) }.map { it.second }
}

/** An entitlement server's response. [contentType] and [retryAfter] are empty when the server sent none. */
data class Ts43HttpResponse(
    val code: Int,
    val contentType: String = "",
    val body: String = "",
    val setCookies: List<String> = emptyList(),
    val retryAfter: String = "",
    val location: String? = null,
)

/**
 * Sends one request. Implementations throw [Ts43Exception] for failures they can classify and may throw
 * [IOException], which the client treats as [Ts43Error.SERVER_NOT_CONNECTABLE].
 */
fun interface Ts43Transport {
    @Throws(IOException::class)
    fun execute(request: Ts43HttpRequest): Ts43HttpResponse
}

/**
 * [Ts43Transport] over [HttpURLConnection]. [open] opens the connection, so the service can route it over the
 * carrier configuration's `android.net.Network` with `Network::openConnection`.
 */
class UrlConnectionTransport(
    private val open: (URL) -> URLConnection = { it.openConnection() },
) : Ts43Transport {
    override fun execute(request: Ts43HttpRequest): Ts43HttpResponse {
        val connection = try {
            open(URL(request.url)) as HttpURLConnection
        } catch (e: IOException) {
            throw Ts43Exception(Ts43Error.SERVER_NOT_CONNECTABLE, "Unable to connect to the entitlement server", cause = e)
        } catch (e: ClassCastException) {
            throw Ts43Exception(Ts43Error.SERVER_NOT_CONNECTABLE, "Not an HTTP URL", cause = e)
        }
        try {
            try {
                connection.instanceFollowRedirects = false
                connection.requestMethod = request.method
                connection.connectTimeout = request.timeoutSeconds * 1000
                connection.readTimeout = request.timeoutSeconds * 1000
                connection.useCaches = false
                for ((name, value) in request.headers) connection.addRequestProperty(name, value)
                if (request.body != null) {
                    connection.doOutput = true
                    connection.outputStream.use { it.write(request.body.toByteArray(Charsets.UTF_8)) }
                }
            } catch (e: IOException) {
                throw Ts43Exception(Ts43Error.SERVER_NOT_CONNECTABLE, "Unable to connect to the entitlement server", cause = e)
            }
            val code = try {
                connection.responseCode
            } catch (e: IOException) {
                throw Ts43Exception(Ts43Error.HTTP_STATUS_NOT_SUCCESS, "Unable to read the response status", cause = e)
            }
            val body = try {
                val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                stream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
            } catch (e: IOException) {
                if (code in 200..299) {
                    throw Ts43Exception(Ts43Error.MALFORMED_HTTP_RESPONSE, "Unable to read the response body", httpStatus = code, cause = e)
                }
                ""
            }
            val cookies = connection.headerFields.orEmpty()
                .filterKeys { it != null && (it.equals("Set-Cookie", ignoreCase = true) || it.equals("Set-Cookie2", ignoreCase = true)) }
                .values.flatten()
            return Ts43HttpResponse(
                code = code,
                contentType = connection.contentType.orEmpty(),
                body = body,
                setCookies = cookies,
                retryAfter = connection.getHeaderField("Retry-After").orEmpty(),
                location = connection.getHeaderField("Location"),
            )
        } finally {
            connection.disconnect()
        }
    }
}
