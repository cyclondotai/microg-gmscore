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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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
import java.util.ArrayDeque
import kotlin.coroutines.CoroutineContext

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PrivilegedInstallBrokerTest {

    private class ManualDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.addLast(block)
        }

        fun runAll() {
            while (queue.isNotEmpty()) {
                queue.removeFirst().run()
            }
        }
    }

    private class FakeGateway(
        private val failWriteWith: Throwable? = null,
        private val failCommitWith: Throwable? = null,
        private val onOpenWrite: ((sessionId: Int) -> Unit)? = null,
        private val onCommit: ((sessionId: Int) -> Unit)? = null,
    ) : PrivilegedSessionGateway {
        var nextSessionId = 42
        val createdParams = mutableListOf<SessionParams>()
        val writtenSplits = linkedMapOf<String, ByteArrayOutputStream>()
        val fsynced = mutableListOf<OutputStream>()
        val committed = mutableListOf<Int>()
        val commitSenders = mutableListOf<IntentSender>()
        val abandoned = mutableListOf<Int>()

        override fun createSession(params: SessionParams): Int {
            createdParams.add(params)
            return nextSessionId++
        }

        override fun openWrite(sessionId: Int, splitName: String, sizeBytes: Long): OutputStream {
            onOpenWrite?.invoke(sessionId)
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
            onCommit?.invoke(sessionId)
            failCommitWith?.let { throw it }
            committed.add(sessionId)
            commitSenders.add(statusReceiver)
        }

        override fun abandonSession(sessionId: Int) {
            abandoned.add(sessionId)
        }

        override fun closeSession(sessionId: Int) {}
    }

    private class RecordingCallback : IPrivilegedInstallCallback.Stub() {
        val progressUpdates = mutableListOf<Pair<String, Float>>()
        val committedEvents = mutableListOf<Pair<String, Int>>()
        val results = mutableListOf<Triple<String, Int, String?>>()
        val eventOrder = mutableListOf<String>()

        override fun onProgress(packageName: String, progress: Float) {
            progressUpdates.add(packageName to progress)
        }

        override fun onCommitted(packageName: String, sessionId: Int) {
            eventOrder.add("committed:$sessionId")
            committedEvents.add(packageName to sessionId)
        }

        override fun onResult(packageName: String, status: Int, statusMessage: String?, extra: String?) {
            eventOrder.add("result:$status")
            results.add(Triple(packageName, status, statusMessage))
        }
    }

    private fun testIntentSender(requestCode: Int = 1): IntentSender {
        val ctx = RuntimeEnvironment.getApplication()
        return PendingIntent.getBroadcast(ctx, requestCode, Intent("test.action.$requestCode"), PendingIntent.FLAG_IMMUTABLE).intentSender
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
        assertEquals(listOf("ae.flashservices.cleaning" to 42), callback.committedEvents)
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

    @Test
    fun synchronousCommitFailureAbandonsSessionAndDoesNotNotifyCommitted() {
        val gateway = FakeGateway(failCommitWith = SecurityException("commit rejected"))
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

        assertTrue(callback.committedEvents.isEmpty())
        assertEquals(listOf(42), gateway.abandoned)
        assertEquals(PackageInstaller.STATUS_FAILURE, callback.results.single().second)
    }

    @Test
    fun cancelBeforeDispatchClosesFdsDeliversAbortedAndAllowsRetry() {
        val dispatcher = ManualDispatcher()
        val gateway = FakeGateway()
        val broker = PrivilegedInstallBroker(
            gateway = gateway,
            statusIntentSenderFactory = { _, _ -> testIntentSender() },
            ioDispatcher = dispatcher,
        )
        val firstCallback = RecordingCallback()
        var firstClosed = false

        broker.install(
            packageName = "ae.flashservices.cleaning",
            totalSize = 4L,
            splits = listOf(
                PrivilegedSplitInput("base.apk", 4L, { ByteArrayInputStream("test".toByteArray()) }, { firstClosed = true })
            ),
            callback = firstCallback,
        )

        // Cancel BEFORE the coroutine starts running on the dispatcher.
        broker.cancel("ae.flashservices.cleaning")
        dispatcher.runAll()

        assertTrue("Split FD must be closed even when cancelled pre-dispatch", firstClosed)
        assertTrue(gateway.createdParams.isEmpty())
        assertEquals(PackageInstaller.STATUS_FAILURE_ABORTED, firstCallback.results.single().second)

        // Immediate retry for the same package must succeed, not conflict.
        val retryCallback = RecordingCallback()
        broker.install(
            packageName = "ae.flashservices.cleaning",
            totalSize = 4L,
            splits = listOf(
                PrivilegedSplitInput("base.apk", 4L, { ByteArrayInputStream("test".toByteArray()) }, {})
            ),
            callback = retryCallback,
        )
        dispatcher.runAll()

        assertEquals(listOf(42), gateway.committed)
        assertTrue(retryCallback.results.isEmpty())
    }

    @Test
    fun cancelDuringWriteReportsAbortedInsteadOfFailure() {
        lateinit var broker: PrivilegedInstallBroker
        val gateway = FakeGateway(
            failWriteWith = IOException("session abandoned"),
            onOpenWrite = { broker.cancel("ae.flashservices.cleaning") },
        )
        broker = PrivilegedInstallBroker(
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

        assertEquals(PackageInstaller.STATUS_FAILURE_ABORTED, callback.results.single().second)
    }

    @Test
    fun staleStatusForOldSessionIdDoesNotTerminateRetry() {
        val gateway = FakeGateway()
        val broker = PrivilegedInstallBroker(
            gateway = gateway,
            statusIntentSenderFactory = { _, _ -> testIntentSender() },
            ioDispatcher = Dispatchers.Unconfined,
        )
        val firstCallback = RecordingCallback()
        broker.install(
            packageName = "ae.flashservices.cleaning",
            totalSize = 4L,
            splits = listOf(
                PrivilegedSplitInput("base.apk", 4L, { ByteArrayInputStream("test".toByteArray()) }, {})
            ),
            callback = firstCallback,
        )
        // Session 42 gets pending user action -> removed and abandoned.
        broker.onSessionStatus(42, "ae.flashservices.cleaning", PackageInstaller.STATUS_PENDING_USER_ACTION, null)
        assertEquals(PackageInstaller.STATUS_FAILURE_BLOCKED, firstCallback.results.single().second)

        // Retry starts session 43.
        val retryCallback = RecordingCallback()
        broker.install(
            packageName = "ae.flashservices.cleaning",
            totalSize = 4L,
            splits = listOf(
                PrivilegedSplitInput("base.apk", 4L, { ByteArrayInputStream("test".toByteArray()) }, {})
            ),
            callback = retryCallback,
        )

        // Stale ABORTED arrives for session 42; must NOT touch session 43.
        broker.onSessionStatus(42, "ae.flashservices.cleaning", PackageInstaller.STATUS_FAILURE_ABORTED, "abandoned")
        assertTrue(retryCallback.results.isEmpty())

        broker.onSessionStatus(43, "ae.flashservices.cleaning", PackageInstaller.STATUS_SUCCESS, null)
        assertEquals(PackageInstaller.STATUS_SUCCESS, retryCallback.results.single().second)
    }

    @Test
    fun shutdownDoesNotAbandonAlreadyCommittedSessions() {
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
        assertEquals(listOf(42), gateway.committed)

        broker.shutdown()
        assertFalse("Committed session must not be abandoned on service shutdown", 42 in gateway.abandoned)
    }

    @Test
    fun callerStatusReceiverPassedToCommitAndCompletesOnSessionFinished() {
        val gateway = FakeGateway()
        val broker = PrivilegedInstallBroker(
            gateway = gateway,
            statusIntentSenderFactory = { _, _ -> testIntentSender(1) },
            ioDispatcher = Dispatchers.Unconfined,
        )
        val callback = RecordingCallback()
        val callerSender = testIntentSender(99)

        broker.install(
            packageName = "ae.flashservices.cleaning",
            totalSize = 4L,
            splits = listOf(
                PrivilegedSplitInput("base.apk", 4L, { ByteArrayInputStream("test".toByteArray()) }, {})
            ),
            callback = callback,
            statusReceiver = callerSender,
        )

        assertSame(callerSender, gateway.commitSenders.single())
        assertEquals(listOf("ae.flashservices.cleaning" to 42), callback.committedEvents)

        broker.onSessionFinished(42, true)
        assertEquals(listOf(Triple("ae.flashservices.cleaning", PackageInstaller.STATUS_SUCCESS, null)), callback.results)
    }

    @Test
    fun finishDuringCommitDefersOnResultUntilAfterOnCommittedAndIgnoresCancelDuringCommit() {
        lateinit var broker: PrivilegedInstallBroker
        val gateway = FakeGateway(
            onCommit = { sid ->
                // Simulate concurrent cancel() + fast onSessionFinished() racing inside commitSession().
                broker.cancel("ae.flashservices.cleaning")
                broker.onSessionFinished(sid, true)
            },
        )
        broker = PrivilegedInstallBroker(
            gateway = gateway,
            statusIntentSenderFactory = { _, _ -> testIntentSender(1) },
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
            statusReceiver = testIntentSender(99),
        )

        assertTrue("Cancel during commit must not abandon session", gateway.abandoned.isEmpty())
        assertEquals(
            listOf("committed:42", "result:${PackageInstaller.STATUS_SUCCESS}"),
            callback.eventOrder,
        )
    }

    @Test
    fun midCopyCancelWithCallerStatusReceiverAndFrameworkOnFinishedReportsAborted() {
        lateinit var broker: PrivilegedInstallBroker
        val gateway = FakeGateway(
            failWriteWith = IOException("session abandoned"),
            onOpenWrite = { sid ->
                broker.cancel("ae.flashservices.cleaning")
                // Framework dispatches onFinished(false) before coroutine's catch runs.
                broker.onSessionFinished(sid, false)
            },
        )
        broker = PrivilegedInstallBroker(
            gateway = gateway,
            statusIntentSenderFactory = { _, _ -> testIntentSender(1) },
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
            statusReceiver = testIntentSender(99),
        )

        assertEquals(1, callback.results.size)
        assertEquals(PackageInstaller.STATUS_FAILURE_ABORTED, callback.results.single().second)
    }
}
