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
import java.util.concurrent.Executor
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
        val jar = File(checkNotNull(dexPath))
        loads += jar
        if (jar.canWrite()) {
            writable = true
            throw SecurityException("Writable dex file: ${jar.name}")
        }
        check(jar.isFile && jar.length() > 0L)
        if (jar.name == "1658186039475.jar") check(jar.length() == 10934L)
    }

    companion object {
        val loads = mutableListOf<File>()
        @Volatile var writable = false
        @JvmStatic @Resetter fun reset() {
            loads.clear()
            writable = false
        }
    }
}

/** Exercise published PAL binaries in isolated publisher class loaders. Pandora 2611.1 uses 20.0.1. */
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

    private enum class Packaging { COMPLETE, UNKNOWN, MISSING_METADATA, STRIPPED, NO_CACHE }

    private fun exercise(present: Boolean, packaging: Packaging = Packaging.COMPLETE, sdk: String = "20.0.1") {
        PalDexShadow.reset()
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
        val jars = checkNotNull(System.getProperty("pal.jars.$sdk")).split(File.pathSeparator).map { File(it).toURI().toURL() }
        val publisher = object : URLClassLoader(jars.toTypedArray(), sandbox) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                if (!name.startsWith("$GMS.")) return super.loadClass(name, resolve)
                if (name == "$PAL.zzfn") {
                    requestedCollector = true
                    if (packaging == Packaging.STRIPPED) throw ClassNotFoundException(name)
                }
                return findLoadedClass(name) ?: findClass(name)
            }

            override fun getResourceAsStream(name: String) = when {
                name != "play-services-pal.properties" -> super.getResourceAsStream(name)
                packaging == Packaging.UNKNOWN -> "play-services-pal_client=99.0.0".byteInputStream()
                packaging == Packaging.MISSING_METADATA -> null
                else -> super.getResourceAsStream(name)
            }
        }
        // PAL starts process-wide workers that load classes after the call returns.
        // Leave their loader alive for the lifetime of this test JVM.
        val context = object : ContextWrapper(app) {
            override fun getClassLoader() = publisher
            override fun getApplicationContext() = this
            override fun getCacheDir(): File? = if (packaging == Packaging.NO_CACHE) null else super.getCacheDir()
            override fun createPackageContext(name: String, flags: Int) =
                if (name == GMS) remote else super.createPackageContext(name, flags)
        }
        if (sdk != "20.0.1") {
            checkUnified(sdk, context) { assertFalse("NonceLoader settings should select local PAL $sdk", lookedUp) }
            assertTrue("PAL must reach RemoteCreator", lookedUp)
            return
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
                    assertTrue(PalDexShadow.writable)
                    return@submit
                }

                val client = create()
                val proxy = type.superclass.getDeclaredField("zza").apply { isAccessible = true }.get(client) as IInterface
                assertEquals("$PAL.zzfp", proxy.javaClass.name)
                val binder = proxy.asBinder()
                assertTrue(binder is AdShieldClient)
                val service = IAdShieldClient.Stub.asInterface(binder)
                val signal = type.getMethod("zzb", Context::class.java, ByteArray::class.java).invoke(client, context, null)
                val compatible = packaging == Packaging.COMPLETE || packaging == Packaging.NO_CACHE
                assertEquals(compatible, service.isReady)
                assertEquals(compatible || packaging == Packaging.STRIPPED, requestedCollector)
                assertFalse(PalDexShadow.writable)
                val expectedLoads = if (packaging == Packaging.COMPLETE) 1 else 0
                assertEquals(expectedLoads, PalDexShadow.loads.size)
                PalDexShadow.loads.forEach {
                    assertEquals("1658186039475.jar", it.name)
                    assertEquals(context.cacheDir, it.parentFile!!.parentFile)
                    assertFalse(it.parentFile!!.exists())
                }
                if (!compatible) {
                    assertEquals("", signal)
                    return@submit
                }

                assertSignal(signal)
                checkSignals(client, context, service)
                val withId = AdShieldCreatorImpl().newAdShieldClient("version", ObjectWrapper.wrap(context))
                val legacy = IAdShieldClient.Stub.asInterface(withId)
                assertTrue(legacy.isReady)
                assertFalse(legacy.setAdvertisingId("test", false))
                assertEquals(expectedLoads, PalDexShadow.loads.size)
                assertFalse(PalDexShadow.writable)
            }.get(30, TimeUnit.SECONDS)
        } finally {
            worker.shutdownNow()
        }
        assertTrue("PAL must reach RemoteCreator", lookedUp)
    }

    // Exercise the SDK's real factory, including protobuf serialization and Binder
    // lookup. A local fallback can also produce signals, so check the Binder owner.
    private fun checkUnified(sdk: String, context: Context, checkLocal: () -> Unit) {
        val (factory, message, builder, build) = when (sdk) {
            "20.2.0" -> listOf("zzha", "zzm", "zza", "zzal")
            "21.0.0" -> listOf("zzhe", "zzm", "zza", "zzal")
            "22.0.0" -> listOf("zzhc", "zzm", "zza", "zzai")
            "23.1.0" -> listOf("zzhb", "zzk", "zzg", "zzal")
            else -> error(sdk)
        }
        val executor = Executors.newCachedThreadPool()
        try {
            val wrapped = ObjectWrapper.wrap(context)
            assertThrows(IllegalArgumentException::class.java) {
                AdShieldCreatorImpl().newUnifiedAdShieldClient(wrapped, ObjectWrapper.wrap(executor), byteArrayOf(-128))
            }
            val optionsType = context.classLoader.loadClass("$PAL.$message")
            val create = context.classLoader.loadClass("$PAL.$factory")
                .getMethod("zza", Context::class.java, Executor::class.java, optionsType)
            // NonceLoader's bytecode requires ART. Reproduce its two boolean
            // options here, before RemoteCreator can cache a successful lookup.
            val localBuilder = optionsType.getMethod(builder).invoke(null)!!
            val switches = if (sdk == "23.1.0") listOf("zzb", "zzc") else listOf("zza", "zzb")
            for (method in switches) {
                localBuilder.javaClass.getMethod(method, Boolean::class.javaPrimitiveType).invoke(localBuilder, false)
            }
            val localOptions = localBuilder.javaClass.getMethod(build).invoke(localBuilder)
            val local = create.invoke(null, context, Executor { }, localOptions) as IInterface
            assertSame(context.classLoader, local.asBinder().javaClass.classLoader)
            checkLocal()

            val optionsBuilder = optionsType.getMethod(builder).invoke(null)!!
            val options = optionsBuilder.javaClass.getMethod(build).invoke(optionsBuilder)
            val pending = mutableListOf<Runnable>()
            val deferred = Executor { pending.add(it) }
            val proxy = create.invoke(null, context, deferred, options) as IInterface
            val binder = proxy.asBinder()
            assertTrue("Expected microG Binder for PAL $sdk, got ${binder.javaClass.name}", binder is AdShieldClient)
            val service = IAdShieldClient.Stub.asInterface(binder)
            assertFalse(service.isReady)
            assertEquals(-1, service.signalType)
            assertTrue(pending.isNotEmpty())
            executor.submit {
                pending.toList().forEach { it.run() }
                assertTrue(service.awaitReady())
                assertTrue(service.isReady)
                assertEquals(1, service.signalType)
                assertSignal(service.getSignalsWithData(wrapped, null))
            }.get(30, TimeUnit.SECONDS)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun unifiedPal202() = exercise(true, sdk = "20.2.0")
    @Test fun unifiedPal21() = exercise(true, sdk = "21.0.0")
    @Test fun unifiedPal22() = exercise(true, sdk = "22.0.0")
    @Test fun unifiedPal231() = exercise(true, sdk = "23.1.0")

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
        val redirects = listOf(
            "ad.doubleclick.net/" to "ad.doubleclick.net/?ms=*",
            "ad.doubleclick.net?x=1" to "ad.doubleclick.net?x=1&ms=*",
            "example.org/a?u=https://example.com/?adurl=z" to "example.org/a?u=https://example.com/?adurl=z&ms=*",
            "ad.doubleclick.net/a;x=y?z=1" to "ad.doubleclick.net/a;x=y?z=1;dc_ms=*;",
            "ad.doubleclick.net/a?adurl=dest" to "ad.doubleclick.net/a?ms=*&adurl=dest",
            "example.org/a?adurl_suffix=x&adurl&b=1#f" to "example.org/a?adurl_suffix=x&ms=*&adurl&b=1#f",
            "example.org/a?q=1#p?adurl=dest" to "example.org/a?q=1&ms=*#p?adurl=dest",
            "ad.doubleclick.net/a;x=1#;adurl=bad" to "ad.doubleclick.net/a;x=1;dc_ms=*;#;adurl=bad",
            "ad.doubleclick.net/ad;x=;adurl=x#f" to "ad.doubleclick.net/ad;x=;dc_ms=*;adurl=x#f"
        )
        for ((input, expected) in redirects) {
            val wrapper = ObjectWrapper.wrap(Uri.parse("https://$input"))
            for (result in listOf(service.appendClickSignals(wrapper, ctx), service.appendImpressionSignals(wrapper, ctx))) {
                val signed = ObjectWrapper.unwrap(result) as Uri
                val masked = signed.toString().replace(Regex("ms=[^;&#]+"), "ms=*")
                assertEquals("https://$expected", masked)
            }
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
    @Test fun unknownPublisherVersionKeepsNoSignalClient() = exercise(true, Packaging.UNKNOWN)
    @Test fun missingMetadataKeepsNoSignalClient() = exercise(true, Packaging.MISSING_METADATA)
    @Test fun strippedCollectorKeepsNoSignalClient() = exercise(true, Packaging.STRIPPED)
    @Test fun missingCacheKeepsTheDisklessPublisherClient() = exercise(true, Packaging.NO_CACHE)
    @Test fun publisherLoadsReadOnlyCollector() = exercise(true)
}
