/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.protocol

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build.VERSION.SDK_INT
import android.util.Base64
import android.util.Log
import androidx.annotation.RequiresApi
import com.google.android.gms.cast.CastStatusCodes
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.KeyPairGenerator
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertPathValidator
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.PKIXParameters
import java.security.cert.TrustAnchor
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Arrays
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.SocketFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

private const val TAG = "GmsCastTls"

/** Statuses of a lost or failed connection that are not part of the public `CastStatusCodes`. */
object CastSocketStatus {
    const val PEER_DISCONNECTED = 2250
    const val IO_ERROR = 2251
    const val CONNECT_TIMEOUT = 2252
    const val SSL_ERROR = 2253
    const val HEARTBEAT_TIMEOUT = 2256
    const val SEND_FAILED = 2257
    const val CHANNEL_CLOSED = 2271

    fun of(e: Throwable): Int = when (e) {
        is SocketTimeoutException -> CONNECT_TIMEOUT
        is EOFException -> CHANNEL_CLOSED
        is CastAuthenticationException -> CastStatusCodes.AUTHENTICATION_FAILED
        is SSLException -> if (e.cause is SocketTimeoutException) CONNECT_TIMEOUT else SSL_ERROR
        else -> IO_ERROR
    }
}

/** Chooses what network to use for the connection to a receiver. */
interface CastNetworkSelector {
    /** The [SocketFactory] of the network that has the receiver, or `null` to use the default network. */
    fun socketFactoryFor(address: InetAddress): SocketFactory?
}

/**
 * Prefers the Wi-Fi or Ethernet network the receiver is on. The default network may be another one, for example when the Wi-Fi
 * network has no internet access or when there is a VPN.
 */
class CastLocalNetworkSelector(context: Context) : CastNetworkSelector {
    private val context = context.applicationContext ?: context

    override fun socketFactoryFor(address: InetAddress): SocketFactory? = try {
        if (SDK_INT >= 21) findNetwork(address) else null
    } catch (e: Exception) {
        Log.w(TAG, "Could not look up network for receiver", e)
        null
    }

    @RequiresApi(21)
    @Suppress("DEPRECATION") // allNetworks
    private fun findNetwork(address: InetAddress): SocketFactory? {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
        return manager.allNetworks.firstOrNull { network ->
            val capabilities = manager.getNetworkCapabilities(network)
            val local = capabilities != null && !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
            local && manager.getLinkProperties(network)?.linkAddresses.orEmpty().any { hasPrefix(it.address, it.prefixLength, address) }
        }?.socketFactory
    }

    companion object {
        internal fun hasPrefix(own: InetAddress, prefixLength: Int, other: InetAddress): Boolean {
            val a = own.address
            val b = other.address
            // An IPv6 link-local prefix is the same on every network and says nothing
            if (a.size != b.size || prefixLength <= 0 || prefixLength > a.size * 8 || (a.size > 4 && other.isLinkLocalAddress)) return false
            val bytes = prefixLength / 8
            for (i in 0 until bytes) if (a[i] != b[i]) return false
            val mask = (0xff00 shr (prefixLength % 8)) and 0xff
            return mask == 0 || (a[bytes].toInt() and mask) == (b[bytes].toInt() and mask)
        }
    }
}

/**
 * Opens the TLS connections to receivers.
 *
 * The TLS certificate of a receiver is self-signed, so it is not verified during the handshake. Instead the receiver can prove
 * that it was certified for Cast with [CastDeviceAuth], see [CastTransportConfig.deviceAuthMode].
 */
