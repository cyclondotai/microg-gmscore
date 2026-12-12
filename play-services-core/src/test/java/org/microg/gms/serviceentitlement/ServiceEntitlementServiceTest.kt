/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.serviceentitlement

import android.Manifest
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.internal.ConnectionInfo
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.internal.IGmsCallbacks
import com.google.android.gms.common.internal.IGmsServiceBroker
import com.google.android.gms.serviceentitlement.AuthenticationRequest
import com.google.android.gms.serviceentitlement.AuthenticationResult
import com.google.android.gms.serviceentitlement.GmsTs43CarrierConfig
import com.google.android.gms.serviceentitlement.GmsTs43Operator
import com.google.android.gms.serviceentitlement.GmsTs43ServiceEntitlementRequest
import com.google.android.gms.serviceentitlement.TempTokenBundle
import com.google.android.gms.serviceentitlement.internal.IAuthenticationResult
import com.google.android.gms.serviceentitlement.internal.IServiceEntitlement
import com.google.android.gms.serviceentitlement.internal.ITempTokenResult
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder
import org.robolectric.shadows.ShadowSubscriptionManager.SubscriptionInfoBuilder
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class ServiceEntitlementServiceTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private var controller: ServiceController<ServiceEntitlementService>? = null
    private var server: LocalHttpServer? = null

    private val request = GmsTs43ServiceEntitlementRequest(0, "12.0", "", "", "353627080000017", "Google", "Pixel 8a", "16",
        "messages-ts43-app-name", "ap2014", "", "application/json", "", "6D38")
    private val operator = GmsTs43Operator("AcquireTemporaryToken", -1, listOf("GetSubscriberInfo"), "", "", "", "", "", "", "", "",
        "8901260123456789012", "", "", emptyList(), "", "", "", "", "", "", "", "")
    private val temporaryTokenBody = """{"ap2014":{"TemporaryToken":"temp-token-1"}}"""

    @After
    fun tearDown() {
        controller?.destroy()
        server?.close()
        ShadowBinder.reset()
    }

    private class Connection(val status: Int, val binder: IBinder?, val info: ConnectionInfo?)

    private fun connect(packageName: String = context.packageName): Connection {
        val controller = Robolectric.buildService(ServiceEntitlementService::class.java).create().also { this.controller = it }
        val broker = IGmsServiceBroker.Stub.asInterface(controller.get().onBind(Intent(ACTION)))
        val result = AtomicReference<Connection>()
        broker.getService(object : IGmsCallbacks.Stub() {
            override fun onPostInitComplete(status: Int, binder: IBinder?, params: Bundle?) = result.set(Connection(status, binder, null))
            override fun onAccountValidationComplete(status: Int, params: Bundle?) = fail("Unexpected account validation")
            override fun onPostInitCompleteWithConnectionInfo(status: Int, binder: IBinder?, info: ConnectionInfo?) =
                result.set(Connection(status, binder, info))
        }, GetServiceRequest(359).apply { this.packageName = packageName })
        return requireNotNull(result.get()) { "No connection callback" }
    }

    private fun service(packageName: String = context.packageName) = IServiceEntitlement.Stub.asInterface(connect(packageName).binder)

    private fun temporaryToken(call: (ITempTokenResult) -> Unit): Pair<Status, TempTokenBundle> {
        val done = CountDownLatch(1)
        val result = AtomicReference<Pair<Status, TempTokenBundle>>()
        call(object : ITempTokenResult.Stub() {
            override fun onResult(status: Status, bundle: TempTokenBundle) {
                result.set(status to bundle)
                done.countDown()
            }
        })
        assertTrue("no result", done.await(20, TimeUnit.SECONDS))
        return result.get()
    }

    private fun activeSubscription(id: Int = 1) {
        shadowOf(context.getSystemService(SubscriptionManager::class.java))
            .setActiveSubscriptionInfos(SubscriptionInfoBuilder.newBuilder().setId(id).buildSubscriptionInfo())
    }

    private fun installCaller(packageName: String, uid: Int) {
        shadowOf(context.packageManager).installPackage(PackageInfo().apply {
            this.packageName = packageName
            applicationInfo = ApplicationInfo().apply { this.packageName = packageName; this.uid = uid }
            signatures = arrayOf(Signature(ByteArray(32) { (it + 7).toByte() }))
        })
        ShadowBinder.setCallingUid(uid)
    }

    private fun config(url: String = "https://ts43.example.test/ts43") = GmsTs43CarrierConfig(url, "", false, 5, "", null)

    @Test
    fun `the service advertises the features Google Messages requires`() {
        val connection = connect()
        assertEquals(ConnectionResult.SUCCESS, connection.status)
        assertEquals(DESCRIPTOR, connection.binder!!.interfaceDescriptor)
        assertEquals(
            mapOf("dynamic_carrier_id" to 1L, "service_entitlement" to 1L, "service_entitlement_1p_api" to 1L),
            connection.info!!.features.associate { it.name to it.version }
        )
    }

    @Test
    fun `dynamic carrier IDs are unknown and need READ_PHONE_STATE`() {
        shadowOf(context).grantPermissions(Manifest.permission.READ_PHONE_STATE)
        val service = service()
        assertEquals(-1, service.getDynamicSimCarrierId(1))
        assertNull(service.getDynamicSimCarrierIdName(1))
        assertEquals(-1, service.getDynamicSimSpecificCarrierId(1))
        assertNull(service.getDynamicSimSpecificCarrierIdName(1))
        assertEquals(-1, service.getDynamicCarrierIdFromMccMnc(1))
        shadowOf(context).denyPermissions(Manifest.permission.READ_PHONE_STATE)
        assertThrows(SecurityException::class.java) { service.getDynamicSimCarrierId(1) }
    }

    @Test
    fun `Play services' own authentication calls are refused like for an unlisted app`() {
        val service = service()
        val result = AtomicReference<Pair<Status, AuthenticationResult>>()
        val callback = object : IAuthenticationResult.Stub() {
            override fun onResult(status: Status, result2: AuthenticationResult) = result.set(status to result2)
        }
        service.requestEapAkaAuthentication(AuthenticationRequest(1, "1", 0, "https://es.example.test", "12.0", "ap2004", ""), callback)
        assertEquals(51501, result.get().first.statusCode)
        assertEquals(51501, result.get().second.exception.errorCode)
        assertNull(result.get().second.token)

        val (status, bundle) = temporaryToken { service.requestTempTokenForGetPhoneNumber(false, "", 1, it) }
        assertEquals(51509, status.statusCode)
        assertEquals("", bundle.rawResponse)
        assertEquals(-1L, bundle.authenticationMillis)
    }

    @Test
    fun `transaction 7 takes Google Messages' arguments in order`() {
        val binder = connect().binder!!
        val done = CountDownLatch(1)
        val status = AtomicReference<Status>()
        val callback = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                data.enforceInterface("com.google.android.gms.serviceentitlement.internal.ITempTokenResult")
                assertEquals(1, code)
                assertEquals(IBinder.FLAG_ONEWAY, flags)
                assertEquals(1, data.readInt())
                status.set(Status.CREATOR.createFromParcel(data))
                assertEquals(1, data.readInt())
                assertNotNull(TempTokenBundle.CREATOR.createFromParcel(data).exception)
                done.countDown()
                return true
            }
        }
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESCRIPTOR)
            data.writeInt(1)
            for (value in listOf(request, operator, config())) {
                data.writeInt(1)
                value.writeToParcel(data, 0)
            }
            data.writeInt(16)
            data.writeStrongBinder(callback)
            assertTrue(binder.transact(7, data, reply, 0))
            reply.readException()
        } finally {
            data.recycle()
            reply.recycle()
        }
        assertTrue(done.await(20, TimeUnit.SECONDS))
        assertEquals(51510, status.get().statusCode)
    }

    @Test
    fun `apps other than Google-signed Messages and microG get service not available`() {
        installCaller("com.google.android.apps.messaging", 10123)
        val (status, bundle) = temporaryToken {
            service("com.google.android.apps.messaging").requestRawResponseForGetPhoneNumberWithJustification(1, request, operator, config(), 1, it)
        }
        assertEquals(51503, status.statusCode)
        assertEquals(TemporaryTokenFlow.STAGE_NONE, bundle.exception.stage)
        assertEquals(-1, bundle.exception.httpStatusCode)
    }

    @Test
    fun `an inactive subscription is refused`() {
        val (status, _) = temporaryToken { service().requestRawResponseForGetPhoneNumberWithJustification(7, request, operator, config(), 1, it) }
        assertEquals(51511, status.statusCode)
    }

    @Test
    fun `without READ_PRIVILEGED_PHONE_STATE the request fails before the network`() {
        activeSubscription()
        val (status, bundle) = temporaryToken { service().requestRawResponseForGetPhoneNumber(1, request, operator, config(), it) }
        assertEquals(51503, status.statusCode)
        assertTrue(bundle.exception.message.contains("READ_PRIVILEGED_PHONE_STATE"))
        assertEquals("", bundle.rawResponse)
    }

    @Test
    fun `the temporary token is acquired from the carrier's entitlement server`() {
        shadowOf(context).grantPermissions("android.permission.READ_PRIVILEGED_PHONE_STATE")
        activeSubscription()
        val telephony = context.getSystemService(TelephonyManager::class.java)
        shadowOf(telephony).apply {
            setReadPhoneStatePermission(true)
            setSubscriberId(AkaVectors.IMSI)
            setSimOperator(AkaVectors.SIM_OPERATOR)
            setIccAuthentication(AkaVectors.ICC_SUCCESS)
            setTelephonyManagerForSubscriptionId(1, telephony)
        }
        val seen = CopyOnWriteArrayList<String>()
        server = LocalHttpServer { req ->
            val query = URI(req.target).rawQuery.orEmpty()
            val extraHeaders = mutableListOf<Pair<String, String>>()
            val (code, type, text) = when {
                req.method == "GET" && query.startsWith("EAP_ID=") -> {
                    extraHeaders += "Set-Cookie" to "JSESSIONID=s1; Path=/"
                    Triple(200, CONTENT_TYPE_EAP_RELAY_JSON, """{"eap-relay-packet":"${AkaVectors.CHALLENGE}"}""")
                }
                req.method == "POST" && AkaVectors.RESPONSE in req.body && req.headers["cookie"] == listOf("JSESSIONID=s1") ->
                    Triple(200, CONTENT_TYPE_XML_CONNECTIVITY, xmlConfiguration("auth-token-1").body)
                req.method == "GET" && "token=auth-token-1" in query && "operation=AcquireTemporaryToken" in query ->
                    Triple(200, CONTENT_TYPE_JSON, temporaryTokenBody)
                else -> Triple(400, "text/plain", "unexpected")
            }
            seen += "${req.method} $code"
            LocalHttpResponse(code, type, text.toByteArray(), extraHeaders)
        }
        val url = "http://127.0.0.1:${server!!.port}/ts43"

        val (status, bundle) = temporaryToken { service().requestRawResponseForGetPhoneNumberWithJustification(1, request, operator, config(url), 1, it) }

        assertEquals(listOf("GET 200", "POST 200", "GET 200"), seen.toList())
        assertEquals(0, status.statusCode)
        assertNull(bundle.exception)
        assertEquals(temporaryTokenBody, bundle.rawResponse)
        assertTrue(bundle.authenticationMillis >= 0)
        assertTrue(bundle.temporaryTokenMillis >= 0)
    }

    private data class LocalHttpRequest(val method: String, val target: String, val headers: Map<String, List<String>>, val body: String)
    private data class LocalHttpResponse(val code: Int, val contentType: String, val body: ByteArray, val headers: List<Pair<String, String>> = emptyList())

    private class LocalHttpServer(private val handler: (LocalHttpRequest) -> LocalHttpResponse) : AutoCloseable {
        private val socket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = socket.localPort
        private val thread = Thread {
            while (!socket.isClosed) {
                val client = try { socket.accept() } catch (_: SocketException) { break }
                client.use { s ->
                    val input = BufferedInputStream(s.getInputStream())
                    val requestLine = readLine(input) ?: return@use
                    val parts = requestLine.split(" ")
                    val method = parts.getOrElse(0) { "" }
                    val target = parts.getOrElse(1) { "/" }
                    val headers = linkedMapOf<String, MutableList<String>>()
                    while (true) {
                        val line = readLine(input) ?: break
                        if (line.isEmpty()) break
                        val colon = line.indexOf(':')
                        if (colon > 0) {
                            headers.getOrPut(line.substring(0, colon).trim().lowercase()) { mutableListOf() }
                                .add(line.substring(colon + 1).trim())
                        }
                    }
                    val contentLength = headers["content-length"]?.firstOrNull()?.toIntOrNull() ?: 0
                    val bodyBytes = ByteArray(contentLength)
                    var read = 0
                    while (read < contentLength) {
                        val n = input.read(bodyBytes, read, contentLength - read)
                        if (n <= 0) break
                        read += n
                    }
                    val resp = handler(LocalHttpRequest(method, target, headers, String(bodyBytes, 0, read, Charsets.UTF_8)))
                    val out = s.getOutputStream()
                    val head = buildString {
                        append("HTTP/1.1 ${resp.code} OK\r\n")
                        append("Content-Type: ${resp.contentType}\r\n")
                        append("Content-Length: ${resp.body.size}\r\n")
                        append("Connection: close\r\n")
                        for ((k, v) in resp.headers) append("$k: $v\r\n")
                        append("\r\n")
                    }
                    out.write(head.toByteArray(Charsets.ISO_8859_1))
                    out.write(resp.body)
                    out.flush()
                }
            }
        }.apply { isDaemon = true; start() }

        private fun readLine(input: BufferedInputStream): String? {
            val buf = ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b == -1) return if (buf.size() == 0) null else buf.toString(Charsets.ISO_8859_1.name())
                if (b == '\n'.code) break
                if (b != '\r'.code) buf.write(b)
            }
            return buf.toString(Charsets.ISO_8859_1.name())
        }

        override fun close() {
            socket.close()
            thread.join(1000)
        }
    }

    companion object {
        private const val ACTION = "com.google.android.gms.serviceentitlement.service.ServiceEntitlementChimeraService.START"
        private const val DESCRIPTOR = "com.google.android.gms.serviceentitlement.internal.IServiceEntitlement"
    }
}
