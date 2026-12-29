/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.passwords

import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit

class PasswordAuthenticationTest {
    private class Fixture : java.io.Closeable {
        val server = MockWebServer().apply { start() }
        val rejected = ArrayList<String>()
        var loads = 0
        val session = PasswordOAuthSession({ "synthetic-bearer-${++loads}" }, { rejected.add(it) })
        fun client(): OkHttpClient = OkHttpClient.Builder().addInterceptor { chain ->
            chain.proceed(chain.request().newBuilder().url(server.url(chain.request().url.encodedPath)).build())
        }.build()
        fun transport(method: PasswordMethod = PasswordMethod.CREATE, refresh: Boolean = true): GooglePasswordTransport {
            // Only synthetic tokens are sent to a loopback HTTP server. Product host validation still runs.
            return GooglePasswordTransport(session::token, "https://${method.host}/".toHttpUrl(), client(),
                if (refresh) session::reject else null)
        }
        fun request() = server.takeRequest(2, TimeUnit.SECONDS) ?: throw AssertionError("Missing request")
        override fun close() { server.shutdown() }
    }

    private fun success(raw: ByteArray = byteArrayOf()) = MockResponse().setBody(Buffer().write(frame(raw)))
        .setHeader("grpc-status", "0")
    private fun frame(raw: ByteArray) = ByteBuffer.allocate(raw.size + 5).put(0).putInt(raw.size).put(raw).array()

    @Test fun httpUnauthorizedRefreshesOnceAndResendsTheExactMutation() = Fixture().use { f ->
        val request = Proto.field(1, "synthetic-parent") + Proto.field(4, "stable-operation")
        val result = Proto.field(1, "synthetic-resource")
        f.server.enqueue(MockResponse().setResponseCode(401).setBody("excluded server details"))
        f.server.enqueue(success(result))
        assertArrayEquals(result, f.transport().invoke(PasswordMethod.CREATE, request))
        val first = f.request(); val second = f.request()
        assertEquals("Bearer synthetic-bearer-1", first.getHeader("Authorization"))
        assertEquals("Bearer synthetic-bearer-2", second.getHeader("Authorization"))
        assertEquals("/${PasswordMethod.CREATE.service}/CreatePassword", second.path)
        assertArrayEquals(first.body.readByteArray(), second.body.readByteArray())
        assertEquals(listOf("synthetic-bearer-1"), f.rejected); assertEquals(2, f.loads)
    }

    @Test fun grpcTrailerUnauthorizedAlsoRefreshesAfterConsumingTheResponse() = Fixture().use { f ->
        f.server.enqueue(MockResponse().setChunkedBody(Buffer().write(frame(byteArrayOf())), 3)
            .setTrailers(Headers.headersOf("grpc-status", "16")))
        f.server.enqueue(success())
        f.transport().invoke(PasswordMethod.BATCH_UPDATE, Proto.field(3, "registered-client"))
        assertEquals(2, f.server.requestCount); assertEquals(2, f.loads)
        assertEquals(listOf("synthetic-bearer-1"), f.rejected)
        assertArrayEquals(f.request().body.readByteArray(), f.request().body.readByteArray())
    }

    @Test fun persistentUnauthorizedIsBoundedAndInvalidatesTheSecondRejectedToken() = Fixture().use { f ->
        repeat(2) { f.server.enqueue(MockResponse().setResponseCode(401)) }
        val failure = assertThrows(PasswordRpcException::class.java) {
            f.transport().invoke(PasswordMethod.CREATE, byteArrayOf())
        }
        assertEquals(16, failure.code); assertFalse(failure.outcomeUnknown)
        assertEquals(2, f.server.requestCount); assertEquals(2, f.loads)
        assertEquals(listOf("synthetic-bearer-1", "synthetic-bearer-2"), f.rejected)
    }

    @Test fun deniedConsentDoesNotInvalidateOrRetry() = Fixture().use { f ->
        f.server.enqueue(MockResponse().setResponseCode(403))
        val failure = assertThrows(PasswordRpcException::class.java) {
            f.transport().invoke(PasswordMethod.CREATE, byteArrayOf())
        }
        assertEquals(7, failure.code); assertFalse(failure.outcomeUnknown)
        assertEquals(1, f.server.requestCount); assertTrue(f.rejected.isEmpty())
    }

