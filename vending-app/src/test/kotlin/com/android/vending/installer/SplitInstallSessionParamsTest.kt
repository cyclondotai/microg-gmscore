/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.vending.installer

import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageInstaller.SessionParams
import android.os.Process
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.vending.billing.core.HttpDownloadException
import org.microg.vending.enterprise.InstallError
import org.microg.vending.enterprise.InstallProgress
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class SplitInstallSessionParamsTest {

    @After
    fun tearDown() {
        SessionResultReceiver.pendingSessions.clear()
        activeInstallSessionIds.clear()
    }

    private fun readField(params: SessionParams, name: String): Any? {
        val field = SessionParams::class.java.getDeclaredField(name)
        field.isAccessible = true
        return field.get(params)
    }

    private fun setSessionInfoField(info: PackageInstaller.SessionInfo, name: String, value: Any) {
        val field = PackageInstaller.SessionInfo::class.java.getDeclaredField(name)
        field.isAccessible = true
        field.set(info, value)
    }

    @Test
    fun splitInstallPreservesExternalUpdateOwnerWhenInstallPackagesGranted() {
        val app = RuntimeEnvironment.getApplication()
        val params = SessionParams(SessionParams.MODE_INHERIT_EXISTING)

        app.configureSplitInstallSessionParams(
            params = params,
            packageName = "com.google.android.googlequicksearchbox",
            hasInstallPackagesPermission = true,
            updateOwnerResolver = { "com.aurora.store" },
        )

        assertEquals(SessionParams.USER_ACTION_NOT_REQUIRED, readField(params, "requireUserAction"))
        assertEquals("com.aurora.store", readField(params, "installerPackageName"))
    }

    @Test
    fun splitInstallLeavesInstallerUnsetWithoutInstallPackagesPermission() {
        val app = RuntimeEnvironment.getApplication()
        val params = SessionParams(SessionParams.MODE_INHERIT_EXISTING)

        app.configureSplitInstallSessionParams(
            params = params,
            packageName = "com.google.android.googlequicksearchbox",
            hasInstallPackagesPermission = false,
            updateOwnerResolver = { "com.aurora.store" },
        )

        assertEquals(SessionParams.USER_ACTION_NOT_REQUIRED, readField(params, "requireUserAction"))
        assertNull(readField(params, "installerPackageName"))
    }

    @Test
    fun splitInstallLeavesInstallerUnsetWhenOwnerIsNullOrSelf() {
        val app = RuntimeEnvironment.getApplication()

        val noOwnerParams = SessionParams(SessionParams.MODE_INHERIT_EXISTING)
        app.configureSplitInstallSessionParams(
            params = noOwnerParams,
            packageName = "com.google.android.googlequicksearchbox",
            hasInstallPackagesPermission = true,
            updateOwnerResolver = { null },
        )
        assertNull(readField(noOwnerParams, "installerPackageName"))

        val selfOwnerParams = SessionParams(SessionParams.MODE_INHERIT_EXISTING)
        app.configureSplitInstallSessionParams(
            params = selfOwnerParams,
            packageName = "com.google.android.googlequicksearchbox",
            hasInstallPackagesPermission = true,
            updateOwnerResolver = { app.packageName },
        )
        assertNull(readField(selfOwnerParams, "installerPackageName"))
    }

    @Test
    fun findReusableSessionApi34FindsIdleUnsealedSessionByUidAndSkipsActiveOrSealed() {
        val app = RuntimeEnvironment.getApplication()
        val installer = app.packageManager.packageInstaller
        val key = "com.google.android.googlequicksearchbox_301844502_tclib_native_feature_module"
        val params = SessionParams(SessionParams.MODE_INHERIT_EXISTING).apply {
            setAppPackageName("com.google.android.googlequicksearchbox")
            setAppLabel(key)
            setInstallerPackageName("com.aurora.store")
        }
        val sessionId = installer.createSession(params)
        val info = installer.getSessionInfo(sessionId)!!
        setSessionInfoField(info, "installerUid", Process.myUid())
        setSessionInfoField(info, "active", false)
        setSessionInfoField(info, "sealed", false)

        // Idle, unsealed session owned by our UID is reusable.
        assertEquals(sessionId, installer.findReusableSession(key, callingUid = Process.myUid())?.sessionId)
        assertNull(installer.findReusableSession(key, callingUid = Process.myUid() + 1))

        // Excluded (in-flight in this process) sessions must not be reused.
        assertNull(installer.findReusableSession(key, callingUid = Process.myUid(), excludedSessionIds = setOf(sessionId)))

        // Active (live writer / committing) sessions must not be reused.
        setSessionInfoField(info, "active", true)
        assertNull(installer.findReusableSession(key, callingUid = Process.myUid()))

        // Sealed (already committed) sessions must not be reused.
        setSessionInfoField(info, "active", false)
        setSessionInfoField(info, "sealed", true)
        assertNull(installer.findReusableSession(key, callingUid = Process.myUid()))
    }

    @Test
    @Config(sdk = [33])
    fun findReusableSessionApi33UsesMySessionsFallbackWithoutCallingApi34Getter() {
        val app = RuntimeEnvironment.getApplication()
        val installer = app.packageManager.packageInstaller
        val key = "com.google.android.googlequicksearchbox_301844502_tclib_native_feature_module"
        val params = SessionParams(SessionParams.MODE_INHERIT_EXISTING).apply {
            setAppPackageName("com.google.android.googlequicksearchbox")
            setAppLabel(key)
        }
        val sessionId = installer.createSession(params)
        val info = installer.getSessionInfo(sessionId)!!
        setSessionInfoField(info, "active", false)
        setSessionInfoField(info, "sealed", false)

        assertEquals(sessionId, installer.findReusableSession(key, callingUid = Process.myUid())?.sessionId)

        setSessionInfoField(info, "active", true)
        assertNull(installer.findReusableSession(key, callingUid = Process.myUid()))
    }

    @Test
    fun installPackagesInternalAbandonsUncommittedSessionAndPreservesSafeErrorOnWriteFailure() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val installer = app.packageManager.packageInstaller
        val progressEvents = mutableListOf<InstallProgress>()
        val beforeSessionIds = installer.allSessions.map { it.sessionId }.toSet()

        var thrown: Throwable? = null
        try {
            app.installPackagesInternal(
                packageName = "com.example.splitapp",
                componentNames = listOf("tclib_native_feature_module"),
                notifyId = 42,
                splitInstall = true,
                emitProgress = { _, progress -> progressEvents.add(progress) },
                readComponentSize = { _, _ -> 0L },
            ) { _, _, _, _ ->
                throw HttpDownloadException(403, "Download failed with HTTP 403")
            }
        } catch (e: IOException) {
            thrown = e
        }

        assertTrue(thrown is HttpDownloadException)
        val afterSessionIds = installer.allSessions.map { it.sessionId }.toSet()
        assertEquals("uncommitted session must be abandoned on failure", beforeSessionIds, afterSessionIds)
        assertTrue("activeInstallSessionIds must be cleared", activeInstallSessionIds.isEmpty())
        assertTrue("pendingSessions must not leak", SessionResultReceiver.pendingSessions.isEmpty())
        val lastError = progressEvents.filterIsInstance<InstallError>().lastOrNull()
        assertEquals("Download failed with HTTP 403", lastError?.errorMessage)
    }

    @Test
    fun installPackagesInternalRestartsFromFirstComponentAfterOpenReadSecurityException() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val written = mutableListOf<String>()
        var threwOnce = false

        var thrown: Throwable? = null
        try {
            app.installPackagesInternal(
                packageName = "com.example.splitapp2",
                componentNames = listOf("comp_1", "comp_2"),
                notifyId = 43,
                splitInstall = true,
                readComponentSize = { _, component ->
                    if (component == "comp_2" && !threwOnce) {
                        threwOnce = true
                        throw SecurityException("openRead not allowed after commit")
                    }
                    0L
                },
            ) { _, _, componentName, _ ->
                written.add(componentName)
                if (componentName == "comp_2") {
                    // Fail cleanly after verifying restart wrote comp_1 again before comp_2.
                    throw HttpDownloadException(500, "Stop after restart check")
                }
            }
        } catch (e: HttpDownloadException) {
            thrown = e
        }

        assertTrue(thrown is HttpDownloadException)
        assertEquals(listOf("comp_1", "comp_1", "comp_2"), written)
        assertTrue(activeInstallSessionIds.isEmpty())
        assertTrue(SessionResultReceiver.pendingSessions.isEmpty())
    }

    @Test
    fun sessionResultReceiverRemovesPendingEntryOnExceptionAndDistinguishesPendingIntents() {
        val app = RuntimeEnvironment.getApplication()
        val receiver = SessionResultReceiver()
        var failureCalls = 0
        var lastError: String? = null
        SessionResultReceiver.pendingSessions[77] = SessionResultReceiver.OnResult(
            onSuccess = { throw IllegalStateException("boom") },
            onFailure = { msg ->
                failureCalls++
                lastError = msg
            },
        )

        // STATUS_SUCCESS triggers onSuccess(), which throws; the catch path must not leave entry 77 behind.
        val intent = Intent(app, SessionResultReceiver::class.java).apply {
            putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_SUCCESS)
            putExtra(PackageInstaller.EXTRA_SESSION_ID, 77)
            putExtra(SessionResultReceiver.KEY_NOTIFY_ID, 1)
        }
        receiver.onReceive(app, intent)

        assertFalse("pending session must be removed before/on exception", SessionResultReceiver.pendingSessions.containsKey(77))
        assertEquals("removed success callback is not re-invoked as failure", 0, failureCalls)
        assertNull(lastError)

        // Distinct sessions & actions must produce distinct PendingIntent request codes.
        val reqA1 = SessionResultReceiver.pendingIntentRequestCode(VENDING_INSTALL_ACTION, 101)
        val reqA2 = SessionResultReceiver.pendingIntentRequestCode(VENDING_INSTALL_ACTION, 102)
        val reqB1 = SessionResultReceiver.pendingIntentRequestCode(VENDING_INSTALL_DELETE_ACTION, 101)
        assertNotEquals(reqA1, reqA2)
        assertNotEquals(reqA1, reqB1)
    }
}
