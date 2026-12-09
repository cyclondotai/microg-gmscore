/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package com.google.android.finsky.securedatatransfer

import android.content.Context
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.common.PackageUtils
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.util.Collections
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Parcels written as Pairip's `KeyImportActiveClient.populateInputData` writes them (Fever 5.262.0, 7-Eleven 4.2610.0). */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class AntiTamperKeyTransferProtocolTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(SupervisorJob())
    private val fetchScope = CoroutineScope(SupervisorJob())
    private val vmKey = ByteArray(32).also(SecureRandom()::nextBytes)
    private val callerKey = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val keyRequests = Collections.synchronizedList(mutableListOf<Pair<String, Int>>())

    @After
    fun tearDown() {
        scope.cancel()
        fetchScope.cancel()
    }

    private fun protocol(
        timeoutMs: Long = 5_000,
        checkCallingPackage: (String?) -> String? = { it },
        rawKey: suspend (String, Int) -> AntiTamperKey? = { _, _ -> AntiTamperKey(vmKey, wrapped = true) },
    ) = AntiTamperKeyTransferProtocol(
        deliveryScope = scope,
        fetchScope = fetchScope,
        checkCallingPackage = checkCallingPackage,
        rawKey = { packageName, versionCode ->
            keyRequests += packageName to versionCode
            rawKey(packageName, versionCode)
        },
        timeoutMs = timeoutMs,
    )

    @Test
    fun reportsItsDescriptor() {
        val protocol = protocol()
        assertEquals(AntiTamperKeyTransferProtocol.DESCRIPTOR, protocol.interfaceDescriptor)
        val reply = Parcel.obtain()
        assertTrue(protocol.transact(IBinder.INTERFACE_TRANSACTION, Parcel.obtain(), reply, 0))
        reply.setDataPosition(0)
        assertEquals("com.android.vending.securedatatransfer.IAntiTamperKeyTransferService", reply.readString())
    }

    @Test
    fun wrappedRequestWithTrailingIntGetsAKeyWrappedForTheCaller() {
        val listener = Listener()
        assertTrue(transact(protocol(), 1, wrappingKey = callerKey.public.encoded, listener = listener, trailing = 0))
        val result = listener.single()
        assertEquals(setOf("WRAPPED_KEY"), result.keySet())
        assertArrayEquals(vmKey, unwrapSecureKeyWrapper(result.getByteArray("WRAPPED_KEY")!!, callerKey.private))
        assertEquals(listOf(PACKAGE to VERSION), keyRequests)
    }

    @Test
    fun unwrappedRequestWithTrailingIntGetsTheRawKey() {
        val listener = Listener()
        assertTrue(transact(protocol(), 2, listener = listener, trailing = 1))
        val result = listener.single()
        assertEquals(setOf("UNWRAPPED_KEY"), result.keySet())
        assertArrayEquals(vmKey, result.getByteArray("UNWRAPPED_KEY"))
    }

    @Test
    fun extraTrailingArgumentsAreTolerated() {
        val listener = Listener()
        assertTrue(transact(protocol(), 2, listener = listener, trailing = 1, extra = true))
        assertArrayEquals(vmKey, listener.single().getByteArray("UNWRAPPED_KEY"))
    }

    @Test
    fun wrappedRequestWithoutAUsableWrappingKeyGetsTheRawKey() {
        for (wrappingKey in listOf(null, ByteArray(0), byteArrayOf(1, 2, 3))) {
            val listener = Listener()
            assertTrue(transact(protocol(), 1, wrappingKey = wrappingKey, listener = listener, trailing = 0))
            assertArrayEquals(vmKey, listener.single().getByteArray("UNWRAPPED_KEY"))
        }
    }

    @Test
    fun wrappedRequestGetsUnwrappedKeyWhenProtectionKeyCameBackUnwrapped() {
        val listener = Listener()
        val proto = protocol(rawKey = { _, _ -> AntiTamperKey(vmKey, wrapped = false) })
        assertTrue(transact(proto, 1, wrappingKey = callerKey.public.encoded, listener = listener, trailing = 0))
        val result = listener.single()
        assertEquals(setOf("UNWRAPPED_KEY"), result.keySet())
        assertArrayEquals(vmKey, result.getByteArray("UNWRAPPED_KEY"))
    }

    @Test
    fun refusesAPackageOfAnotherUid() {
        // The real check: Robolectric's caller is this test app, not the package it claims.
        val protocol = protocol(checkCallingPackage = { PackageUtils.getAndCheckCallingPackage(context, it) })
        val listener = Listener()
        assertTrue(transact(protocol, 2, listener = listener, trailing = 1))
        assertTrue(listener.single().isEmpty)
        assertTrue(keyRequests.isEmpty())

        val own = Listener()
        assertTrue(transact(protocol, 2, packageName = context.packageName, listener = own, trailing = 1))
        assertArrayEquals(vmKey, own.single().getByteArray("UNWRAPPED_KEY"))
    }

    @Test
    fun refusedOrFailedRequestsAnswerAnEmptyBundleOnce() {
        val cases = listOf<suspend (String, Int) -> AntiTamperKey?>(
            { _, _ -> null },
            { _, _ -> throw IOException("offline") },
            { _, _ -> throw IllegalStateException("bad answer") },
        )
        for (rawKey in cases) {
            val listener = Listener()
            assertTrue(transact(protocol(rawKey = rawKey), 1, wrappingKey = callerKey.public.encoded, listener = listener, trailing = 0))
            assertTrue(listener.single().isEmpty)
        }
    }

    @Test
    fun timeoutAnswersAnEmptyBundleOnceAndFetchSurvivesServiceShutdown() {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val completed = kotlinx.coroutines.CompletableDeferred<Boolean>()
        val listener = Listener()
        val proto = protocol(
            timeoutMs = 150,
            rawKey = { _, _ ->
                gate.await()
                completed.complete(true)
                AntiTamperKey(vmKey, wrapped = true)
            },
        )
        assertTrue(transact(proto, 2, listener = listener, trailing = 1))
        assertTrue(listener.single(extraWaitMs = 300).isEmpty)
        // Closing the app drops the binding and cancels deliveryScope, while fetchScope keeps the fetch alive.
        scope.cancel()
        gate.complete(Unit)
        assertTrue(kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeout(5_000) { completed.await() } })
    }

    @Test
    fun cancelledServiceStillAnswersOnce() {
        val listener = Listener()
        assertTrue(transact(protocol(timeoutMs = 60_000, rawKey = { _, _ -> awaitCancellation() }), 2, listener = listener, trailing = 1))
        while (keyRequests.isEmpty()) Thread.sleep(5)
        scope.cancel()
        assertTrue(listener.single().isEmpty)
    }

    @Test
    fun malformedRequestsAreRejectedWithoutACallback() {
        val listener = Listener()
        assertFalse(transact(protocol(), 2, listener = listener, trailing = 1, descriptor = "IKeyImportService"))
        assertFalse(transact(protocol(), 2, listener = null, trailing = 1))
        assertNull(listener.results.poll(300, TimeUnit.MILLISECONDS))
        assertFalse(protocol().transact(99, Parcel.obtain(), Parcel.obtain(), 0))
    }

    private fun transact(
        protocol: AntiTamperKeyTransferProtocol,
        code: Int,
        packageName: String = PACKAGE,
        wrappingKey: ByteArray? = null,
        listener: IBinder?,
        trailing: Int,
        extra: Boolean = false,
        descriptor: String = protocol.interfaceDescriptor!!,
    ): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(descriptor)
            data.writeString(packageName)
            data.writeInt(VERSION)
            if (code == AntiTamperKeyTransferProtocol.GET_WRAPPED_KEY) data.writeByteArray(wrappingKey)
            data.writeStrongBinder(listener)
            data.writeInt(trailing)
            if (extra) data.writeString("future argument")
            return protocol.transact(code, data, reply, 0)
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    /** `IAntiTamperKeyTransferResultListener` as Pairip implements it, checking the wire format of each call. */
    private class Listener : Binder() {
        val results = LinkedBlockingQueue<Bundle>()

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            assertEquals(AntiTamperKeyTransferProtocol.ON_COMPLETED, code)
            assertEquals(1, code)
            assertEquals(IBinder.FLAG_ONEWAY, flags and IBinder.FLAG_ONEWAY)
            assertNull(reply)
            data.enforceInterface("com.android.vending.securedatatransfer.IAntiTamperKeyTransferResultListener")
            assertEquals("typed Bundle presence flag", 1, data.readInt())
            val bundle = Bundle.CREATOR.createFromParcel(data)
            bundle.classLoader = javaClass.classLoader
            bundle.keySet() // unparcel while the Parcel is alive
            results += bundle
            return true
        }

        fun single(extraWaitMs: Long = 300): Bundle {
            val first = results.poll(10, TimeUnit.SECONDS)
            assertNotNull("no onCompleted", first)
            assertNull("onCompleted more than once", results.poll(extraWaitMs, TimeUnit.MILLISECONDS))
            return first!!
        }
    }

    private companion object {
        const val PACKAGE = "com.feverup.fever"
        const val VERSION = 1477
    }
}
