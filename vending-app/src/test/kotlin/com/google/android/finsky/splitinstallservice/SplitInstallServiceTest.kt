/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.finsky.splitinstallservice

import android.os.Bundle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.google.android.play.core.splitinstall.protocol.ISplitInstallServiceCallback
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.vending.billing.core.AuthData
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class SplitInstallServiceTest {

    @Before
    fun setUp() {
        SplitInstallManager.resetStateForTests()
    }

    private class RecordingCallback(private val eventLog: MutableList<String> = mutableListOf()) : ISplitInstallServiceCallback.Stub() {
        var startedSessionId: Int? = null
        var errorCode: Int? = null
        var sessionStateId: Int? = null
        var sessionStateBundle: Bundle? = null
        var sessionStatesList: List<Bundle>? = null

        override fun onStartInstall(status: Int, bundle: Bundle) {
            startedSessionId = status
            eventLog.add("onStartInstall:$status")
        }

        override fun onInstallCompleted(status: Int, bundle: Bundle) = Unit
        override fun onCancelInstall(status: Int, bundle: Bundle) = Unit
        override fun onGetSessionState(status: Int, bundle: Bundle) {
            sessionStateId = status
            sessionStateBundle = bundle
        }

        override fun onError(bundle: Bundle) {
            errorCode = bundle.getInt(KEY_ERROR_CODE)
            eventLog.add("onError:$errorCode")
        }

        override fun onGetSessionStates(list: MutableList<Bundle>) {
            sessionStatesList = list.toList()
        }

        override fun onDeferredUninstall(bundle: Bundle) = Unit
        override fun onDeferredInstall(bundle: Bundle) = Unit
        override fun onDeferredLanguageInstall(bundle: Bundle) = Unit
        override fun onDeferredLanguageUninstall(bundle: Bundle) = Unit
    }

    private fun activeLifecycle(): Lifecycle {
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this)
            override val lifecycle: Lifecycle get() = registry
        }
        owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        return owner.lifecycle
    }

    private fun moduleBundle(name: String): Bundle = Bundle().apply { putString(KEY_MODULE_NAME, name) }
    private fun languageBundle(tag: String): Bundle = Bundle().apply { putString(KEY_LANGUAGE, tag) }

    @Test
    fun startInstallReturnsNonzeroSessionIdBeforePublishingTerminalBroadcastAndSupportsStateQueries() {
        val app = RuntimeEnvironment.getApplication()
        val targetPkg = "com.google.android.googlequicksearchbox"
        val installedSplits = mutableSetOf<String>()
        val events = mutableListOf<String>()
        var broadcastedBundle: Bundle? = null

        val manager = SplitInstallManager(
            context = app,
            packageStateProvider = { _, _ -> InstalledPackageState(versionCode = 100L, splitNames = installedSplits.toSet()) },
            authProvider = { AuthData("owner@example.com", "tok", "1234", "cons") },
            deliveryProvider = { _, pkg, _, _, requested ->
                requested.map { PackageComponent(pkg, it, "https://example.invalid/$it", 1024L) }
            },
            networkInstaller = { _, _, components, _ ->
                components.forEach { installedSplits.add(it.componentName) }
            },
            stateBroadcaster = { _, _, bundle ->
                broadcastedBundle = bundle
                events.add("broadcast:${bundle.getInt(KEY_SESSION_ID)}:${bundle.getInt(KEY_STATUS)}")
            },
        )
        val callback = RecordingCallback(events)
        val service = SplitInstallServiceImpl(
            installManager = manager,
            context = app,
            lifecycle = activeLifecycle(),
            isSplitInstallEnabled = { true },
            resolveCallingPackage = { _, target -> target },
        )

        service.startInstall(targetPkg, listOf(moduleBundle("tclib_native_feature_module")), Bundle(), callback)
        ShadowLooper.idleMainLooper()

        val sessionId = callback.startedSessionId!!
        assertTrue("newly downloaded work must allocate a nonzero sessionId", sessionId > 0)
        assertNull(callback.errorCode)
        assertEquals(sessionId, broadcastedBundle?.getInt(KEY_SESSION_ID))
        assertEquals(SPLIT_INSTALL_STATUS_INSTALLED, broadcastedBundle?.getInt(KEY_STATUS))
        assertEquals(
            listOf("onStartInstall:$sessionId", "broadcast:$sessionId:$SPLIT_INSTALL_STATUS_INSTALLED"),
            events,
        )

        // getSessionState and getSessionStates return the same session for the owning package.
        val stateCb = RecordingCallback()
        service.getSessionState(targetPkg, sessionId, stateCb)
        ShadowLooper.idleMainLooper()
        assertEquals(sessionId, stateCb.sessionStateId)
        assertEquals(SPLIT_INSTALL_STATUS_INSTALLED, stateCb.sessionStateBundle?.getInt(KEY_STATUS))

        val statesCb = RecordingCallback()
        service.getSessionStates(targetPkg, statesCb)
        ShadowLooper.idleMainLooper()
        assertEquals(1, statesCb.sessionStatesList?.size)
        assertEquals(sessionId, statesCb.sessionStatesList?.first()?.getInt(KEY_SESSION_ID))

        // Another package cannot read this package's session.
        val otherPkgCb = RecordingCallback()
        service.getSessionState("com.other.app", sessionId, otherPkgCb)
        ShadowLooper.idleMainLooper()
        assertEquals(SPLIT_INSTALL_ERROR_SESSION_NOT_FOUND, otherPkgCb.errorCode)
    }

    @Test
    fun startInstallReturnsZeroWithoutBroadcastWhenSplitsAlreadyInstalled() {
        val app = RuntimeEnvironment.getApplication()
        var broadcastCount = 0
        val manager = SplitInstallManager(
            context = app,
            packageStateProvider = { _, _ ->
                InstalledPackageState(versionCode = 100L, splitNames = setOf("tclib_native_feature_module"))
            },
            authProvider = { error("must not fetch auth when already installed") },
            deliveryProvider = { _, _, _, _, _ -> error("must not query Play when already installed") },
            networkInstaller = { _, _, _, _ -> error("must not download when already installed") },
            stateBroadcaster = { _, _, _ -> broadcastCount++ },
        )
        val callback = RecordingCallback()
        val service = SplitInstallServiceImpl(
            installManager = manager,
            context = app,
            lifecycle = activeLifecycle(),
            isSplitInstallEnabled = { true },
            resolveCallingPackage = { _, target -> target },
        )

        service.startInstall("com.google.android.googlequicksearchbox", listOf(moduleBundle("tclib_native_feature_module")), Bundle(), callback)
        ShadowLooper.idleMainLooper()

        assertEquals(0, callback.startedSessionId)
        assertNull(callback.errorCode)
        assertEquals(0, broadcastCount)
    }

    @Test
    fun startInstallReportsPlayCoreErrorWhenSplitInstallFlowFails() {
        val app = RuntimeEnvironment.getApplication()
        val callback = RecordingCallback()
        val service = SplitInstallServiceImpl(
            installManager = SplitInstallManager(app),
            context = app,
            lifecycle = activeLifecycle(),
            isSplitInstallEnabled = { true },
            resolveCallingPackage = { _, target -> target },
            runSplitInstall = { _, _ -> SplitInstallOutcome.Failed(SPLIT_INSTALL_ERROR_INTERNAL) },
        )

        service.startInstall("com.google.android.googlequicksearchbox", listOf(moduleBundle("tclib_native_feature_module")), Bundle(), callback)
        ShadowLooper.idleMainLooper()

        assertNull(callback.startedSessionId)
        assertEquals(SPLIT_INSTALL_ERROR_INTERNAL, callback.errorCode)
    }

    @Test
    fun startInstallReportsApiNotAvailableWhenDisabled() {
        val app = RuntimeEnvironment.getApplication()
        val callback = RecordingCallback()
        val service = SplitInstallServiceImpl(
            installManager = SplitInstallManager(app),
            context = app,
            lifecycle = activeLifecycle(),
            isSplitInstallEnabled = { false },
            resolveCallingPackage = { _, target -> target },
            runSplitInstall = { _, _ -> error("must not run when disabled") },
        )

        service.startInstall("com.google.android.googlequicksearchbox", listOf(moduleBundle("tclib_native_feature_module")), Bundle(), callback)
        ShadowLooper.idleMainLooper()

        assertNull(callback.startedSessionId)
        assertEquals(SPLIT_INSTALL_ERROR_API_NOT_AVAILABLE, callback.errorCode)
    }

    @Test
    fun partialDeliveryIsRejectedInsteadOfReportedComplete() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        var installerCalled = false
        val manager = SplitInstallManager(
            context = app,
            packageStateProvider = { _, _ -> InstalledPackageState(versionCode = 100L, splitNames = emptySet()) },
            authProvider = { AuthData("owner@example.com", "tok", "1234", "cons") },
            deliveryProvider = { _, pkg, _, _, _ ->
                // Caller requested [mod_a, mod_b], but server only returned mod_a.
                listOf(PackageComponent(pkg, "mod_a", "https://example.invalid/mod_a", 512L))
            },
            networkInstaller = { _, _, _, _ -> installerCalled = true },
        )

        val outcome = manager.splitInstallFlow(
            "com.example.app",
            listOf(moduleBundle("mod_a"), moduleBundle("mod_b")),
        )

        assertEquals(SplitInstallOutcome.Failed(SPLIT_INSTALL_ERROR_INTERNAL), outcome)
        assertEquals(false, installerCalled)
    }

    @Test
    fun duplicateAndOverlappingInFlightRequestsJoinCleanlyWithoutSpuriousErrors() {
        val app = RuntimeEnvironment.getApplication()
        val installedSplits = mutableSetOf<String>()
        val deliveryCalls = AtomicInteger(0)
        val firstStarted = CountDownLatch(1)
        val allThreeChecked = CountDownLatch(3)
        val releaseFirst = CompletableDeferred<Unit>()

        val manager = SplitInstallManager(
            context = app,
            packageStateProvider = { _, _ ->
                allThreeChecked.countDown()
                synchronized(installedSplits) {
                    InstalledPackageState(versionCode = 100L, splitNames = installedSplits.toSet())
                }
            },
            authProvider = { AuthData("owner@example.com", "tok", "1234", "cons") },
            deliveryProvider = { _, pkg, _, _, requested ->
                deliveryCalls.incrementAndGet()
                requested.map { PackageComponent(pkg, it, "https://example.invalid/$it", 256L) }
            },
            networkInstaller = { _, _, components, _ ->
                if (components.any { it.componentName == "mod_a" }) {
                    firstStarted.countDown()
                    releaseFirst.await()
                }
                synchronized(installedSplits) {
                    components.forEach { installedSplits.add(it.componentName) }
                }
            },
        )

        val first = CompletableFuture.supplyAsync {
            runBlocking { manager.splitInstallFlow("com.example.app", listOf(moduleBundle("mod_a"))) }
        }
        assertTrue(firstStarted.await(5, TimeUnit.SECONDS))

        // Duplicate request for the exact same in-flight module joins the first result.
        val duplicate = CompletableFuture.supplyAsync {
            runBlocking { manager.splitInstallFlow("com.example.app", listOf(moduleBundle("mod_a"))) }
        }
        // Overlapping request for [mod_a, mod_b] waits for mod_a, then downloads only mod_b.
        val overlapping = CompletableFuture.supplyAsync {
            runBlocking { manager.splitInstallFlow("com.example.app", listOf(moduleBundle("mod_a"), moduleBundle("mod_b"))) }
        }

        assertTrue(allThreeChecked.await(5, TimeUnit.SECONDS))
        releaseFirst.complete(Unit)

        val firstOutcome = first.get(5, TimeUnit.SECONDS) as SplitInstallOutcome.Installed
        val duplicateOutcome = duplicate.get(5, TimeUnit.SECONDS) as SplitInstallOutcome.Installed
        val overlappingOutcome = overlapping.get(5, TimeUnit.SECONDS) as SplitInstallOutcome.Installed

        assertEquals(firstOutcome.sessionId, duplicateOutcome.sessionId)
        assertTrue(overlappingOutcome.sessionId > firstOutcome.sessionId)
        assertEquals(2, deliveryCalls.get())
        assertTrue(synchronized(installedSplits) { installedSplits.containsAll(listOf("mod_a", "mod_b")) })
    }

    @Test
    fun networkFailureMapsToNetworkErrorAndMissingPostInstallSplitFails() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val networkFailManager = SplitInstallManager(
            context = app,
            packageStateProvider = { _, _ -> InstalledPackageState(versionCode = 100L, splitNames = emptySet()) },
            authProvider = { AuthData("owner@example.com", "tok", "1234", "cons") },
            deliveryProvider = { _, _, _, _, _ -> throw IOException("offline") },
        )
        assertEquals(
            SplitInstallOutcome.Failed(SPLIT_INSTALL_ERROR_NETWORK_ERROR),
            networkFailManager.splitInstallFlow("com.example.app", listOf(moduleBundle("mod_a"))),
        )

        // PackageManager never reflects the installed split after commit -> fail instead of claiming installed.
        val verifyFailManager = SplitInstallManager(
            context = app,
            packageStateProvider = { _, _ -> InstalledPackageState(versionCode = 100L, splitNames = emptySet()) },
            authProvider = { AuthData("owner@example.com", "tok", "1234", "cons") },
            deliveryProvider = { _, pkg, _, _, requested ->
                requested.map { PackageComponent(pkg, it, "https://example.invalid/$it", 256L) }
            },
            networkInstaller = { _, _, _, _ -> /* does not add split */ },
        )
        assertEquals(
            SplitInstallOutcome.Failed(SPLIT_INSTALL_ERROR_INTERNAL),
            verifyFailManager.splitInstallFlow("com.example.app", listOf(moduleBundle("mod_a"))),
        )
    }

    @Test
    fun regionalLanguageTagsMatchBaseLanguageSplitsForAlreadyInstalledDeliveryAndMixedRequests() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val installedSplits = mutableSetOf("config.en")
        val requestedToPlay = mutableListOf<List<String>>()

        val manager = SplitInstallManager(
            context = app,
            packageStateProvider = { _, _ -> InstalledPackageState(versionCode = 100L, splitNames = installedSplits.toSet()) },
            authProvider = { AuthData("owner@example.com", "tok", "1234", "cons") },
            deliveryProvider = { _, pkg, _, _, requested ->
                requestedToPlay.add(requested)
                requested.map { req ->
                    // Bundletool delivers regional requests like config.pt-BR under base split config.pt.
                    val deliveredName = if (req == "config.pt-BR") "config.pt" else req
                    PackageComponent(pkg, deliveredName, "https://example.invalid/$deliveredName", 512L)
                }
            },
            networkInstaller = { _, _, components, _ ->
                components.forEach { installedSplits.add(it.componentName) }
            },
        )

        // 1. Already-installed config.en satisfies regional en-US without hitting Play.
        val already = manager.splitInstallFlow("com.example.app", listOf(languageBundle("en-US")))
        assertEquals(SplitInstallOutcome.AlreadyInstalled, already)
        assertTrue(requestedToPlay.isEmpty())

        // 2. Regional pt-BR matches delivered config.pt and succeeds.
        val ptResult = manager.splitInstallFlow("com.example.app", listOf(languageBundle("pt-BR")))
        assertTrue(ptResult is SplitInstallOutcome.Installed)
        assertTrue("config.pt" in installedSplits)

        // 3. Mixed request [en-US, mod_a] skips already-installed en-US and installs only mod_a.
        val mixedResult = manager.splitInstallFlow(
            "com.example.app",
            listOf(languageBundle("en-US"), moduleBundle("mod_a")),
        )
        assertTrue(mixedResult is SplitInstallOutcome.Installed)
        assertEquals(listOf("mod_a"), requestedToPlay.last())
    }
}
