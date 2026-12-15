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
import java.lang.reflect.InvocationTargetException
import java.util.Properties
import java.util.concurrent.Executor

private const val PAL = "com.google.android.gms.internal.pal."

// Public symbols in each publisher artifact. These are obfuscated independently of
// GmsCore. Never apply a layout to another release, even when the class name exists.
private class UnifiedLayout(
    val client: String, val config: String, val registry: String,
    val builder: String, val merge: String, val build: String
)

private val unifiedLayouts = mapOf(
    "20.2.0" to UnifiedLayout("zzgz", "zzm", "zzapd", "zza", "zzak", "zzal"),
    "21.0.0" to UnifiedLayout("zzhd", "zzm", "zzaoo", "zza", "zzak", "zzal"),
    "22.0.0" to UnifiedLayout("zzhb", "zzm", "zzaox", "zza", "zzah", "zzai"),
    "23.1.0" to UnifiedLayout("zzha", "zzk", "zzaty", "zzg", "zzan", "zzal")
)

internal fun unifiedPublisherPal(context: Context, executor: Executor, config: ByteArray) =
    publisherClient(context) { loader, version ->
        val layout = unifiedLayouts[version] ?: return@publisherClient null
        val message = loader.loadClass(PAL + layout.config)
        val registry = loader.loadClass(PAL + layout.registry)
        val builder = message.getMethod(layout.builder).invoke(null)!!
        val merge = builder.javaClass.getMethod(
            layout.merge, ByteArray::class.java, Integer.TYPE, Integer.TYPE, registry
        )
        val extensions = registry.getMethod("zza").invoke(null)
        // Preserve every field, including unknown options, through the publisher's
        // own protobuf parser. A malformed message is a caller error, not a missing SDK.
        val options = try {
            merge.invoke(builder, config, 0, config.size, extensions)
            builder.javaClass.getMethod(layout.build).invoke(builder)
        } catch (e: InvocationTargetException) {
            throw InvalidConfig(e.cause)
        }
        loader.loadClass(PAL + layout.client).asSubclass(IBinder::class.java)
            .getConstructor(Context::class.java, Executor::class.java, message)
            .newInstance(context, executor, options)
    }

private class InvalidConfig(cause: Throwable?) : Exception(cause)

/**
 * PAL 20.0.1 bundles a public Binder implementation in the publisher APK. Its
 * constructor is internal to this SDK version. Never guess its name in another
 * version or use the publisher's NonceLoader (which calls us recursively).
 *
 * RemoteCreator runs in the publisher process. Only the publisher's library
 * knows how to collect and encode its signals. No SDK code is packaged here.
 */
internal fun publisherPal(context: Context, version: String?, useAdvertisingId: Boolean) =
    publisherClient(context) { loader, sdk ->
        if (sdk != "20.0.1") return@publisherClient null
        val type = loader.loadClass(PAL + "zzfn").asSubclass(IBinder::class.java)
        val constructor = type.getConstructor(String::class.java, Context::class.java, Boolean::class.javaPrimitiveType)
        constructor.newInstance(version, PalContext(context.applicationContext ?: context), useAdvertisingId)
    }

private inline fun publisherClient(context: Context, create: (ClassLoader, String) -> IBinder?): IAdShieldClient? {
    try {
        val loader = context.classLoader
        val metadata = Properties()
        loader.getResourceAsStream("play-services-pal.properties")?.use { metadata.load(it) } ?: return null
        val sdk = metadata.getProperty("play-services-pal_client") ?: return null
        val binder = create(loader, sdk) ?: return null
        if (binder.interfaceDescriptor != IAdShieldClient.DESCRIPTOR) return null
        return IAdShieldClient.Stub.asInterface(binder)
    } catch (e: InvalidConfig) {
        throw IllegalArgumentException("Illegal argument", e.cause)
    } catch (_: ReflectiveOperationException) {
        // Shrunk or relocated client, or an SDK unable to initialize on this device.
    } catch (_: LinkageError) {
        // The publisher may omit optional Google libraries.
    } catch (_: IOException) {
        // No readable version metadata.
    } catch (_: RuntimeException) {
        // Incompatible client. Let the creator select its fallback.
    }
    return null
}

/**
 * PAL 20.0.1 can still collect signals when disk caches are unavailable. Its
 * optional dex collector otherwise extracts a writable JAR, which Android 14+
 * rejects. PAL retains this wrapper as its collector context, so its optional
 * view tracker cannot register Application lifecycle callbacks through it.
 * The publisher's own application context and cache are unchanged.
 */
private class PalContext(app: Context) : ContextWrapper(app) {
    override fun getApplicationContext(): Context = this
    override fun getCacheDir(): File? = null
    override fun getDir(name: String, mode: Int): File? = if (name == "dex") null else super.getDir(name, mode)
}
