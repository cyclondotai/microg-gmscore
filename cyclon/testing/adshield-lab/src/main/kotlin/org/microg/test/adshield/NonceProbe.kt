/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package org.microg.test.adshield

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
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
import java.util.concurrent.TimeUnit

/** A single-use, offline publisher process. Never install the fixture as Play services. */
class NonceProbe : Instrumentation() {
    private var moduleOnly = false

    override fun onCreate(arguments: Bundle?) {
        moduleOnly = arguments?.getString("adsModule") == "true"
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        val result = Bundle()
        try {
            check(targetContext.checkSelfPermission(android.Manifest.permission.INTERNET) == PackageManager.PERMISSION_DENIED)
            val remote = servicesContext(targetContext)
            val publisher = object : ContextWrapper(targetContext) {
                override fun getApplicationContext() = this
                override fun createPackageContext(name: String, flags: Int): Context =
                    if (name == "com.google.android.gms") remote else super.createPackageContext(name, flags)
            }
            val receiver = localReceiver()
            val loader = NonceLoader(publisher, ConsentSettings.builder().build())
            val manager = Tasks.await(loader.loadNonceManager(NonceRequest.builder().build()), 15, TimeUnit.SECONDS)
            val nonce = manager.nonce
            check(nonce.isNotEmpty() && nonce == manager.nonce)
            checkRemoteBinder(loader, remote.classLoader)

            // Only the ephemeral test key can decrypt this local fixture. Never log the payload.
            val bytes = receiver.decrypt(Base64.decode(nonce, Base64.URL_SAFE), byteArrayOf())
            val fields = Uri.parse("https://example.invalid/?${bytes.decodeToString()}")
            val signal = fields.getQueryParameters("ms").single()
            check(signal.length >= 16 && signal.any { it.isLetter() })
            result.putInt("nonceLength", nonce.length)
            result.putInt("signalLength", signal.length)
            finish(Activity.RESULT_OK, result)
        } catch (error: Throwable) {
            result.putString("failure", error.javaClass.name)
            result.putString("location", error.stackTrace.firstOrNull()?.toString())
            finish(Activity.RESULT_CANCELED, result)
        }
    }

    private fun servicesContext(app: Context): Context {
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
    private fun checkRemoteBinder(loader: NonceLoader, services: ClassLoader) {
        val future = NonceLoader::class.java.getDeclaredField("zzf").apply { isAccessible = true }
        val client = (future.get(loader) as Task<*>).result!!
        val delegate = client.javaClass.superclass!!.getDeclaredField("zza").apply { isAccessible = true }
        val binder = (delegate.get(client) as IInterface).asBinder()
        check(binder.javaClass.classLoader === services)
        check(binder.interfaceDescriptor == "com.google.android.gms.ads.adshield.internal.IAdShieldClient")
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
