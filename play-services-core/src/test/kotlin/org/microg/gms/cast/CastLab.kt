/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast

import android.app.Application
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.content.res.Resources
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Parcel
import androidx.mediarouter.media.MediaRouteProviderService
import com.google.android.gms.cast.media.CastMediaRouteProviderService
import org.junit.Assert.fail
import org.microg.gms.cast.protocol.CastConnectionPool
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowNsdManager
import java.lang.reflect.InvocationTargetException
import java.time.Duration
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** Tests have no resources, and some code that is of no interest here insists on having them, e.g. for the name of the speaker of the phone. */
class LabApplication : Application() {
    private val labResources by lazy {
        val real = super.getResources()
        @Suppress("DEPRECATION")
        object : Resources(real.assets, real.displayMetrics, real.configuration) {
            override fun getText(id: Int): CharSequence = try {
                super.getText(id)
            } catch (e: NotFoundException) {
                "#$id"
            }

            override fun getInteger(id: Int): Int = try {
                super.getInteger(id)
            } catch (e: NotFoundException) {
                0
            }
        }
    }

    override fun getResources(): Resources = labResources
}

/** Time on the main thread goes by as it does everywhere else. */
internal class LabClock {
    private var last = System.nanoTime()

    /** Lets everything on the main thread happen that is due. */
    fun pump() {
        val now = System.nanoTime()
        val elapsed = TimeUnit.NANOSECONDS.toMillis(now - last)
        if (elapsed > 0) last = now
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(elapsed))
    }
}

/** Answers as the network would: what is announced is found by everyone who looks for it, and can be resolved. */
internal class LabMdns {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val shadow: ShadowNsdManager = Shadow.extract(context.getSystemService(Context.NSD_SERVICE) as NsdManager)
    private val announced = LinkedHashMap<String, LabDevice>()
    private val told = IdentityHashMap<NsdManager.DiscoveryListener, LinkedHashMap<String, LabDevice>>()
    private val answered = Collections.newSetFromMap(IdentityHashMap<NsdManager.ResolveListener, Boolean>())

    /** Instead of resolving a service, e.g. to fail. Returns whether it did something. */
    var onResolve: (LabDevice, NsdManager.ResolveListener) -> Boolean = { _, _ -> false }

    val isDiscovering: Boolean
        get() = shadow.getDiscoveryListeners(SERVICE_TYPE).orEmpty().isNotEmpty()
    val isMulticastLockHeld: Boolean
        get() = shadowOf(context.getSystemService(Context.WIFI_SERVICE) as WifiManager).activeLockCount > 0

    fun announce(vararg devices: LabDevice) = devices.forEach { announced[it.serviceName] = it }

    fun withdraw(vararg devices: LabDevice) = devices.forEach { announced.remove(it.serviceName) }

    fun pump() {
        for (listener in shadow.getDiscoveryListeners(SERVICE_TYPE).orEmpty().toList()) {
            val known = told.getOrPut(listener) { LinkedHashMap() }
            for (device in known.values.toList()) if (announced[device.serviceName] != device) {
                known.remove(device.serviceName)
                listener.onServiceLost(NsdServiceInfo().apply { serviceName = device.serviceName; serviceType = SERVICE_TYPE })
            }
            for (device in announced.values.toList()) if (known.put(device.serviceName, device) == null) {
                listener.onServiceFound(NsdServiceInfo().apply { serviceName = device.serviceName; serviceType = SERVICE_TYPE })
            }
        }
        for (device in announced.values.toList()) for (listener in resolveListeners(device)) {
            if (answered.add(listener) && !onResolve(device, listener)) listener.onServiceResolved(device.service())
        }
    }

    private fun resolveListeners(device: LabDevice): List<NsdManager.ResolveListener> =
        shadow.getResolveListeners(NsdServiceInfo().apply { serviceName = device.serviceName; serviceType = SERVICE_TYPE }).orEmpty().toList()

    companion object {
        const val SERVICE_TYPE = "_googlecast._tcp."
    }
}

/**
 * A binder as it looks from another process: everything that goes through it is written to a [Parcel] and read again, as both sides
 * don't notice that the other one is in the same process.
 */
