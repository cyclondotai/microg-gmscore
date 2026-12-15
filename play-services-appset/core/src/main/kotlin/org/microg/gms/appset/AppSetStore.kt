/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package org.microg.gms.appset

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.AtomicFile
import androidx.core.content.ContextCompat
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

/** App-scoped IDs belong to this installation and must not follow a backup to another device. */
internal object AppSetStore {
    // The Play services 26.45.31 defaults use 13 thirty-day months and
    // checkpoint the last access at most once a day.
    private val expiry = TimeUnit.DAYS.toMillis(390)
    private val refresh = TimeUnit.DAYS.toMillis(1)

    private fun file(context: Context, pkg: String): AtomicFile {
        val root = ContextCompat.getNoBackupFilesDir(context) ?: throw IOException("No app storage")
        return AtomicFile(File(root, "appset-$pkg"))
    }

    @Synchronized
    fun removed(context: Context, pkg: String) {
        try {
            // A delayed broadcast may arrive after the app has been reinstalled.
            context.packageManager.getPackageInfo(pkg, 0)
        } catch (_: PackageManager.NameNotFoundException) {
            file(context, pkg).delete()
        }
    }

    @Synchronized
    fun get(context: Context, pkg: String, installed: Long, uid: Int, now: Long = System.currentTimeMillis()): String {
        val file = file(context, pkg)
        val previous = try {
            DataInputStream(file.openRead()).use { input ->
                val firstInstall = input.readLong()
                val owner = input.readInt()
                val lastAccess = input.readLong()
                val id = UUID(input.readLong(), input.readLong())
                if (firstInstall != installed || owner != uid || input.read() != -1) null
                else if (now - lastAccess < refresh) return id.toString()
                else id.takeIf { now - lastAccess <= expiry }
            }
        } catch (_: FileNotFoundException) {
            null
        } catch (_: EOFException) {
            null
        }
        val id = previous ?: UUID.randomUUID()
        val stream = file.startWrite()
        try {
            DataOutputStream(stream).apply {
                writeLong(installed)
                writeInt(uid)
                writeLong(now)
                writeLong(id.mostSignificantBits)
                writeLong(id.leastSignificantBits)
                flush()
            }
            file.finishWrite(stream)
        } catch (e: IOException) {
            file.failWrite(stream)
            throw e
        }
        return id.toString()
    }
}

class AppSetPackageRemovedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_PACKAGE_FULLY_REMOVED || intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return
        val pkg = intent.data?.takeIf { it.scheme == "package" }?.schemeSpecificPart ?: return
        if (pkg.isEmpty() || '/' in pkg) return
        try {
            AppSetStore.removed(context, pkg)
        } catch (_: IOException) {
            // A change in firstInstallTime or UID also resets the ID on access.
        }
    }
}
