/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package com.google.android.gms.ads.adshield

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.net.Uri
import android.os.Bundle
import android.os.IInterface
import android.view.MotionEvent
import android.view.View
import com.google.android.gms.ads.adshield.internal.IAdShieldClient
import com.google.android.gms.dynamic.ObjectWrapper
import dalvik.system.BaseDexClassLoader
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.Resetter
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.net.URLClassLoader
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private const val GMS = "com.google.android.gms"
private const val CREATOR = "$GMS.ads.adshield.AdShieldCreatorImpl"
private const val PAL = "$GMS.internal.pal"

// Inspect the JAR before the SDK removes it in its finally block.
@Implements(BaseDexClassLoader::class)
class PalDexShadow {
    @Implementation
    @Suppress("UNUSED_PARAMETER")
    protected fun __constructor__(
        dexPath: String?, librarySearchPath: String?, parent: ClassLoader?,
        sharedLibraryLoaders: Array<ClassLoader>?, sharedLibraryLoadersAfter: Array<ClassLoader>?, isTrusted: Boolean
    ) {
        attempted = true
        val jar = File(checkNotNull(dexPath))
        if (jar.isFile && jar.canWrite()) throw SecurityException("Writable dex file: ${jar.name}")
    }

    companion object {
        @Volatile var attempted = false
        @JvmStatic @Resetter fun reset() { attempted = false }
    }
}