internal open class RemoteBinder(private val target: IBinder) : Binder() {
    private val death = CopyOnWriteArrayList<IBinder.DeathRecipient>()

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean = try {
        // Robolectric would hide failures, as it happens to callers in another process
        ON_TRANSACT.invoke(target, code, data, reply, flags) as Boolean
    } catch (e: InvocationTargetException) {
        failures.add(e.targetException)
        throw e.targetException
    }

    override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {
        death.add(recipient)
    }

    override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean = death.remove(recipient)

    /** The process this belongs to ends. */
    open fun die() = death.forEach { it.binderDied() }

    companion object {
        private val ON_TRANSACT = Binder::class.java.getDeclaredMethod(
            "onTransact", Int::class.javaPrimitiveType, Parcel::class.java, Parcel::class.java, Int::class.javaPrimitiveType
        ).apply { isAccessible = true }

        /** What went wrong in calls from other processes. */
        val failures = CopyOnWriteArrayList<Throwable>()
    }
}

/** A [Messenger] as it looks from another process, and its replies as well. */
internal class RemoteMessenger(private val target: IBinder) : RemoteBinder(target) {
    private val replies = HashMap<IBinder, RemoteMessenger>()

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code != FIRST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags)
        data.enforceInterface("android.os.IMessenger")
        val message = if (data.readInt() != 0) Message.CREATOR.createFromParcel(data) else return true
        message.replyTo = message.replyTo?.let { replyTo -> Messenger(replies.getOrPut(replyTo.binder) { RemoteMessenger(replyTo.binder) }) }
        Messenger(target).send(message)
        return true
    }

    /** The processes of everyone who wanted to have a reply end. */
    override fun die() {
        replies.values.forEach { it.death() }
        replies.clear()
    }

    private fun death() = super.die()
}

/** GMS as apps see it: its media route provider and its Cast services. */
internal class LabGms {
    private val context: Application = RuntimeEnvironment.getApplication()
    private val services = ArrayList<ServiceController<*>>()
    val pool: CastConnectionPool
        get() = CastConnectionPool.getInstance(context)

    private lateinit var providerMessenger: RemoteMessenger

    /** What apps get for binding to the service. */
    lateinit var controllerService: IBinder
        private set
    lateinit var firstPartyService: IBinder
        private set

    fun install() {
        val provider = ComponentName(GMS, CastMediaRouteProviderService::class.java.name)
        shadowOf(context.packageManager).addResolveInfoForIntent(Intent(MediaRouteProviderService.SERVICE_INTERFACE), ResolveInfo().apply {
            serviceInfo = ServiceInfo().apply {
                packageName = provider.packageName
                name = provider.className
                applicationInfo = ApplicationInfo(context.applicationInfo).apply { packageName = GMS }
            }
        })
        val bindProvider = Intent(MediaRouteProviderService.SERVICE_INTERFACE).setComponent(provider)
        providerMessenger = RemoteMessenger(start(CastMediaRouteProviderService::class.java).onBind(bindProvider)!!)
        shadowOf(context).setComponentNameAndServiceForBindServiceForIntent(bindProvider, provider, providerMessenger)

        controllerService = start(CastDeviceControllerService::class.java).onBind(Intent("com.google.android.gms.cast.service.BIND_CAST_DEVICE_CONTROLLER_SERVICE"))!!
        firstPartyService = start(CastFirstPartyService::class.java).onBind(Intent("com.google.android.gms.cast.firstparty.START"))!!
    }

    private fun <T : Service> start(service: Class<T>): T = Robolectric.buildService(service).create().also { services += it }.get()

    /** The process that uses the media route provider ends. */
    fun routerDies() = providerMessenger.die()

    fun destroy() = services.forEach { it.destroy() }

    private companion object {
        private const val GMS = "com.google.android.gms"
    }
}

/** Everything at once. Everything that is not a receiver runs on the main thread of the test, see [await]. */
internal class CastLab {
    val clock = LabClock()
    val mdns = LabMdns()
    val gms = LabGms()

    fun pump() {
        mdns.pump()
        clock.pump()
    }

    fun await(what: String, state: () -> Any? = { "" }, timeoutMs: Long = 15_000, block: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (true) {
            pump()
            if (block()) return
            if (System.nanoTime() > deadline) fail("Timeout waiting for $what: ${state()}")
            Thread.sleep(10)
        }
    }

    /** Lets time pass, as it would on a device. */
    fun pass(ms: Long) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms)
        while (System.nanoTime() < deadline) {
            pump()
            Thread.sleep(10)
        }
    }
}
