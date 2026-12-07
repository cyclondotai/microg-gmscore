/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.constellation

import android.content.Context
import android.content.SharedPreferences
import android.os.Binder
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.google.android.gms.common.api.ApiMetadata
import org.junit.Assert.fail
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.io.IOException
import java.util.UUID

/** A fresh preferences file per call, so tests never share state. */
internal fun testPrefs(): SharedPreferences =
    RuntimeEnvironment.getApplication().getSharedPreferences("constellation-test-${UUID.randomUUID()}", Context.MODE_PRIVATE)

/** Registers with a counter instead of Google, returning `<appid>:token-<sender>-<n>` like register3. */
internal class FakeRegistrar(var checkinAndroidId: Long = 4242L) : IidRegistrar {
    val registrations = mutableListOf<Pair<String, Map<String, String>>>()
    var gcmInGmsToken: String? = null
    var failure: IOException? = null

    override suspend fun androidId(): Long = checkinAndroidId

    override suspend fun register(sender: String, extras: Map<String, String>): String {
        failure?.let { throw it }
        registrations += sender to extras
        return "${extras["appid"]}:token-$sender-${registrations.size}"
    }

    override fun gcmInGmsToken(sender: String, androidId: Long): String? =
        gcmInGmsToken?.takeIf { sender == ConstellationProjects.READ_ONLY.toString() }
}

/** A lifecycle that is already resumed, for the binder implementations' coroutine scope. */
internal fun resumedLifecycle(): Lifecycle {
    val owner = object : LifecycleOwner {
        val registry = LifecycleRegistry.createUnsafe(this)
        override val lifecycle: Lifecycle get() = registry
    }
    owner.registry.currentState = Lifecycle.State.RESUMED
    return owner.lifecycle
}

/** Runs the main looper until [condition] holds; work hops to Dispatchers.IO and back. */
internal fun awaitOnMain(condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + 20_000
    while (!condition()) {
        shadowOf(Looper.getMainLooper()).idle()
        if (condition()) return
        if (System.currentTimeMillis() > deadline) fail("Timed out waiting for the binder callback")
        Thread.sleep(5)
    }
}

/**
 * Stands in for a remote binder: the AIDL proxy writes through it, so tests see the transaction code and parcel the
 * other process would receive. The parcel is then delivered to [target].
 */
internal class TapBinder(private val target: IBinder) : Binder() {
    val codes = mutableListOf<Int>()
    var lastData: ByteArray? = null

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        codes += code
        lastData = data.marshall()
        data.setDataPosition(0)
        return target.transact(code, data, reply, flags)
    }
}

internal fun Parcel.writeApiMetadata() {
    writeInt(1)
    ApiMetadata.DEFAULT.writeToParcel(this, 0)
}

/** Sends one transaction the way a client in another process does. */
internal fun transact(binder: IBinder, descriptor: String, code: Int, write: Parcel.() -> Unit) {
    val data = Parcel.obtain()
    val reply = Parcel.obtain()
    try {
        data.writeInterfaceToken(descriptor)
        data.write()
        data.setDataPosition(0)
        binder.transact(code, data, reply, 0) // Messages calls synchronously (transactAndReadException)
    } finally {
        data.recycle()
        reply.recycle()
    }
}

internal const val CONSTELLATION_DESCRIPTOR = "com.google.android.gms.constellation.internal.IConstellationApiService"
internal const val CONSTELLATION_CALLBACKS_DESCRIPTOR = "com.google.android.gms.constellation.internal.IConstellationCallbacks"
internal const val ASTERISM_DESCRIPTOR = "com.google.android.gms.asterism.internal.IAsterismApiService"
internal const val ASTERISM_CALLBACKS_DESCRIPTOR = "com.google.android.gms.asterism.internal.IAsterismCallbacks"
