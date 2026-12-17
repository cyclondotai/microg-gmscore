/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.vending.installer

import android.app.PendingIntent
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageInstaller
import android.content.pm.PackageInstaller.SessionParams
import android.os.Build
import android.system.ErrnoException
import android.system.OsConstants
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PrivilegedInstallBrokerTest {

    private class FakeGateway(
        private val failWriteWith: Throwable? = null,
    ) : PrivilegedSessionGateway {
        var nextSessionId = 42
        val createdParams = mutableListOf<SessionParams>()
        val writtenSplits = linkedMapOf<String, ByteArrayOutputStream>()
        val fsynced = mutableListOf<OutputStream>()
        val committed = mutableListOf<Int>()
        val abandoned = mutableListOf<Int>()

        override fun createSession(params: SessionParams): Int {
            createdParams.add(params)
            return nextSessionId++
        }

        override fun openWrite(sessionId: Int, splitName: String, sizeBytes: Long): OutputStream {
            failWriteWith?.let { throw it }
            val out = ByteArrayOutputStream()
            writtenSplits[splitName] = out
            return out
        }

        override fun fsyncAndCloseWrite(sessionId: Int, stream: OutputStream) {
            fsynced.add(stream)
            stream.close()
        }

        override fun commitSession(sessionId: Int, statusReceiver: IntentSender) {
            committed.add(sessionId)
        }

        override fun abandonSession(sessionId: Int) {
            abandoned.add(sessionId)
        }

        override fun closeSession(sessionId: Int) {}
    }

    private class RecordingCallback : IPrivilegedInstallCallback.Stub() {
        val progressUpdates = mutableListOf<Pair<String, Float>>()
        val results = mutableListOf<Triple<String, Int, String?>>()

        override fun onProgress(packageName: String, progress: Float) {
            progressUpdates.add(packageName to progress)
        }

        override fun onResult(packageName: String, status: Int, statusMessage: String?, extra: String?) {
            results.add(Triple(packageName, status, statusMessage))
        }
    }

    private fun testIntentSender(): IntentSender {
        val ctx = RuntimeEnvironment.getApplication()
        return PendingIntent.getBroadcast(ctx, 1, Intent("test.action"), PendingIntent.FLAG_IMMUTABLE).intentSender
    }

    @Test
    fun installStreamsSplitsLeavesInstallerAsVendingAndReportsResult() {
        val gateway = FakeGateway()
        val broker = PrivilegedInstallBroker(
            gateway = gateway,
            statusIntentSenderFactory = { _, _ -> testIntentSender() },
            ioDispatcher = Dispatchers.Unconfined,
            sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
        )
        val callback = RecordingCallback()
        var closedCount = 0
        val baseBytes = "base-apk-bytes".toByteArray()
        val splitBytes = "arm64-split-bytes".toByteArray()

        broker.install(
            packageName = "ae.flashservices.cleaning",
            totalSize = (baseBytes.size + splitBytes.size).toLong(),
            splits = listOf(
                PrivilegedSplitInput("base.apk", baseBytes.size.toLong(), { ByteArrayInputStream(baseBytes) }, { closedCount++ }),
                PrivilegedSplitInput("split_arm64.apk", splitBytes.size.toLong(), { ByteArrayInputStream(splitBytes) }, { closedCount++ }),
            ),
            callback = callback,
        )

        assertEquals(1, gateway.createdParams.size)
        val params = gateway.createdParams.single()
        val installerField = SessionParams::class.java.getDeclaredField("installerPackageName").apply { isAccessible = true }
        assertNull("installerPackageName must remain unset so AOSP uses com.android.vending", installerField.get(params))
        assertArrayEquals(baseBytes, gateway.writtenSplits["base.apk"]?.toByteArray())
        assertArrayEquals(splitBytes, gateway.writtenSplits["split_arm64.apk"]?.toByteArray())
        assertEquals(2, gateway.fsynced.size)
        assertEquals(listOf(42), gateway.committed)
        assertEquals(2, closedCount)

        broker.onSessionProgress(42, 0.5f)
        assertEquals(listOf("ae.flashservices.cleaning" to 0.5f), callback.progressUpdates)

        broker.onSessionStatus(42, "ae.flashservices.cleaning", PackageInstaller.STATUS_SUCCESS, null)
        assertEquals(listOf(Triple("ae.flashservices.cleaning", PackageInstaller.STATUS_SUCCESS, null)), callback.results)
    }

    @Test
    fun outOfSpaceMapsToStatusFailureStorageAndAbandonsSession() {
        val gateway = FakeGateway(
            failWriteWith = IOException("write failed", ErrnoException("write", OsConstants.ENOSPC))
        )
        val broker = PrivilegedInstallBroker(
            gateway = gateway,
            statusIntentSenderFactory = { _, _ -> testIntentSender() },
            ioDispatcher = Dispatchers.Unconfined,
        )
        val callback = RecordingCallback()
        var closed = false

        broker.install(
            packageName = "ae.flashservices.cleaning",
            totalSize = 1024L,
            splits = listOf(
                PrivilegedSplitInput("base.apk", 1024L, { ByteArrayInputStream(ByteArray(10)) }, { closed = true })
            ),
            callback = callback,
        )

        assertTrue(closed)
        assertEquals(listOf(42), gateway.abandoned)
        assertEquals(1, callback.results.size)
        assertEquals(PackageInstaller.STATUS_FAILURE_STORAGE, callback.results.single().second)
    }

    @Test
    fun invalidSplitNameRejectedImmediatelyAndClosesFds() {
        val gateway = FakeGateway()
        val broker = PrivilegedInstallBroker(
            gateway = gateway,
            statusIntentSenderFactory = { _, _ -> testIntentSender() },
            ioDispatcher = Dispatchers.Unconfined,
        )
        val callback = RecordingCallback()
        var closed = false

        broker.install(
            packageName = "ae.flashservices.cleaning",
            totalSize = 10L,
            splits = listOf(
                PrivilegedSplitInput("../evil.apk", 10L, { ByteArrayInputStream(ByteArray(10)) }, { closed = true })
            ),
            callback = callback,
        )

        assertTrue(closed)
        assertTrue(gateway.createdParams.isEmpty())
        assertEquals(PackageInstaller.STATUS_FAILURE_INVALID, callback.results.single().second)
    }

    @Test
    fun pendingUserActionIsConvertedToBlockedAndAbandoned() {
        val gateway = FakeGateway()
        val broker = PrivilegedInstallBroker(
            gateway = gateway,
            statusIntentSenderFactory = { _, _ -> testIntentSender() },
            ioDispatcher = Dispatchers.Unconfined,
        )
        val callback = RecordingCallback()

        broker.install(
            packageName = "ae.flashservices.cleaning",
            totalSize = 4L,
            splits = listOf(
                PrivilegedSplitInput("base.apk", 4L, { ByteArrayInputStream("test".toByteArray()) }, {})
            ),
            callback = callback,
        )

        broker.onSessionStatus(42, "ae.flashservices.cleaning", PackageInstaller.STATUS_PENDING_USER_ACTION, null)
        assertEquals(listOf(42), gateway.abandoned)
        assertEquals(PackageInstaller.STATUS_FAILURE_BLOCKED, callback.results.single().second)
    }
}