    @Test fun unauthorizedRetryAbortsBeforeSecondSendWhenDeadlineExpires() = Fixture().use { f ->
        var remaining = 2_000L
        val session = PasswordOAuthSession(
            load = {
                val n = ++f.loads
                if (n == 2) remaining = 0L // Simulate slow OAuth refresh pushing past deadline before retry send.
                "synthetic-bearer-$n"
            },
            invalidate = { f.rejected.add(it) },
        )
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            chain.proceed(chain.request().newBuilder().url(f.server.url(chain.request().url.encodedPath)).build())
        }.build()
        val transport = GooglePasswordTransport(
            token = session::token,
            endpoint = "https://${PasswordMethod.CREATE_WEBAUTHN.host}/".toHttpUrl(),
            client = client,
            rejectedToken = session::reject,
            beforeAttempt = { if (remaining <= 0L) throw PreLaunchCancelledException("expired") },
            remainingMillis = { remaining },
        )
        f.server.enqueue(MockResponse().setResponseCode(401))
        f.server.enqueue(success())

        assertThrows(PreLaunchCancelledException::class.java) {
            transport.invoke(PasswordMethod.CREATE_WEBAUTHN, Proto.field(1, "synthetic-parent"))
        }
        assertEquals("Expired retry must never be sent over the network", 1, f.server.requestCount)
        assertEquals(listOf("synthetic-bearer-1"), f.rejected)
    }

    @Test fun mutatingRequestTimingOutAfterSendPreservesOutcomeUnknownForReconciliation() = Fixture().use { f ->
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            chain.proceed(chain.request().newBuilder().url(f.server.url(chain.request().url.encodedPath)).build())
        }.build()
        val transport = GooglePasswordTransport(
            token = f.session::token,
            endpoint = "https://${PasswordMethod.CREATE_WEBAUTHN.host}/".toHttpUrl(),
            client = client,
            rejectedToken = f.session::reject,
            remainingMillis = { 100L },
        )
        f.server.enqueue(MockResponse().setHeadersDelay(500, TimeUnit.MILLISECONDS).setBody(Buffer().write(frame(byteArrayOf()))).setHeader("grpc-status", "0"))

        val failure = assertThrows(PasswordRpcException::class.java) {
            transport.invoke(PasswordMethod.CREATE_WEBAUTHN, Proto.field(1, "synthetic-parent"))
        }
        assertEquals(14, failure.code)
        assertTrue("Already-sent mutating call must remain outcomeUnknown=true for reconciliation", failure.outcomeUnknown)
        assertEquals(1, f.server.requestCount)
    }

    @Test fun passkeySnapshotPaginationAbortsBeforeNextPageWhenDeadlineExpires() = Fixture().use { f ->
        var remaining = 2_000L
        var pageCount = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            pageCount++
            val response = chain.proceed(chain.request().newBuilder().url(f.server.url(chain.request().url.encodedPath)).build())
            if (pageCount == 1) remaining = 0L // Deadline expires while processing page 1.
            response
        }.build()
        val transport = GooglePasswordTransport(
            token = f.session::token,
            endpoint = "https://${PasswordMethod.LIST_WEBAUTHN.host}/".toHttpUrl(),
            client = client,
            rejectedToken = f.session::reject,
            beforeAttempt = { if (remaining <= 0L) throw PreLaunchCancelledException("expired") },
            remainingMillis = { remaining },
        )
        val page1 = Proto.field(2, "page-2-token".toByteArray())
        f.server.enqueue(success(page1))
        f.server.enqueue(success(byteArrayOf()))

        assertThrows(PreLaunchCancelledException::class.java) {
            PasskeyApi(transport).snapshot("users/me/birthdays/synthetic-b1")
        }
        assertEquals("Expired exclusion snapshot must abort before fetching page 2", 1, f.server.requestCount)
    }

    @Test fun attemptLaunchTracksDefinitelyUnsentFailuresAcrossOwnerChecksAndAuthRetry() = Fixture().use { f ->
        // 1. Owner check throwing VaultLockedException before attempt 0 never marks the attempt launched.
        var launchedState = true
        val lockedTransport = GooglePasswordTransport(
            token = f.session::token,
            endpoint = "https://${PasswordMethod.CREATE_WEBAUTHN.host}/".toHttpUrl(),
            client = f.client(),
            rejectedToken = f.session::reject,
            beforeAttempt = { throw VaultLockedException() },
            onAttemptLaunch = { launchedState = it },
        )
        assertThrows(VaultLockedException::class.java) {
            lockedTransport.invoke(PasswordMethod.CREATE_WEBAUTHN, byteArrayOf())
        }
        assertFalse("Owner failure before send must report launched=false", launchedState)
        assertEquals(0, f.server.requestCount)

        // 2. Definite 401 on attempt 0 followed by AuthTokenUnavailableException on attempt 1 resets launched=false.
        f.server.enqueue(MockResponse().setResponseCode(401))
        var tokenCalls = 0
        val retryTransitions = ArrayList<Boolean>()
        val retryTokenFailSession = PasswordOAuthSession(
            {
                tokenCalls++
                if (tokenCalls == 1) "synthetic-token-1" else throw AuthTokenUnavailableException()
            },
            { f.rejected.add(it) },
        )
        val retryTokenFailTransport = GooglePasswordTransport(
            token = retryTokenFailSession::token,
            endpoint = "https://${PasswordMethod.CREATE_WEBAUTHN.host}/".toHttpUrl(),
            client = f.client(),
            rejectedToken = retryTokenFailSession::reject,
            onAttemptLaunch = { retryTransitions.add(it) },
        )
        assertThrows(AuthTokenUnavailableException::class.java) {
            retryTokenFailTransport.invoke(PasswordMethod.CREATE_WEBAUTHN, byteArrayOf())
        }
        assertEquals(1, f.server.requestCount)
        assertFalse("Token failure after definite 401 must end with launched=false", retryTransitions.last())

        // 3. Definite 401 on attempt 0 followed by VaultLockedException in beforeAttempt on attempt 1 resets launched=false.
        f.server.enqueue(MockResponse().setResponseCode(401))
        var beforeCalls = 0
        var lastLaunched = true
        val retryLockTransport = GooglePasswordTransport(
            token = f.session::token,
            endpoint = "https://${PasswordMethod.CREATE_WEBAUTHN.host}/".toHttpUrl(),
            client = f.client(),
            rejectedToken = f.session::reject,
            beforeAttempt = {
                beforeCalls++
                if (beforeCalls >= 3) throw VaultLockedException()
            },
            onAttemptLaunch = { lastLaunched = it },
        )
        assertThrows(VaultLockedException::class.java) {
            retryLockTransport.invoke(PasswordMethod.CREATE_WEBAUTHN, byteArrayOf())
        }
        assertEquals(2, f.server.requestCount)
        assertFalse("Owner check failure after definite 401 must end with launched=false", lastLaunched)

        // 4. Ambiguous network disconnect after sending preserves launched=true for pending reconciliation.
        f.server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        var disconnectLaunched = false
        val disconnectTransport = GooglePasswordTransport(
            token = f.session::token,
            endpoint = "https://${PasswordMethod.CREATE_WEBAUTHN.host}/".toHttpUrl(),
            client = f.client(),
            rejectedToken = f.session::reject,
            onAttemptLaunch = { disconnectLaunched = it },
        )
        val disconnectFailure = assertThrows(PasswordRpcException::class.java) {
            disconnectTransport.invoke(PasswordMethod.CREATE_WEBAUTHN, byteArrayOf())
        }
        assertTrue(disconnectFailure.outcomeUnknown)
        assertTrue("Ambiguous wire failure must keep launched=true", disconnectLaunched)
    }

    @Test fun disconnectedMutationHasAnUnknownOutcomeAndIsNotRetried() = Fixture().use { f ->
        f.server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        val failure = assertThrows(PasswordRpcException::class.java) {
            f.transport().invoke(PasswordMethod.CREATE, byteArrayOf())
        }
        assertEquals(14, failure.code); assertTrue(failure.outcomeUnknown)
        assertEquals(1, f.server.requestCount); assertTrue(f.rejected.isEmpty())
    }

    @Test fun slowResponseCannotHoldTheAccountLockPastTheReferenceRpcDeadline() = Fixture().use { f ->
        // Each byte arrives within readTimeout. Only a whole-call deadline bounds this response.
        f.server.enqueue(success(ByteArray(24)).throttleBody(1, 1, TimeUnit.SECONDS))
        val started = System.nanoTime()
        val failure = assertThrows(PasswordRpcException::class.java) {
            f.transport().invoke(PasswordMethod.CREATE, byteArrayOf())
        }
        val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        assertTrue("Deadline did not bound the complete RPC", elapsed in 8_000..20_000)
        assertTrue(failure.outcomeUnknown)
        assertEquals(1, f.server.requestCount); assertTrue(f.rejected.isEmpty())
    }

    @Test fun redirectCannotMoveTheBearerOrTriggerAuthenticationRecovery() = Fixture().use { f ->
        MockWebServer().use { other ->
            other.start()
            f.server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", other.url("/unexpected")))
            val failure = assertThrows(PasswordRpcException::class.java) {
                f.transport().invoke(PasswordMethod.CREATE, byteArrayOf())
            }
            assertTrue(failure.outcomeUnknown); assertEquals(1, f.server.requestCount)
            assertEquals(0, other.requestCount); assertTrue(f.rejected.isEmpty())
        }
    }

    @Test fun registrationRecoveryDoesNotInvalidateTheIndependentPasswordSession() = Fixture().use { f ->
        val passwordInvalidations = ArrayList<String>()
        var passwordLoads = 0
        val passwords = PasswordOAuthSession({ passwordLoads++; "synthetic-password-scope" }, passwordInvalidations::add)
        assertEquals("synthetic-password-scope", passwords.token())
        f.server.enqueue(MockResponse().setResponseCode(401))
        f.server.enqueue(success())
        f.transport(PasswordMethod.CREATE_DEVICE).invoke(PasswordMethod.CREATE_DEVICE, Proto.field(4, "stable-nonce"))
        assertEquals("/${PasswordMethod.CREATE_DEVICE.service}/CreateDeviceInfo", f.request().path)
        assertEquals("/${PasswordMethod.CREATE_DEVICE.service}/CreateDeviceInfo", f.request().path)
        assertEquals(2, f.loads); assertEquals(1, passwordLoads)
        assertEquals("synthetic-password-scope", passwords.token()); assertTrue(passwordInvalidations.isEmpty())
    }

    @Test fun noRefreshCallbackPreservesTheExplicitFailure() = Fixture().use { f ->
        f.server.enqueue(MockResponse().setResponseCode(401))
        assertThrows(PasswordRpcException::class.java) { f.transport(refresh = false).invoke(PasswordMethod.CREATE, byteArrayOf()) }
        assertEquals(1, f.server.requestCount); assertEquals(1, f.loads); assertTrue(f.rejected.isEmpty())
    }

    @Test fun rejectedTokenCannotBeReusedWhenNativeInvalidationFails() {
        var loads = 0
        val session = PasswordOAuthSession({ "synthetic-${++loads}" }, { throw VaultLockedException() })
        assertThrows(VaultLockedException::class.java) { session.reject(session.token()) }
        assertEquals("synthetic-2", session.token())
        assertEquals("PasswordOAuthSession[redacted]", session.toString())
    }

    @Test fun missingNativeTokenFailsBeforeAnyRpc() = Fixture().use { f ->
        val session = PasswordOAuthSession({ null }, { throw AssertionError("No token to invalidate") })
        val transport = GooglePasswordTransport(session::token, "https://${PasswordMethod.CREATE.host}/".toHttpUrl(), rejectedToken = session::reject)
        assertThrows(VaultLockedException::class.java) { transport.invoke(PasswordMethod.CREATE, byteArrayOf()) }
        assertEquals(0, f.server.requestCount)
    }
}
