/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package com.google.android.gms.ads.adshield

import android.net.Uri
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
import java.util.concurrent.Executor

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
            assertNull(rewrite("mailto:test@example.org"))
        }
    }

    @Test fun unifiedClientsKeepTheirOwnSignalEngine() {
        val creator = AdShieldCreatorImpl()
        assertNull(creator.call(3, {
            writeStrongBinder(ForeignWrapper(context))
            writeStrongBinder(ForeignWrapper(Executor { it.run() }))
            writeByteArray(byteArrayOf())
        }) { readStrongBinder() })
    }
}
