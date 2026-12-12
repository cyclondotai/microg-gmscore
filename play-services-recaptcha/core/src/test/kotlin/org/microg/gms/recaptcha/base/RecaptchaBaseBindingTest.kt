/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.recaptcha.base

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.common.GmsService
import org.microg.gms.common.MultiConnectionKeeper
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Two Base workers can open separate clients on the same cold DroidGuard binding. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class RecaptchaBaseBindingTest {
    private val application: Context = RuntimeEnvironment.getApplication()
    private val action = GmsService.DROID_GUARD.ACTION
    private val component = ComponentName(application.packageName, "org.microg.gms.droidguard.core.DroidGuardService")

    private class Client(
        private val disconnected: () -> Unit = {},
        private val connected: () -> Unit = {},
    ) : ServiceConnection {
        val binders = mutableListOf<IBinder>()
        var disconnects = 0

        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            binders += service
            connected()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            disconnects++
            disconnected()
        }
    }

    private val bindings = mutableSetOf<ServiceConnection>()
    private val keeper by lazy {
        val pm = shadowOf(application.packageManager)
        pm.addServiceIfNotPresent(component)
        pm.addIntentFilterForService(component, IntentFilter(action))
        val context = object : ContextWrapper(application) {
            override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
                assertTrue("duplicate Android binding", bindings.add(conn))
                return true
            }

            override fun unbindService(conn: ServiceConnection) {
                assertTrue(bindings.remove(conn))
            }
        }
        MultiConnectionKeeper(context)
    }

    @Test
    fun secondOpenDuringFirstConnectionCallbackGetsTheSameBinderOnce() {
        val worker = Executors.newSingleThreadExecutor()
        val second = Client()
        val first = Client {
            // Register after iteration reached its last listener, before that callback returns.
            assertTrue(worker.submit<Boolean> { keeper.bind(action, second) }.get(5, TimeUnit.SECONDS))
        }
        try {
            assertTrue(keeper.bind(action, first))
            val binder = Binder()
            bindings.single().onServiceConnected(component, binder)
            assertEquals(listOf(binder), first.binders)
            assertEquals(listOf(binder), second.binders)
            keeper.unbind(action, first)
            assertEquals(1, bindings.size)
            keeper.unbind(action, second)
            assertTrue(bindings.isEmpty())
            assertEquals(1, first.disconnects)
            assertEquals(1, second.disconnects)
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    fun lastClientCanReleaseTheBindingWhileServiceIsDisconnected() {
        val first = Client()
        assertTrue(keeper.bind(action, first))
        bindings.single().onServiceConnected(component, Binder())
        bindings.single().onServiceDisconnected(component)
        keeper.unbind(action, first)
        assertTrue(bindings.isEmpty())
        assertEquals(1, first.disconnects)
    }

    @Test
    fun warmClientSeesCurrentBinderAndClientJoiningDuringDisconnectWaitsForReconnect() {
        val late = Client()
        val first = Client(disconnected = {
            if (late.binders.isEmpty()) assertTrue(keeper.bind(action, late))
        })
        val warm = Client()
        assertTrue(keeper.bind(action, first))
        val original = Binder()
        bindings.single().onServiceConnected(component, original)
        assertTrue(keeper.bind(action, warm))
        assertEquals(listOf(original), warm.binders)
        keeper.unbind(action, warm)

        bindings.single().onServiceDisconnected(component)
        assertTrue(late.binders.isEmpty())
        val replacement = Binder()
        bindings.single().onServiceConnected(component, replacement)
        assertEquals(listOf(original, replacement), first.binders)
        assertEquals(listOf(replacement), late.binders)
        assertEquals(listOf(original), warm.binders)
        assertEquals(1, first.disconnects)
        assertEquals(0, late.disconnects)
        assertEquals(1, warm.disconnects)
        keeper.unbind(action, first)
        keeper.unbind(action, late)
        assertTrue(bindings.isEmpty())
    }
}