class CastClientTls(
    private val connectTimeoutMs: Int = 10_000,
    private val handshakeTimeoutMs: Int = 10_000,
    /** How long a read may block, 0 is unlimited: the heartbeat finds connections that are dead. */
    private val readTimeoutMs: Int = 0,
    private val networks: CastNetworkSelector? = null
) {
    /** A connection that still has to be established with [Connection.connect]. */
    fun newConnection(host: String, port: Int): Connection = Connection(host, port)

    inner class Connection internal constructor(private val host: String, private val port: Int) : Closeable {
        private var raw: Socket? = null
        private var ssl: SSLSocket? = null
        private var aborted = false

        /** Valid once [connect] returned. */
        lateinit var input: InputStream
            private set
        lateinit var output: OutputStream
            private set

        /** The self-signed TLS certificate of the receiver, in DER. */
        var peerCertificate: ByteArray = ByteArray(0)
            private set

        /** Blocks until the connection is established. */
        @Throws(IOException::class)
        fun connect() {
            try {
                // Would be this device
                if (host.isEmpty()) throw UnknownHostException("Receiver has no address")
                val socket = connectRaw(InetAddress.getByName(host))
                socket.tcpNoDelay = true
                socket.soTimeout = handshakeTimeoutMs
                val tls = newSslContext().socketFactory.createSocket(socket, host, port, true) as SSLSocket
                synchronized(this) {
                    ssl = tls
                    if (aborted) throw IOException("Connection was aborted")
                }
                tls.useClientMode = true
                if (TLS_1_2 !in tls.enabledProtocols && TLS_1_2 in tls.supportedProtocols) {
                    tls.enabledProtocols = tls.enabledProtocols + TLS_1_2
                }
                tls.startHandshake()
                peerCertificate = tls.session.peerCertificates.first().encoded
                tls.soTimeout = readTimeoutMs
                input = tls.inputStream
                output = tls.outputStream
            } catch (e: IOException) {
                close()
                throw e
            } catch (e: Exception) {
                close()
                throw IOException("Could not connect to receiver", e)
            }
        }

        private fun connectRaw(address: InetAddress): Socket {
            val bound = networks?.socketFactoryFor(address)
            if (bound != null) {
                try {
                    return connectRaw(bound.createSocket(), address)
                } catch (e: SocketTimeoutException) {
                    throw e
                } catch (e: IOException) {
                    Log.d(TAG, "Could not connect on local network: ${e.message}")
                }
            }
            return connectRaw(Socket(), address)
        }

        private fun connectRaw(socket: Socket, address: InetAddress): Socket {
            synchronized(this) {
                raw = socket
                if (aborted) throw IOException("Connection was aborted")
            }
            try {
                socket.connect(InetSocketAddress(address, port), connectTimeoutMs)
            } catch (e: Exception) {
                closeQuietly(socket)
                throw e
            }
            return socket
        }

        /**
         * Makes every thread that is blocked on this connection fail, without blocking itself. The thread that called [connect]
         * remains responsible for [close].
         */
        fun abort() {
            val socket = synchronized(this) {
                aborted = true
                raw
            } ?: return
            if (socket.isConnected) {
                // Closing the socket below the TLS layer would not reliably interrupt a read
                try { socket.shutdownInput() } catch (e: Exception) { closeQuietly(socket) }
                try { socket.shutdownOutput() } catch (e: Exception) { closeQuietly(socket) }
            } else {
                closeQuietly(socket)
            }
        }

        override fun close() {
            val (tls, socket) = synchronized(this) {
                aborted = true
                ssl to raw
            }
            closeQuietly(tls)
            closeQuietly(socket)
        }
    }

    private fun newSslContext(): SSLContext = SSLContext.getInstance("TLS").apply {
        // Not shared between connections, so that no session is resumed
        init(arrayOf(ClientKeyManager(CastClientCertificate.get())), arrayOf<TrustManager>(AcceptAllTrustManager), null)
    }

    /** Receivers are authenticated with [CastDeviceAuth]. */
    private object AcceptAllTrustManager : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = throw CertificateException("Not a server")
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            if (chain.isNullOrEmpty()) throw CertificateException("Receiver has no certificate")
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private class ClientKeyManager(private val identity: CastClientCertificate.Identity) : X509ExtendedKeyManager() {
        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(ALIAS)
        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = ALIAS
        override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?) = ALIAS
        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null
        override fun getCertificateChain(alias: String?): Array<X509Certificate> = arrayOf(identity.certificate)
        override fun getPrivateKey(alias: String?): PrivateKey = identity.privateKey
    }

    companion object {
        private const val ALIAS = "cast"
        private const val TLS_1_2 = "TLSv1.2"

        private fun closeQuietly(socket: Socket?) {
            try {
                socket?.close()
            } catch (e: Exception) {
                // Ignored
            }
        }
    }
}

/** The self-signed certificate Google Play Services presents to receivers. It is valid for a day and only kept in memory. */
internal object CastClientCertificate {
    private const val COMMON_NAME = "cast_nearby_client_auth"
    private const val VALIDITY_MS = 24 * 60 * 60 * 1000L
    private const val MIN_REMAINING_MS = 60 * 1000L
    private const val KEY_SIZE = 2048
    private const val SERIAL_BITS = 512

