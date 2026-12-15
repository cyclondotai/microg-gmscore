/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package com.google.android.gms.ads.adshield

import android.net.Uri
import android.os.BadParcelableException
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.view.MotionEvent
import com.google.android.gms.dynamic.ObjectWrapper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class AdShieldContractTest {
    private val context = RuntimeEnvironment.getApplication()

    // The caller's ObjectWrapper lives in a different class loader from the creator.
    private class ForeignWrapper(private val value: Any?) : Binder()

    private fun <T> IBinder.call(
        code: Int,
        args: Parcel.() -> Unit = {},
        result: Parcel.() -> T
    ): T {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(interfaceDescriptor!!)
            data.args()
            assertTrue("transaction $code", transact(code, data, reply, 0))
            reply.readException()
            return reply.result().also { assertEquals(0, reply.dataAvail()) }
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun create(name: String, code: Int): IBinder {
        val creator = javaClass.classLoader!!.loadClass("com.google.android.gms.ads.adshield.$name")
            .getConstructor().newInstance() as IBinder
        assertEquals("com.google.android.gms.ads.adshield.internal.IAdShieldCreator", creator.interfaceDescriptor)
        return creator.call(code, {
            writeString("h.3.2.2/n.android.3.2.2")
            writeStrongBinder(ForeignWrapper(context))
        }) { readStrongBinder()!! }.also {
            assertEquals("com.google.android.gms.ads.adshield.internal.IAdShieldClient", it.interfaceDescriptor)
        }
    }

    private fun IBinder.matches(code: Int, uri: String) = call(code, {
        writeStrongBinder(ObjectWrapper.wrap(Uri.parse(uri)))
    }) { readInt() != 0 }

    @Test fun unknownCollectorIsNeverPublishedAndFallsBackWithoutDisk() {
        for (size in listOf(17, 10934)) {
            var attempts = 0
            lateinit var original: File
            val retained = CollectorContext.initialize(context) { scoped ->
                attempts++
                if (attempts == 1) {
                    original = File(scoped.cacheDir, "1658186039475.jar")
                    original.writeBytes(ByteArray(size))
                    val failure = assertThrows(SecurityException::class.java) { scoped.classLoader }
                    assertTrue(original.canWrite())
                    assertFalse(File(original.parent, "verified.jar").exists())
                    // The real SDK constructor is invoked through reflection.
                    throw InvocationTargetException(failure)
                }
                assertNull(scoped.cacheDir)
                assertNull(scoped.getDir("dex", 0))
                scoped
            }
            assertEquals(2, attempts)
            assertFalse(original.parentFile!!.exists())
            assertSame(context, retained.applicationContext)
            assertEquals(context.cacheDir, retained.cacheDir)
        }
    }

    @Test fun collectorCacheIsPrivateToItsConstructorAndCleanedOnFailure() {
        val worker = Executors.newSingleThreadExecutor()
        lateinit var scratch: File
        var attempts = 0
        try {
            assertThrows(InvocationTargetException::class.java) {
                CollectorContext.initialize(context) { scoped ->
                    attempts++
                    scratch = scoped.cacheDir
                    assertEquals(context.cacheDir, scratch.parentFile)
                    assertEquals(scratch, scoped.cacheDir)
                    assertSame(scoped, scoped.applicationContext)
                    assertEquals(context.cacheDir, worker.submit<File> { scoped.cacheDir }.get(5, TimeUnit.SECONDS))
                    File(scratch, "temporary.tmp").writeText("fixture")
                    throw InvocationTargetException(IllegalStateException("unrelated SDK error"))
                }
            }
            assertEquals(1, attempts)
            assertFalse(scratch.exists())
        } finally {
            worker.shutdownNow()
        }
    }

    @Test fun bothCreatorNamesSupportLegacyClients() {
        for (name in listOf("AdShieldCreatorImpl", "ChimeraAdShieldCreatorImpl")) {
            for (code in 1..2) {
                val client = create(name, code)
                assertEquals("ms", client.call(1) { readString() })
                assertTrue(client.matches(3, "https://googleads.g.doubleclick.net/pagead/ads?test=1"))
                assertFalse(client.matches(3, "https://googleads.g.doubleclick.net/pagead/other"))
                assertTrue(client.matches(4, "https://www.googleadservices.com/aclk"))
                assertFalse(client.matches(4, "https://www.googleadservices.com.example.org/aclk"))
            }
        }
    }

    @Test fun nullVersionIsAcceptedAndMalformedSettersDoNotChangeState() {
        val creator = AdShieldCreatorImpl()
        val client = creator.call(2, {
            writeString(null)
            writeStrongBinder(ForeignWrapper(context))
        }) { readStrongBinder()!! }
        assertThrows(BadParcelableException::class.java) {
            client.call(5, { writeString(".invalid"); writeInt(99) }) {}
        }
        assertTrue(client.matches(4, "https://ads.doubleclick.net/"))
        assertEquals("ms", client.call(1, { writeInt(99) }) { readString() })
    }

    @Test fun onlyTransactionsWithArgumentsRejectTrailingBytes() {
        val creator = AdShieldCreatorImpl()
        val wrapped = ForeignWrapper(context)
        for (code in 1..3) {
            assertThrows("creator $code", BadParcelableException::class.java) {
                creator.call(code, {
                    if (code == 3) {
                        writeStrongBinder(wrapped)
                        writeStrongBinder(ForeignWrapper(Executor { it.run() }))
                        writeByteArray(byteArrayOf())
                    } else {
                        writeString("version")
                        writeStrongBinder(wrapped)
                    }
                    writeInt(99)
                }) {}
            }
        }
        val client = create("AdShieldCreatorImpl", 2)
        for (code in (2..15) + 17) {
            assertThrows("client $code", BadParcelableException::class.java) {
                client.call(code, {
                    when (code) {
                        2 -> { writeString("host"); writeString("/path") }
                        5 -> writeString(".example.org")
                        6, 10 -> repeat(2) { writeStrongBinder(wrapped) }
                        8 -> { writeStrongBinder(wrapped); writeString("key") }
                        11 -> { writeString("id"); writeInt(0) }
                        12 -> { writeStrongBinder(wrapped); writeByteArray(byteArrayOf(1)) }
                        14 -> repeat(3) { writeStrongBinder(wrapped) }
                        17 -> repeat(4) { writeStrongBinder(wrapped) }
                        else -> writeStrongBinder(wrapped)
                    }
                    writeInt(99)
                }) {}
            }
        }
        for (code in 18..20) {
            assertEquals(if (code == 20) -1 else 0, client.call(code, { writeInt(99) }) { readInt() })
        }
    }

    @Test fun reservedAndUnknownTransactionsAreUnhandled() {
        val client = create("AdShieldCreatorImpl", 2)
        for (code in listOf(16, 21, 99)) {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(client.interfaceDescriptor!!)
                assertFalse(client.transact(code, data, reply, 0))
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }

    @Test fun clientConfigurationIsIndependent() {
        val first = create("AdShieldCreatorImpl", 2)
        val second = create("AdShieldCreatorImpl", 2)
        first.call(2, { writeString("example.org"); writeString("/ads") }) {}
        first.call(5, { writeString(".example.com,.example.org") }) {}
        assertTrue(first.matches(3, "https://example.org/ads"))
        assertFalse(second.matches(3, "https://example.org/ads"))
        assertTrue(first.matches(4, "https://ads.example.org/"))
        assertFalse(second.matches(4, "https://ads.example.org/"))
    }

    @Test fun nullEndpointDisablesMatchingAndMalformedUrisDoNotMatch() {
        val client = create("AdShieldCreatorImpl", 1)
        val url = "https://googleads.g.doubleclick.net/pagead/ads"
        assertTrue(client.matches(3, url))
        client.call(2, { writeString(null); writeString("/pagead/ads") }) {}
        assertFalse(client.matches(3, url))
        for (code in listOf(3, 4)) {
            assertFalse(client.call(code, { writeStrongBinder(ForeignWrapper(null)) }) { readInt() != 0 })
            assertFalse(client.call(code, { writeStrongBinder(ForeignWrapper("not a URI")) }) { readInt() != 0 })
        }
    }

    @Test fun emptyDomainEntriesFollowJavaSplit() {
        val client = create("AdShieldCreatorImpl", 1)
        for ((domains, expected) in listOf("" to true, ",x" to true, "a,,b" to true, "a," to false, "," to false)) {
            client.call(5, { writeString(domains) }) {}
            assertEquals(domains, expected, client.matches(4, "https://foo.org/"))
        }
    }

    @Test fun legacySignalCallsUseTheUnavailableState() {
        val client = create("AdShieldCreatorImpl", 2)
        val wrapped = ForeignWrapper(context)
        for (code in listOf(7, 8, 12, 13, 14, 17)) {
            val result = client.call(code, {
                writeStrongBinder(wrapped)
                when (code) {
                    8 -> writeString("")
                    12 -> writeByteArray(null)
                    14, 17 -> {
                        if (code == 17) writeStrongBinder(ForeignWrapper(""))
                        writeStrongBinder(ForeignWrapper(null))
                        writeStrongBinder(ForeignWrapper(null))
                    }
                }
            }) { readString() }
            assertEquals("transaction $code", "", result)
        }
        val event = MotionEvent.obtain(1L, 2L, MotionEvent.ACTION_DOWN, 3f, 4f, 0)
        try {
            client.call(9, { writeStrongBinder(ForeignWrapper(event)) }) {}
        } finally {
            event.recycle()
        }
        client.call(15, { writeStrongBinder(ForeignWrapper(null)) }) {}
        assertEquals(0, client.call(11, { writeString("test"); writeInt(1) }) { readInt() })
        assertEquals(0, client.call(18) { readInt() })
        assertEquals(0, client.call(19) { readInt() })
        assertEquals(-1, client.call(20) { readInt() })
    }

    @Test fun redirectsStayIntactAndDuplicateSignalsAreRejected() {
        val client = create("AdShieldCreatorImpl", 2)
        for (code in listOf(6, 10)) {
            fun rewrite(uri: String): IBinder? {
                val wrapper = ForeignWrapper(Uri.parse(uri))
                return client.call(code, {
                    writeStrongBinder(wrapper)
                    writeStrongBinder(ForeignWrapper(context))
                }) { readStrongBinder() }.also { if (it != null) assertSame(wrapper, it) }
            }
            assertNotNull(rewrite("https://example.org/aclk?adurl=https%3A%2F%2Fexample.com%2F%3Fq%3D1"))
            assertNotNull(rewrite("https://ad.doubleclick.net/ad;adurl=example.com"))
            assertNull(rewrite("https://example.org/aclk?ms=already-set"))
            assertNull(rewrite("https://ad.doubleclick.net/ad;dc_ms=already-set;adurl=example.com"))
            assertNull(rewrite("https://ad.doubleclick.net/a?ms=prev"))
            assertNotNull(rewrite("https://ad.doubleclick.net/a?dc_ms=prev"))
            assertNull(rewrite("mailto:test@example.org"))
        }
    }

    @Test fun unidentifiedUnifiedClientsKeepTheirOwnSignalEngine() {
        val creator = AdShieldCreatorImpl()
        assertNull(creator.call(3, {
            writeStrongBinder(ForeignWrapper(context))
            writeStrongBinder(ForeignWrapper(Executor { it.run() }))
            writeByteArray(byteArrayOf())
        }) { readStrongBinder() })
    }
}