/** Run the PAL 20.0.1 binary shipped by Pandora 2611.1 in its own application class loader. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [PalDexShadow::class])
class PalClientTest {
    private val app = RuntimeEnvironment.getApplication()
    private val sandbox = javaClass.classLoader!!

    @Suppress("DEPRECATION")
    private fun installPackages() {
        val pm = shadowOf(app.packageManager)
        val cert = File(checkNotNull(System.getProperty("pal.signatureFile"))).readText()
            .substringAfter("name=\"fake_signature\">").substringBefore("</string>").trim()
        val publisher = app.packageManager.getPackageInfo(app.packageName, 0)
        publisher.applicationInfo!!.metaData = Bundle().apply { putInt("$GMS.version", 12451000) }
        pm.installPackage(publisher)
        for (pkg in listOf(GMS, "com.android.vending")) {
            pm.installPackage(PackageInfo().apply {
                packageName = pkg
                longVersionCode = 264531000
                signatures = arrayOf(Signature(cert))
                applicationInfo = ApplicationInfo().apply {
                    packageName = pkg
                    flags = ApplicationInfo.FLAG_SYSTEM
                    enabled = true
                }
            })
        }
    }

    private fun exercise(present: Boolean, compatible: Boolean = true) {
        installPackages()
        var lookedUp = false
        var requestedCollector = false
        val remoteLoader = object : ClassLoader(sandbox) {
            override fun loadClass(name: String): Class<*> {
                if (name == CREATOR) {
                    lookedUp = true
                    if (!present) throw ClassNotFoundException(name)
                }
                return super.loadClass(name)
            }
        }
        val remote = object : ContextWrapper(app) {
            override fun getClassLoader() = remoteLoader
            override fun getPackageName() = GMS
        }
        val jars = checkNotNull(System.getProperty("pal.jars")).split(File.pathSeparator).map { File(it).toURI().toURL() }
        val publisher = object : URLClassLoader(jars.toTypedArray(), sandbox) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                if (!name.startsWith("$GMS.")) return super.loadClass(name, resolve)
                if (name == "$PAL.zzfn") requestedCollector = true
                return findLoadedClass(name) ?: findClass(name)
            }

            override fun getResourceAsStream(name: String) =
                if (!compatible && name == "play-services-pal.properties")
                    "play-services-pal_client=99.0.0".byteInputStream()
                else super.getResourceAsStream(name)
        }
        publisher.use {
            val context = object : ContextWrapper(app) {
                override fun getClassLoader() = publisher
                override fun getApplicationContext() = this
                override fun createPackageContext(name: String, flags: Int) =
                    if (name == GMS) remote else super.createPackageContext(name, flags)
            }
            val type = publisher.loadClass("$PAL.zzfm")
            val constructor = type.getConstructor(String::class.java, Context::class.java, Boolean::class.javaPrimitiveType)
            fun create() = constructor.newInstance("h.3.2.2/n.android.3.2.2", context, false)
            val worker = Executors.newSingleThreadExecutor()
            try {
                worker.submit {
                    if (!present) {
                        val error = assertThrows(InvocationTargetException::class.java) { create() }
                        assertTrue(error.cause is SecurityException)
                        assertEquals("Writable dex file: 1658186039475.jar", error.cause?.message)
                        assertTrue(PalDexShadow.attempted)
                        return@submit
                    }

                    val client = create()
                    val proxy = type.superclass.getDeclaredField("zza").apply { isAccessible = true }.get(client) as IInterface
                    assertEquals("$PAL.zzfp", proxy.javaClass.name)
                    val binder = proxy.asBinder()
                    assertTrue(binder is AdShieldClient)
                    val service = IAdShieldClient.Stub.asInterface(binder)
                    val signal = type.getMethod("zzb", Context::class.java, ByteArray::class.java).invoke(client, context, null)
                    assertEquals(compatible, service.isReady)
                    assertEquals(compatible, requestedCollector)
                    assertFalse(PalDexShadow.attempted)
                    if (!compatible) {
                        assertEquals("", signal)
                        return@submit
                    }

                    assertSignal(signal)
                    checkSignals(client, context, service)
                    assertFalse(PalDexShadow.attempted)
                }.get(30, TimeUnit.SECONDS)
            } finally {
                worker.shutdownNow()
            }
            assertTrue("PAL must reach RemoteCreator", lookedUp)
        }
    }

    private fun checkSignals(client: Any, context: Context, service: IAdShieldClient) {
        val type = client.javaClass
        assertTrue(service.awaitReady())
        assertEquals(1, service.signalType)
        assertFalse(service.setAdvertisingId("test", false))
        assertSignal(type.getMethod("zzc", Context::class.java, View::class.java, Activity::class.java)
            .invoke(client, context, null, null))
        fun click() = type.getMethod("zza", Context::class.java, String::class.java).invoke(client, context, "")
        val before = click()
        assertSignal(before)
        val event = MotionEvent.obtain(1, 2, MotionEvent.ACTION_DOWN, 3f, 4f, 0)
        try {
            type.getMethod("zzd", MotionEvent::class.java).invoke(client, event)
        } finally {
            event.recycle()
        }
        val after = click()
        assertSignal(after)
        assertTrue(before != after)
        val url = ObjectWrapper.wrap(Uri.parse("https://example.org/aclk?adurl=https%3A%2F%2Fexample.com"))
        val ctx = ObjectWrapper.wrap(context)
        for (result in listOf(service.appendClickSignals(url, ctx), service.appendImpressionSignals(url, ctx))) {
            val uri = ObjectWrapper.unwrap(result) as Uri
            assertSignal(uri.getQueryParameter("ms"))
            assertTrue(uri.toString().endsWith("&adurl=https%3A%2F%2Fexample.com"))
            assertNull(service.appendClickSignals(result, ctx))
        }
        val matrix = ObjectWrapper.wrap(Uri.parse("https://ad.doubleclick.net/ad;adurl=example.com"))
        val updated = service.appendClickSignals(matrix, ctx)
        val path = (ObjectWrapper.unwrap(updated) as Uri).path.orEmpty()
        assertTrue(path.startsWith("/ad;dc_ms=") && path.endsWith(";adurl=example.com"))
        assertNull(service.appendImpressionSignals(updated, ctx))
    }

    private fun assertSignal(value: Any?) {
        assertTrue("Expected a nonempty PAL signal", value is String && value.length >= 16 && value.any { it.isLetter() })
    }

    @Test fun missingCreatorTriggersWritableDexCrash() = exercise(false)
    @Test fun unknownPublisherVersionKeepsNoSignalClient() = exercise(true, compatible = false)
    @Test fun publisherGeneratesSignalsWithoutLoadingDex() = exercise(true)
}
