/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package com.google.android.gms.ads.adshield

import android.content.Context
import android.content.ContextWrapper
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.security.MessageDigest
import java.util.UUID

// SHA-256 of the collector written by the unmodified play-services-pal:20.0.1
// AAR in the offline publisher test. Neither the JAR nor the SDK ships in GmsCore.
private const val COLLECTOR = "1658186039475.jar"
private const val SHA256 = "5af63d2127385ce87df5e729040874f5043b20ce14e4c60dd95e410d660355da"
private const val SIZE = 10934

/**
 * PAL 20.0.1 writes the collector, closes it and then asks its Context for
 * the parent of its DexClassLoader. Prepare the verified, read-only input
 * synchronously at that boundary. No observer, shared cache file or delay.
 */
internal class CollectorContext private constructor(app: Context, private val disk: Boolean) : ContextWrapper(app) {
    // The publisher retains this context and starts worker threads. Only the
    // constructing thread needs the temporary directory, for the constructor call.
    @Volatile private var owner: Thread? = Thread.currentThread()
    private val initializing get() = Thread.currentThread() === owner
    private var directory: File? = null

    override fun getApplicationContext(): Context = if (initializing) this else super.getApplicationContext()
    override fun getCacheDir(): File? {
        if (!initializing) return super.getCacheDir()
        if (!disk) return null
        directory?.let { return it }
        val cache = super.getCacheDir() ?: return null
        val scratch = File(cache, "adshield-${UUID.randomUUID()}")
        if (!scratch.mkdir()) return null
        directory = scratch
        return scratch
    }

    override fun getDir(name: String, mode: Int): File? =
        if (initializing && name == "dex") directory else super.getDir(name, mode)

    override fun getClassLoader(): ClassLoader {
        if (initializing) directory?.let {
            val jar = File(it, COLLECTOR)
            if (jar.exists()) prepare(jar)
        }
        return super.getClassLoader()
    }

    private fun prepare(jar: File) {
        // Never grant execute-time trust to a file left writable by another
        // component. Snapshot only the known payload and publish a new inode.
        if (jar.length() != SIZE.toLong()) throw SecurityException("Unexpected collector size")
        val bytes = ByteArray(SIZE)
        DataInputStream(jar.inputStream()).use { it.readFully(bytes) }
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        if (digest.joinToString("") { "%02x".format(it) } != SHA256) {
            throw SecurityException("Unknown collector")
        }
        val copy = File(jar.parentFile, "verified.jar")
        if (!copy.createNewFile()) throw IOException("Cannot stage collector")
        copy.outputStream().use { output ->
            if (!copy.setReadOnly()) throw IOException("Cannot make collector read-only")
            output.write(bytes)
        }
        if (!copy.renameTo(jar)) throw IOException("Cannot publish verified collector")
    }

    private fun finish() {
        owner = null
        directory?.let { dir ->
            dir.listFiles()?.forEach { it.delete() }
            dir.delete()
        }
        directory = null
    }

    companion object {
        fun <T> initialize(app: Context, construct: (Context) -> T): T {
            fun attempt(disk: Boolean): T {
                val scoped = CollectorContext(app, disk)
                return try {
                    construct(scoped)
                } finally {
                    scoped.finish()
                }
            }
            return try {
                attempt(true)
            } catch (e: InvocationTargetException) {
                // Retry only a failed collector load. Never hand an unverified
                // file to the SDK or retry unrelated publisher exceptions.
                if (e.cause !is SecurityException && e.cause !is IOException) throw e
                attempt(false)
            }
        }
    }
}
