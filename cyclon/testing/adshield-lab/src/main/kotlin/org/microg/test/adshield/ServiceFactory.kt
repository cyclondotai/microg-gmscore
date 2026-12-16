/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package org.microg.test.adshield

import android.app.AppComponentFactory
import android.app.Application
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import dalvik.system.PathClassLoader
import java.io.File

internal const val GMS = "com.google.android.gms"
internal const val GASS = "$GMS.gass.START"
internal const val APP_SET = "$GMS.appset.service.START"

// Each process has a different destination so parallel service starts cannot
// replace the APK being loaded by another process.
internal fun Context.stageApk(role: String, asset: String = "services.apk"): File {
    val file = File(codeCacheDir, "$role.apk")
    if (file.exists()) check(file.delete())
    assets.open(asset).use { input ->
        file.outputStream().use { output ->
            check(file.setReadOnly())
            input.copyTo(output)
        }
    }
    return file
}

open class GassFixture : Service() {
    override fun onBind(intent: Intent): IBinder = error("Fixture service was not substituted")
}
class AppSetFixture : GassFixture()

/** Exercise the candidate's actual service classes across Binder, under the test UID. */
class ServiceFactory : AppComponentFactory() {
    private lateinit var app: Application

    override fun instantiateApplication(cl: ClassLoader, className: String): Application =
        super.instantiateApplication(cl, className).also { app = it }

    override fun instantiateService(cl: ClassLoader, className: String, intent: Intent?): Service {
        val implementation = when (className) {
            GassFixture::class.java.name -> "gass.GassService"
            AppSetFixture::class.java.name -> "appset.AppSetService"
            else -> return super.instantiateService(cl, className, intent)
        }
        val loader = PathClassLoader(app.stageApk(className).path, cl.parent)
        return super.instantiateService(loader, "org.microg.gms.$implementation", intent)
    }
}
