/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package org.microg.test.adshield

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import android.os.IInterface
import android.os.SystemClock
import android.util.Base64
import com.google.ads.interactivemedia.pal.ConsentSettings
import com.google.ads.interactivemedia.pal.NonceLoader
import com.google.ads.interactivemedia.pal.NonceRequest
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.crypto.tink.HybridDecrypt
import com.google.crypto.tink.TinkJsonProtoKeysetFormat
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.hybrid.HybridConfig
import com.google.crypto.tink.hybrid.HybridKeyTemplates
import dalvik.system.PathClassLoader
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLStreamHandler
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** A single-use, offline publisher process. Never install the fixture as Play services. */
class NonceProbe : Instrumentation() {
    private var launchArgs: Bundle? = null

    override fun onCreate(arguments: Bundle?) {
        launchArgs = arguments
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        val result = Bundle()
        try {
            val moduleOnly = parseFlag(launchArgs, "adsModule")
            val noCache = parseFlag(launchArgs, "noCache")
            check(targetContext.checkSelfPermission(android.Manifest.permission.INTERNET) == PackageManager.PERMISSION_DENIED)
            val installed = parseFlag(launchArgs, "installed")
            val localServices = parseFlag(launchArgs, "localServices")
            require(!installed || (!moduleOnly && !localServices))
            require(!moduleOnly || !localServices)
            val samples = (launchArgs?.getString("samples") ?: "1").toInt()
            require(samples in 1..100)
            val remote = if (installed) {
                targetContext.createPackageContext(GMS, Context.CONTEXT_INCLUDE_CODE or Context.CONTEXT_IGNORE_SECURITY)
            } else servicesContext(targetContext, moduleOnly)
            result.putString("creator", when {
                installed -> "installed"
                moduleOnly -> "split"
                else -> "fixture"
            })
            result.putString("services", if (localServices) "fixture" else "installed")
            result.putLong("installedVersion", targetContext.packageManager.getPackageInfo(GMS, 0).longVersionCode)
            val noGass = parseFlag(launchArgs, "noGass")
            val publisher = targetContext.applicationContext as ProbeApplication
            publisher.configure(remote, noCache, noGass, localServices)
            check(publisher.applicationContext === publisher)
            if (noCache) {
                check(publisher.applicationContext.cacheDir == null)
                check(publisher.applicationContext.getDir("dex", Context.MODE_PRIVATE) == null)
            } else {
                check(publisher.applicationContext.cacheDir != null)
            }
            val servicesOnly = parseFlag(launchArgs, "servicesOnly")
            val withoutSdk = parseFlag(launchArgs, "withoutSdk")
            val packagedSdk = parseFlag(launchArgs, "packagedSdk")
            require(listOf(servicesOnly, withoutSdk, packagedSdk).count { it } <= 1)
            if (servicesOnly) {
                require(!noGass && !noCache)
                publisher.probeServices(localServices, result)
                finish(Activity.RESULT_OK, result)
                return
            }
            if (withoutSdk || packagedSdk) {
                require(!noGass && !noCache)
                val sdk = if (packagedSdk) {
                    val apk = publisher.stageApk("publisher", "publisher.apk")
                    PathClassLoader(apk.path, publisher.classLoader.parent)
                } else null
                val binder = probeLegacy(remote, publisher, sdk, result, samples)
                if (packagedSdk && parseFlag(launchArgs, "lifecycle")) {
                    exerciseLifecycle(binder, publisher, result, samples)
                }
                finish(Activity.RESULT_OK, result)
                return
            }
            val binder = exerciseNonces(publisher, remote, installed, samples, result)
            if (parseFlag(launchArgs, "lifecycle")) exerciseLifecycle(binder, publisher, result, samples)
            result.putInt("gassBinds", publisher.gassBinds.get())
            if (!noGass) check(publisher.gassBinds.get() > 0)
            if (noGass) {
                val count = publisher.rejectedBinds.get()
                check(count > 0 && publisher.gassBinds.get() == 0)
                result.putInt("rejectedGassBinds", count)
            }
            finish(Activity.RESULT_OK, result)
        } catch (error: Throwable) {
            result.putString("failure", error.javaClass.name)
            result.putString("location", error.stackTrace.firstOrNull()?.toString())
            finish(Activity.RESULT_CANCELED, result)
        }
    }

    private fun exerciseNonces(
        publisher: Context, remote: Context, installed: Boolean, samples: Int, result: Bundle
    ): IBinder {
        val receiver = localReceiver()
        val start = SystemClock.elapsedRealtime()
        val loader = NonceLoader(publisher, ConsentSettings.builder().build())
        val times = LongArray(samples)
        val counts = sortedMapOf<Int, Int>()
        repeat(samples) { index ->
            val begin = if (index == 0) start else SystemClock.elapsedRealtime()
            val request = NonceRequest.builder().build()
            val manager = Tasks.await(loader.loadNonceManager(request), 15, TimeUnit.SECONDS)
            val nonce = manager.nonce
            times[index] = SystemClock.elapsedRealtime() - begin
            check(nonce.isNotEmpty() && nonce == manager.nonce)
            // Only the ephemeral test key can decrypt this local fixture. Never log the payload.
            val bytes = receiver.decrypt(Base64.decode(nonce, Base64.URL_SAFE), byteArrayOf())
            val fields = Uri.parse("https://example.invalid/?${bytes.decodeToString()}")
            val signal = fields.getQueryParameters("ms").single()
            val structure = parseSignalStructure(signal)
            counts.merge(structure.blockCount, 1, Int::plus)
            if (index == 0) {
                result.putInt("nonceLength", nonce.length)
                result.putInt("signalLength", signal.length)
                result.putInt("signalBytes", structure.decodedBytes)
                result.putInt("signalBlocks", structure.blockCount)
                result.putInt("signalMetadataBytes", structure.metadataBytes)
            }
            result.putInt("validated", index + 1)
        }
        result.putLong("firstMs", times.first())
        if (samples > 1) {
            val warm = times.drop(1).sorted()
            result.putLong("warmP50Ms", warm[(warm.size * 50 - 1) / 100])
            result.putLong("warmP95Ms", warm[(warm.size * 95 - 1) / 100])
        }
        result.putString("contextHistogram", counts.histogram())
        return checkRemoteBinder(loader, remote.classLoader, installed)
    }

