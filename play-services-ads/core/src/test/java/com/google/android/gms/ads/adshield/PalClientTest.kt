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
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.net.URLClassLoader

private const val GMS = "com.google.android.gms"
private const val CREATOR = "$GMS.ads.adshield.AdShieldCreatorImpl"
private const val PAL = "$GMS.internal.pal"

/** Run the PAL 20.0.1 binary shipped by Pandora 2611.1 in its own application class loader. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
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

    private fun exercise(present: Boolean) {
        installPackages()
        var lookedUp = false
        var fallback = false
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
                // Stop the control at the fallback constructor, before PAL extracts any code.
                if (name == "$PAL.zzfn") {
                    fallback = true
                    throw ClassNotFoundException(name)
                }
                return findLoadedClass(name) ?: findClass(name)
            }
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
            if (!present) {
                val failure = assertThrows(InvocationTargetException::class.java) { create() }
                assertTrue(failure.cause.toString(), failure.cause is NoClassDefFoundError)
                assertTrue(fallback)
            } else {
                val client = create()
                val event = MotionEvent.obtain(1, 2, MotionEvent.ACTION_DOWN, 3f, 4f, 0)
                try {
                    type.getMethod("zzd", MotionEvent::class.java).invoke(client, event)
                } finally {
                    event.recycle()
                }
                assertEquals("", type.getMethod("zza", Context::class.java, String::class.java).invoke(client, context, ""))
                assertEquals("", type.getMethod("zzb", Context::class.java, ByteArray::class.java).invoke(client, context, null))
                assertEquals("", type.getMethod("zzc", Context::class.java, View::class.java, Activity::class.java)
                    .invoke(client, context, null, null))
                assertFalse(fallback)
            }
            assertTrue("PAL must reach RemoteCreator", lookedUp)
        }
    }

    @Test fun missingCreatorTakesBundledFallback() = exercise(false)
    @Test fun microgAvoidsBundledFallbackAndServesAllFourCalls() = exercise(true)
}
