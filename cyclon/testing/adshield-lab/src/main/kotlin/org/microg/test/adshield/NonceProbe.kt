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
            val remote = servicesContext(targetContext, moduleOnly)
            val noGass = parseFlag(launchArgs, "noGass")
            val publisher = targetContext.applicationContext as ProbeApplication
            publisher.configure(remote, noCache, noGass)
            check(publisher.applicationContext === publisher)
            if (noCache) {
                check(publisher.applicationContext.cacheDir == null)
                check(publisher.applicationContext.getDir("dex", Context.MODE_PRIVATE) == null)
            } else {
                check(publisher.applicationContext.cacheDir != null)
            }
            val receiver = localReceiver()
            val loader = NonceLoader(publisher, ConsentSettings.builder().build())
            val manager = Tasks.await(loader.loadNonceManager(NonceRequest.builder().build()), 15, TimeUnit.SECONDS)
            val nonce = manager.nonce
            check(nonce.isNotEmpty() && nonce == manager.nonce)
            val binder = checkRemoteBinder(loader, remote.classLoader)

            // Only the ephemeral test key can decrypt this local fixture. Never log the payload.
            val bytes = receiver.decrypt(Base64.decode(nonce, Base64.URL_SAFE), byteArrayOf())
            val fields = Uri.parse("https://example.invalid/?${bytes.decodeToString()}")
            val signal = fields.getQueryParameters("ms").single()
            check(signal.length >= 16 && signal.any { it.isLetter() })
            val structure = parseSignalStructure(signal)

            result.putInt("nonceLength", nonce.length)
            result.putInt("signalLength", signal.length)
            result.putInt("signalBytes", structure.decodedBytes)
            result.putInt("signalBlocks", structure.blockCount)
            result.putInt("signalMetadataBytes", structure.metadataBytes)
            if (parseFlag(launchArgs, "lifecycle")) exerciseLifecycle(binder, publisher, result)
            if (noGass) {
                val count = publisher.rejectedBinds.get()
                check(count > 0) { "No GASS binding observed" }
                result.putInt("rejectedGassBinds", count)
            }
            finish(Activity.RESULT_OK, result)
        } catch (error: Throwable) {
            result.putString("failure", error.javaClass.name)
            result.putString("location", error.stackTrace.firstOrNull()?.toString())
            finish(Activity.RESULT_CANCELED, result)
        }
    }

    private fun parseFlag(arguments: Bundle?, name: String): Boolean =
        when (arguments?.getString(name)) {
            null, "false" -> false
            "true" -> true
            else -> throw IllegalArgumentException("Expected true or false for $name")
        }

    private fun servicesContext(app: Context, moduleOnly: Boolean): Context {
        val file = File(app.codeCacheDir, "services.apk")
        if (file.exists()) check(file.delete())
        app.assets.open(file.name).use { input ->
            file.outputStream().use { output ->
                check(file.setReadOnly())
                input.copyTo(output)
            }
        }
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
    private fun checkRemoteBinder(loader: NonceLoader, services: ClassLoader): IBinder {
        val future = NonceLoader::class.java.getDeclaredField("zzf").apply { isAccessible = true }
        val client = (future.get(loader) as Task<*>).result!!
        val delegate = client.javaClass.superclass!!.getDeclaredField("zza").apply { isAccessible = true }
        val binder = (delegate.get(client) as IInterface).asBinder()
        check(binder.javaClass.classLoader === services)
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

    fun configure(remote: Context, noCache: Boolean, noGass: Boolean) {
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

    private fun reject(intent: Intent): Boolean {
        if (!noGass || intent.action != "com.google.android.gms.gass.START") return false
        rejectedBinds.incrementAndGet()
        return true
    }

    override fun bindService(intent: Intent, conn: ServiceConnection, flags: Int) =
        !reject(intent) && super.bindService(intent, conn, flags)

    override fun bindService(intent: Intent, flags: Int, executor: Executor, conn: ServiceConnection) =
        !reject(intent) && super.bindService(intent, flags, executor, conn)
}