    private const val TAG_INTEGER = 0x02
    private const val TAG_BIT_STRING = 0x03
    private const val TAG_UTF8_STRING = 0x0c
    private const val TAG_UTC_TIME = 0x17
    private const val TAG_SEQUENCE = 0x30
    private const val TAG_SET = 0x31
    private const val TAG_EXPLICIT_0 = 0xa0
    private val OID_COMMON_NAME = byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03)

    /** `SEQUENCE { sha256WithRSAEncryption, NULL }` */
    private val SHA256_WITH_RSA = der(
        TAG_SEQUENCE,
        byteArrayOf(0x06, 0x09, 0x2a, 0x86.toByte(), 0x48, 0x86.toByte(), 0xf7.toByte(), 0x0d, 0x01, 0x01, 0x0b),
        byteArrayOf(0x05, 0x00)
    )

    class Identity(val privateKey: PrivateKey, val certificate: X509Certificate)

    private var current: Identity? = null

    @Synchronized
    fun get(now: Long = System.currentTimeMillis()): Identity =
        current?.takeIf { it.certificate.notBefore.time <= now && now < it.certificate.notAfter.time - MIN_REMAINING_MS }
            ?: generate(now).also { current = it }

    /** @param issuer who signs the certificate, by default it is self-signed */
    fun generate(now: Long, commonName: String = COMMON_NAME, issuer: Identity? = null): Identity {
        val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(KEY_SIZE) }.generateKeyPair()
        val name = der(TAG_SEQUENCE, der(TAG_SET, der(TAG_SEQUENCE, OID_COMMON_NAME, der(TAG_UTF8_STRING, commonName.toByteArray(Charsets.UTF_8)))))
        val tbsCertificate = der(
            TAG_SEQUENCE,
            der(TAG_EXPLICIT_0, der(TAG_INTEGER, byteArrayOf(2))), // Version 3
            der(TAG_INTEGER, BigInteger(SERIAL_BITS, SecureRandom()).toByteArray()),
            SHA256_WITH_RSA,
            issuer?.certificate?.subjectX500Principal?.encoded ?: name,
            der(TAG_SEQUENCE, utcTime(now), utcTime(now + VALIDITY_MS)),
            name,
            keyPair.public.encoded
        )
        val signature = Signature.getInstance("SHA256withRSA").run {
            initSign(issuer?.privateKey ?: keyPair.private)
            update(tbsCertificate)
            sign()
        }
        val certificate = der(TAG_SEQUENCE, tbsCertificate, SHA256_WITH_RSA, der(TAG_BIT_STRING, byteArrayOf(0), signature))
        return Identity(keyPair.private, parseCertificate(certificate))
    }

    private fun utcTime(time: Long): ByteArray {
        val format = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        return der(TAG_UTC_TIME, format.format(Date(time)).toByteArray(Charsets.US_ASCII))
    }

    private fun der(tag: Int, vararg content: ByteArray): ByteArray = ByteArrayOutputStream().apply {
        val length = content.sumOf { it.size }
        write(tag)
        if (length < 0x80) {
            write(length)
        } else {
            val bytes = BigInteger.valueOf(length.toLong()).toByteArray().dropWhile { it == 0.toByte() }.toByteArray()
            write(0x80 or bytes.size)
            write(bytes, 0, bytes.size)
        }
        content.forEach { write(it, 0, it.size) }
    }.toByteArray()
}

internal fun parseCertificate(der: ByteArray): X509Certificate =
    CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream()) as X509Certificate

class CastAuthenticationException(message: String) : IOException(message)

enum class CastDeviceAuthMode {
    /** Do not ask the receiver to authenticate. */
    OFF,

    /** Ask the receiver to authenticate and log the result, but use it in any case. */
    LOG_ONLY,

    /** Only use receivers that were certified for Cast. */
    REQUIRED
}

/** Verifies that a receiver has a certificate issued by Google, for the TLS connection it is asked on. */
object CastDeviceAuth {
    enum class Result { VERIFIED, DEVICE_ERROR, INVALID_RESPONSE, NONCE_MISMATCH, UNTRUSTED, SIGNATURE_MISMATCH }

    private const val NONCE_LENGTH = 16
    private const val WEEK_MS = 7 * 24 * 60 * 60 * 1000L

    fun newNonce(): ByteArray = ByteArray(NONCE_LENGTH).also { SecureRandom().nextBytes(it) }

    fun challenge(nonce: ByteArray): ByteArray = DeviceAuthMessage.Challenge(senderNonce = nonce).encode()

