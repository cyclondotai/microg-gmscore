/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.cast.protocol.CastDeviceAuth.Result
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.ServerSocket
import java.security.Signature
import java.security.cert.TrustAnchor
import java.security.interfaces.RSAPublicKey
import java.util.Date

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class CastClientTlsTest {
    private val day = 24 * 60 * 60 * 1000L

    @Test
    fun `client certificate is like that of Google Play Services`() {
        val now = System.currentTimeMillis()
        val certificate = CastClientCertificate.get(now).certificate
        assertEquals("CN=cast_nearby_client_auth", certificate.subjectX500Principal.name)
        assertEquals("CN=cast_nearby_client_auth", certificate.issuerX500Principal.name)
        assertEquals(3, certificate.version)
        assertEquals(2048, (certificate.publicKey as RSAPublicKey).modulus.bitLength())
        assertEquals("SHA256WITHRSA", certificate.sigAlgName.uppercase())
        assertTrue(certificate.serialNumber.signum() > 0 && certificate.serialNumber.bitLength() in 400..512)
        assertEquals(day, certificate.notAfter.time - certificate.notBefore.time)
        certificate.checkValidity()
        certificate.verify(certificate.publicKey)
    }

    @Test
    fun `client certificate is replaced before it expires`() {
        val now = System.currentTimeMillis()
        val first = CastClientCertificate.get(now)
        assertSame(first, CastClientCertificate.get(now))
        assertSame(first, CastClientCertificate.get(first.certificate.notAfter.time - 61_000))
        val second = CastClientCertificate.get(first.certificate.notAfter.time - 59_000)
        assertNotSame(first, second)
        // The other tests need one that is valid now
        assertNotSame(second, CastClientCertificate.get(now))
    }

    @Test
    fun `receiver gets to see client certificate`() = FakeCastReceiver().use { receiver ->
        val connection = CastClientTls().newConnection(LOCALHOST, receiver.port)
        connection.connect()
        assertEquals(receiver.identity.certificate.encoded.toList(), connection.peerCertificate.toList())
        val seen = eventually { receiver.connections.firstOrNull() }
        assertEquals("CN=cast_nearby_client_auth", seen.clientCertificate?.subjectX500Principal?.name)
        connection.close()
        eventually { receiver.openConnections.isEmpty() }
        Unit
    }

    @Test
    fun `failures have a status`() {
        fun failure(host: String, port: Int, tls: CastClientTls = CastClientTls(connectTimeoutMs = 300, handshakeTimeoutMs = 300)): Int = try {
            tls.newConnection(host, port).connect()
            0
        } catch (e: Exception) {
            CastSocketStatus.of(e)
        }
        assertEquals(CastSocketStatus.IO_ERROR, failure(LOCALHOST, unusedPort()))
        FakeCastReceiver().use { assertEquals("No address is not this device", CastSocketStatus.IO_ERROR, failure("", it.port)) }
        ServerSocket(0, 5, InetAddress.getByName(LOCALHOST)).use { silent ->
            assertEquals(CastSocketStatus.CONNECT_TIMEOUT, failure(LOCALHOST, silent.localPort))
        }
        ServerSocket(0, 5, InetAddress.getByName(LOCALHOST)).use { noTls ->
            Thread {
                noTls.accept().run {
                    getOutputStream().write("HTTP/1.1 400 Bad Request\r\n\r\n".toByteArray())
                    Thread.sleep(200)
                    close()
                }
            }.start()
            assertEquals(CastSocketStatus.SSL_ERROR, failure(LOCALHOST, noTls.localPort))
        }
    }

    @Test
    fun `connecting can be aborted`() = ServerSocket(0, 5, InetAddress.getByName(LOCALHOST)).use { silent ->
        val connection = CastClientTls(handshakeTimeoutMs = 60_000).newConnection(LOCALHOST, silent.localPort)
        val thread = Thread {
            try {
                connection.connect()
            } catch (e: Exception) {
                // Expected
            }
        }
        thread.start()
        silent.accept()
        Thread.sleep(100)
        connection.abort()
        thread.join(5_000)
        assertFalse(thread.isAlive)
    }

    // Device authentication

    private val now = System.currentTimeMillis()
    private val root = CastClientCertificate.generate(now, "Root")
    private val device = CastClientCertificate.generate(now, "Device", root)
    private val anchors = setOf(TrustAnchor(root.certificate, null))
    private val tlsCertificate = byteArrayOf(1, 2, 3)
    private val nonce = CastDeviceAuth.newNonce()

    private fun response(
        signer: CastClientCertificate.Identity = device, signed: ByteArray = tlsCertificate, senderNonce: ByteArray = nonce, hash: Int = DeviceAuthMessage.HASH_SHA256
    ) = DeviceAuthMessage.Response(
        signature = Signature.getInstance(if (hash == DeviceAuthMessage.HASH_SHA256) "SHA256withRSA" else "SHA1withRSA").run {
            initSign(signer.privateKey)
            update(senderNonce)
            update(signed)
            sign()
        },
        clientAuthCertificate = device.certificate.encoded,
        senderNonce = senderNonce,
        hashAlgorithm = hash
    ).encode()

    private fun verify(payload: ByteArray, time: Long = now + 1000) = CastDeviceAuth.verify(payload, nonce, tlsCertificate, anchors, Date(time))

    @Test
    fun `certified receiver is verified`() {
        assertEquals(Result.VERIFIED, verify(response()))
        assertEquals("Old receiver", Result.VERIFIED, verify(response(senderNonce = ByteArray(0), hash = DeviceAuthMessage.HASH_SHA1)))
    }

    @Test
    fun `receiver with expired certificate is verified`() {
        // The certificates of the test are only valid for a day, those of a receiver for 20 years
        val old = CastClientCertificate.generate(now - 8 * day, "Root")
        val expired = CastClientCertificate.generate(now - 8 * day, "Device", old)
        val payload = DeviceAuthMessage.Response(
            signature = Signature.getInstance("SHA256withRSA").run {
                initSign(expired.privateKey)
                update(nonce)
                update(tlsCertificate)
                sign()
            },
            clientAuthCertificate = expired.certificate.encoded, senderNonce = nonce, hashAlgorithm = DeviceAuthMessage.HASH_SHA256
        ).encode()
        assertEquals(Result.VERIFIED, CastDeviceAuth.verify(payload, nonce, tlsCertificate, setOf(TrustAnchor(old.certificate, null)), Date(now)))
    }

    @Test
    fun `other receivers are not verified`() {
        assertEquals("Other connection", Result.SIGNATURE_MISMATCH, verify(response(signed = byteArrayOf(1, 2, 4))))
        assertEquals("Other device", Result.SIGNATURE_MISMATCH, verify(response(signer = root)))
        assertEquals("Replayed", Result.NONCE_MISMATCH, verify(response(senderNonce = ByteArray(16))))
        assertEquals(Result.DEVICE_ERROR, verify(DeviceAuthMessage.Error(2).encode()))
        assertEquals(Result.INVALID_RESPONSE, verify(byteArrayOf(1)))
        assertEquals(Result.INVALID_RESPONSE, verify(DeviceAuthMessage.Response().encode()))
        assertEquals(Result.INVALID_RESPONSE, verify(CastDeviceAuth.challenge(nonce)))
        // Not issued by Google
        assertEquals(Result.UNTRUSTED, CastDeviceAuth.verify(response(), nonce, tlsCertificate))
    }

    @Test
    fun `networks are told apart by prefix`() {
        fun matches(own: String, length: Int, other: String) = CastLocalNetworkSelector.hasPrefix(InetAddress.getByName(own), length, InetAddress.getByName(other))
        assertTrue(matches("192.168.1.2", 24, "192.168.1.200"))
        assertFalse(matches("192.168.1.2", 24, "192.168.2.2"))
        assertTrue(matches("10.0.2.16", 23, "10.0.3.1"))
        assertFalse(matches("10.0.2.16", 23, "10.0.4.1"))
        assertTrue(matches("10.0.2.16", 32, "10.0.2.16"))
        assertFalse(matches("10.0.2.16", 0, "10.0.2.16"))
        assertFalse(matches("10.0.2.16", 24, "2001:db8::1"))
        assertTrue(matches("2001:db8::1", 64, "2001:db8::2"))
        assertFalse(matches("fe80::1", 64, "fe80::2"))
    }
}
