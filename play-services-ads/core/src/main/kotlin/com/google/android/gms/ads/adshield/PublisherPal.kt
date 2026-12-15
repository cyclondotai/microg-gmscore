/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package com.google.android.gms.ads.adshield

import android.content.Context
import android.content.ContextWrapper
import android.os.IBinder
import com.google.android.gms.ads.adshield.internal.IAdShieldClient
import java.io.File
import java.io.IOException
import java.util.Properties

/**
 * PAL 20.0.1 bundles a public Binder implementation in the publisher APK. Its
 * constructor is internal to this SDK version. Never guess its name in another
 * version or use the publisher's NonceLoader (which calls us recursively).
 *
 * RemoteCreator runs in the publisher process. Only the publisher's library
 * knows how to collect and encode its signals. No SDK code is packaged here.
 */
internal fun publisherPal(context: Context, version: String, useAdvertisingId: Boolean): IAdShieldClient? {
    try {
        val loader = context.classLoader
        val metadata = Properties()
        loader.getResourceAsStream("play-services-pal.properties")?.use { metadata.load(it) } ?: return null
        if (metadata.getProperty("play-services-pal_client") != "20.0.1") return null
        val type = loader.loadClass("com.google.android.gms.internal.pal.zzfn").asSubclass(IBinder::class.java)
        val constructor = type.getConstructor(String::class.java, Context::class.java, Boolean::class.javaPrimitiveType)
        val binder = constructor.newInstance(version, PalContext(context.applicationContext ?: context), useAdvertisingId)
        if (binder.interfaceDescriptor != IAdShieldClient.DESCRIPTOR) return null
        return IAdShieldClient.Stub.asInterface(binder)
    } catch (_: ReflectiveOperationException) {
        // Shrunk or relocated client, or an SDK unable to initialize on this device.
    } catch (_: LinkageError) {
        // The publisher may omit optional Google libraries.
    } catch (_: IOException) {
        // No readable version metadata.
    } catch (_: RuntimeException) {
        // Incompatible client. Keep the legacy no-signal Binder available.
    }
    return null
}

/**
 * PAL 20.0.1 can still collect signals when disk caches are unavailable. Its
 * optional dex collector otherwise extracts a writable JAR, which Android 14+
 * rejects. Scope this to that collector's initialization context. No file is
 * created and the publisher's application context and cache are unchanged.
 */
private class PalContext(app: Context) : ContextWrapper(app) {
    override fun getApplicationContext(): Context = this
    override fun getCacheDir(): File? = null
    override fun getDir(name: String, mode: Int): File? = if (name == "dex") null else super.getDir(name, mode)
}