    /**
     * @param payload         what the receiver sent in response to the [challenge] with the given [nonce]
     * @param peerCertificate the certificate the receiver uses for TLS
     */
    fun verify(payload: ByteArray, nonce: ByteArray, peerCertificate: ByteArray, trustAnchors: Set<TrustAnchor> = castTrustAnchors, now: Date = Date()): Result {
        val response = try {
            when (val message = DeviceAuthMessage.decode(payload)) {
                is DeviceAuthMessage.Response -> message
                is DeviceAuthMessage.Error -> return Result.DEVICE_ERROR
                else -> return Result.INVALID_RESPONSE
            }
        } catch (e: CastProtocolException) {
            return Result.INVALID_RESPONSE
        }
        // Receivers with old firmware ignore the nonce and sign the TLS certificate only
        if (response.senderNonce.isNotEmpty() && !Arrays.equals(response.senderNonce, nonce)) return Result.NONCE_MISMATCH
        val chain = try {
            (listOf(response.clientAuthCertificate) + response.intermediateCertificates).map { parseCertificate(it) }
        } catch (e: CertificateException) {
            return Result.INVALID_RESPONSE
        }
        return try {
            if (!isTrusted(chain, trustAnchors, now)) return Result.UNTRUSTED
            val verified = signatureFor(response).run {
                initVerify(chain.first().publicKey)
                update(response.senderNonce)
                update(peerCertificate)
                verify(response.signature)
            }
            if (verified) Result.VERIFIED else Result.SIGNATURE_MISMATCH
        } catch (e: Exception) {
            Result.SIGNATURE_MISMATCH
        }
    }

    private fun isTrusted(chain: List<X509Certificate>, trustAnchors: Set<TrustAnchor>, now: Date): Boolean = try {
        // The certificates of old receivers expired, but can't be replaced
        val expiry = chain.minOf { it.notAfter.time }
        val parameters = PKIXParameters(trustAnchors).apply {
            isRevocationEnabled = false
            date = if (now.time < expiry) now else Date(maxOf(expiry - WEEK_MS, chain.maxOf { it.notBefore.time }))
        }
        val path = CertificateFactory.getInstance("X.509").generateCertPath(chain)
        CertPathValidator.getInstance("PKIX").validate(path, parameters)
        true
    } catch (e: Exception) {
        Log.d(TAG, "Certificate of receiver is not trusted: ${e.message}")
        false
    }

    private fun signatureFor(response: DeviceAuthMessage.Response): Signature {
        val digest = if (response.hashAlgorithm == DeviceAuthMessage.HASH_SHA256) "SHA256" else "SHA1"
        return Signature.getInstance(if (response.signatureAlgorithm == DeviceAuthMessage.SIGNATURE_RSASSA_PSS) "${digest}withRSA/PSS" else "${digest}withRSA")
    }

    private val castTrustAnchors: Set<TrustAnchor> by lazy {
        listOf(EUREKA_ROOT_CA, CAST_ROOT_CA).map { TrustAnchor(parseCertificate(Base64.decode(it, Base64.DEFAULT)), null) }.toSet()
    }

    private const val EUREKA_ROOT_CA =
        "MIIDwzCCAqugAwIBAgIBATANBgkqhkiG9w0BAQUFADB8MQswCQYDVQQGEwJVUzETMBEGA1UECAwKQ2FsaWZvcm5pYTEWMBQGA1UEBwwNTW91bn" +
        "RhaW4gVmlldzETMBEGA1UECgwKR29vZ2xlIEluYzESMBAGA1UECwwJR29vZ2xlIFRWMRcwFQYDVQQDDA5FdXJla2EgUm9vdCBDQTAeFw0xMjEy" +
        "MTcyMjM5MzNaFw0zMjEyMTIyMjM5MzNaMHwxCzAJBgNVBAYTAlVTMRMwEQYDVQQIDApDYWxpZm9ybmlhMRYwFAYDVQQHDA1Nb3VudGFpbiBWaW" +
        "V3MRMwEQYDVQQKDApHb29nbGUgSW5jMRIwEAYDVQQLDAlHb29nbGUgVFYxFzAVBgNVBAMMDkV1cmVrYSBSb290IENBMIIBIjANBgkqhkiG9w0B" +
        "AQEFAAOCAQ8AMIIBCgKCAQEAuRHQ6hLcMuHfXDNrGXMdnZ7QOXa/pYQJpv1ubencjzZO6YgCvZ/06ET9TPWaAlZqRypjbFhFzHxmJNx5ecMqpL" +
        "KLoPeitc0Gftu+7AyG8g0kYHSEyikjhALYp+078ewmR1TjsS3mZA/2csXpmFIXwPzyLCDIQPhHyTKeO5exi/WYJHBjZhnBUugEBT1fjbzYS693" +
        "mG8feNG2UCdN5OwUaWcfWK+poBEmPJQyB3/X6Wkfrj9PY4qPidbyGXhcIY6xtlfYwOHufW7d8ToKavG6//mDL9y1pCAXYzbvyGIZzFbOsuoxiU" +
        "t4WMG/AxOZ4BLyiKqblNrddnkXHjTRCsQHRQIDAQABo1AwTjAdBgNVHQ4EFgQURE4qR1jYuUiR9k/OdKkdMpqNjekwHwYDVR0jBBgwFoAURE4q" +
        "R1jYuUiR9k/OdKkdMpqNjekwDAYDVR0TBAUwAwEB/zANBgkqhkiG9w0BAQUFAAOCAQEAP8gmoG5cBUB5oZipM95odIXurrccM1mwEd6f9E/T61" +
        "EJfUd+blGF9FTNg5glsbqwV+yT2xLi7FFJepZzm8iWbYWM0+E9+jLiWAx3bYcMNAGqMKl24MDn214b6RAwpOAJSSa5WM1aB+VQdd6aO/ZTfrFT" +
        "XkUnTxfjCDOyUAq79PwllyneQXUw+nc4qmWKc0/qEXvrfBdgJw68PnZS2IvtGvjrN7sR/a5wFwr+4K0Gsx9pinIEwsAzC9YvY0wzERS4YjaIxQ" +
        "NlARmj7wC7bw6S/zQcodYx0Fxen5l9x8q9fHIL9Fylfm4EqNKZLFEBFP6iSPB+voQNtNPi8w593ov1Mw=="