    private fun parseFlag(arguments: Bundle?, name: String): Boolean =
        when (arguments?.getString(name)) {
            null, "false" -> false
            "true" -> true
            else -> throw IllegalArgumentException("Expected true or false for $name")
        }

    private fun servicesContext(app: Context, moduleOnly: Boolean): Context {
        val file = app.stageApk("creator")
        // Sibling loaders keep each implementation's Binder and ObjectWrapper classes separate.
        val services = object : PathClassLoader(file.path, app.classLoader.parent) {
            // A standalone stock split has the Chimera class, while its forwarding
            // creator lives in the base GMS package. Only redirect in reference runs.
            override fun loadClass(name: String): Class<*> {
                if (moduleOnly && name == "com.google.android.gms.ads.adshield.AdShieldCreatorImpl") {
                    return super.loadClass("com.google.android.gms.ads.adshield.ChimeraAdShieldCreatorImpl")
                }
                return super.loadClass(name)
            }
        }
        return object : ContextWrapper(app) {
            override fun getClassLoader() = services
            override fun getPackageName() = "com.google.android.gms"
        }
    }

    // A nonce alone can succeed even when PAL silently chose the bundled fallback.
    private fun checkRemoteBinder(loader: NonceLoader, services: ClassLoader, installed: Boolean): IBinder {
        val future = NonceLoader::class.java.getDeclaredField("zzf").apply { isAccessible = true }
        val client = (future.get(loader) as Task<*>).result!!
        val delegate = client.javaClass.superclass!!.getDeclaredField("zza").apply { isAccessible = true }
        val binder = (delegate.get(client) as IInterface).asBinder()
        // Installed GMS may delegate to a Dynamite module with its own class loader.
        check(binder.javaClass.classLoader !== loader.javaClass.classLoader)
        if (!installed) check(binder.javaClass.classLoader === services)
        check(binder.interfaceDescriptor == "com.google.android.gms.ads.adshield.internal.IAdShieldClient")
        return binder
    }

    @Suppress("DEPRECATION")
    private fun localReceiver(): HybridDecrypt {
        HybridConfig.register()
        val keys = KeysetHandle.generateNew(HybridKeyTemplates.ECIES_P256_HKDF_HMAC_SHA256_AES128_GCM)
        val publicKey = TinkJsonProtoKeysetFormat.serializeKeysetWithoutSecret(keys.publicKeysetHandle)
        // PAL fetches its encryption key via URL. The instrumentation process exits after this test.
        URL.setURLStreamHandlerFactory { protocol ->
            if (protocol != "https" && protocol != "http") null else object : URLStreamHandler() {
                override fun openConnection(url: URL): HttpURLConnection {
                    if (url.toString() != "https://imasdk.googleapis.com/pal/key/public.json") throw IOException("Offline")
                    return object : HttpURLConnection(url) {
                        override fun connect() = Unit
                        override fun disconnect() = Unit
                        override fun usingProxy() = false
                        override fun getResponseCode() = HTTP_OK
                        override fun getInputStream() = publicKey.byteInputStream()
                    }
                }
            }
        }
        return keys.getPrimitive(HybridDecrypt::class.java)
    }
}

// Exercise the real Application lifecycle even with a substitute GMS package
// context. PAL's optional view tracker checks for an Application instance.
class ProbeApplication : Application() {
    private lateinit var remote: Context
    private var noCache = false
    private var noGass = false

    private var localServices = false
    val gassBinds = AtomicInteger()

    fun configure(remote: Context, noCache: Boolean, noGass: Boolean, localServices: Boolean) {
        this.localServices = localServices
        this.remote = remote
        this.noCache = noCache
        this.noGass = noGass
    }

    val rejectedBinds = AtomicInteger()

    override fun createPackageContext(name: String, flags: Int): Context =
        if (name == "com.google.android.gms" && ::remote.isInitialized) remote else super.createPackageContext(name, flags)
    override fun getCacheDir(): File? = if (noCache) null else super.getCacheDir()
    override fun getDir(name: String, mode: Int): File? =
        if (noCache && name == "dex") null else super.getDir(name, mode)

    private fun route(intent: Intent): Intent? {
        if (intent.action == GASS) {
            if (noGass) {
                rejectedBinds.incrementAndGet()
                return null
            }
            gassBinds.incrementAndGet()
        }
        if (!localServices) return intent
        val service = when (intent.action) {
            GASS -> GassFixture::class.java
            APP_SET -> AppSetFixture::class.java
            else -> return intent
        }
        return Intent(intent).setPackage(packageName).setClass(this, service)
    }

    override fun bindService(intent: Intent, conn: ServiceConnection, flags: Int) =
        route(intent)?.let { super.bindService(it, conn, flags) } ?: false

    override fun bindService(intent: Intent, flags: Int, executor: Executor, conn: ServiceConnection) =
        route(intent)?.let { super.bindService(it, flags, executor, conn) } ?: false
}