    private const val CAST_ROOT_CA =
        "MIIDxTCCAq2gAwIBAgIBAjANBgkqhkiG9w0BAQUFADB1MQswCQYDVQQGEwJVUzETMBEGA1UECAwKQ2FsaWZvcm5pYTEWMBQGA1UEBwwNTW91bn" +
        "RhaW4gVmlldzETMBEGA1UECgwKR29vZ2xlIEluYzENMAsGA1UECwwEQ2FzdDEVMBMGA1UEAwwMQ2FzdCBSb290IENBMB4XDTE0MDQwMjE3MzQy" +
        "NloXDTM0MDMyODE3MzQyNlowdTELMAkGA1UEBhMCVVMxEzARBgNVBAgMCkNhbGlmb3JuaWExFjAUBgNVBAcMDU1vdW50YWluIFZpZXcxEzARBg" +
        "NVBAoMCkdvb2dsZSBJbmMxDTALBgNVBAsMBENhc3QxFTATBgNVBAMMDENhc3QgUm9vdCBDQTCCASIwDQYJKoZIhvcNAQEBBQADggEPADCCAQoC" +
        "ggEBALrZZZ3aOdPBd/bU0K6PWAhoOUqV7XDP/XkIqarl6binLaBnR4qeyc9wswWHaRHscJiXw+bDw+u9xrA9/E/BXjif2s9zMAZbeTfBXoyHR5" +
        "SaQZIq1pXEcVwnXQixgMaSvRvjQZeh7HWfVZ4+n48cx2VkB9OzlqEEn5HE3gp7bNnIwHgxoBlCqeiD48788c7CLiRGlQkZysBGsuUButdP87/2" +
        "aa2ZBPqgBzkO5t9RRwfA5KlcS5TFL7OgMH/nlWuyrzIN8YzVbct7R6cIq8sno03PSlrxBdH4YsUQKnRpquZLlvub2GPkWGbTrYpu/3te+aVWHi" +
        "2CMVvw4iTmQUofrhMCAwEAAaNgMF4wDwYDVR0TBAgwBgEB/wIBAjAdBgNVHQ4EFgQUfJoefd95VLzXzF7KmYZFeWV0KBkwHwYDVR0jBBgwFoAU" +
        "fJoefd95VLzXzF7KmYZFeWV0KBkwCwYDVR0PBAQDAgEGMA0GCSqGSIb3DQEBBQUAA4IBAQCA9Fr7PSgZUSDX1PsSl0pl8lg1kncwavHXtlEaf5" +
        "rNx3sDQq1VagCv8OEGwr1reHXb/kERU0o5u5o6xlk0Lywz47LWXI/deOtxWznag5DFMeI/I+/a6ystd17ew0PSyWtZgsrV7fqhZFvL8Q0aYuGc" +
        "6KcYcPBfF5b47Ybbrh3gzz5dLu4WbZUrPP2X8wVaJGhNObb45Fi69eAmeFHFW11OCeVsR4t6Wi6JU+bMNlsmPPhyQwKC0ivN8NOj7BM+UtWDPQ" +
        "fcHUNlejMCAaPOt9ZgUTsJwiOKMv6YGWBik4XNNEbb1SMPedp3ACoCbYNYzgN3NeGjIJPCSqKkRhx1LB9N"
}
