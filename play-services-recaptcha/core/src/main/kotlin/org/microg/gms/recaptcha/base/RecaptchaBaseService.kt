/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.recaptcha.base

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.RemoteException
import android.util.Log
import com.google.android.gms.common.Feature
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.internal.ConnectionInfo
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.internal.IGmsCallbacks
import com.google.android.gms.recaptchabase.ExecuteRequest
import com.google.android.gms.recaptchabase.InitRequest
import com.google.android.gms.recaptchabase.internal.IRecaptchaBaseCallbacks
import com.google.android.gms.recaptchabase.internal.IRecaptchaBaseService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.microg.gms.BaseService
import org.microg.gms.common.GmsService
import org.microg.gms.common.PackageUtils
import org.microg.gms.utils.warnOnTransactionIssues

private const val TAG = "RecaptchaBase"

// The broker has no per-connection close. Bound retained state, without a timer or a limit on active sessions.
internal const val MAX_IDLE_SESSIONS_PER_UID = 8

/** Features Play services advertises for reCAPTCHA Base; the client SDK checks these exact names. */
internal val RECAPTCHA_BASE_FEATURES = arrayOf(
    Feature("INIT", 1),
    Feature("EXECUTE", 1),
)

/**
 * reCAPTCHA Base (Play services service 380). Each connection is bound to the package and UID the broker verified, and
 * produces DroidGuard results for that package only.
 */
class RecaptchaBaseService : BaseService(TAG, GmsService.RECAPTCHABASE) {
    /** Host tests replace this before the first request; production always uses microG's DroidGuard runtime. */
    internal var guardFactory: () -> RecaptchaBaseGuard = { DroidGuardRecaptchaBaseGuard(this) }
    private val guard by lazy { guardFactory() }

    // Requests arrive on binder threads, where Lifecycle APIs (addObserver, lifecycleScope's first use) must not be called;
    // the service owns its scope and connections and closes them in onDestroy instead.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val connections = HashSet<Connection>()
    private val idleByUid = HashMap<Int, LinkedHashSet<Connection>>()
    private var destroyed = false

    /**
     * The SDK can keep this endpoint indefinitely, even after its idle session leaves the cache. A later request then
     * gets a fresh session for the same verified identity. A dead client's session stays closed. Only eviction clears
     * [current]. Access to current and the dispatch counts is guarded by [connections].
     */
    private inner class Endpoint(val uid: Int, val packageName: String, val client: IBinder) {
        var current: Connection? = null

        // Serialize creation only for this endpoint. Do not link a death recipient under the registry lock.
        @Synchronized
        fun acquire(): Connection {
            synchronized(connections) {
                current?.let {
                    removeIdle(it)
                    it.dispatches++
                    return it
                }
            }
            val connection = Connection(this)
            synchronized(connections) { current = connection }
            register(connection)
            return connection
        }

        fun dispatch(request: (RecaptchaBaseSession) -> Unit) {
            val connection = acquire()
            try {
                request(connection.session)
            } finally {
                checkIdle(connection, endDispatch = true)
            }
        }
    }

    private inner class Connection(val endpoint: Endpoint) : IBinder.DeathRecipient {
        val client get() = endpoint.client
        val session = RecaptchaBaseSession(endpoint.packageName, guard, scope, onIdle = { checkIdle(this) })
        // A pin covers delivery and the interval between selecting a session and recording the asynchronous request.
        var dispatches = 1

        override fun binderDied() {
            retire(this)
        }

        fun unlink() {
            try {
                client.unlinkToDeath(this, 0)
            } catch (e: NoSuchElementException) {
                // Never linked, or already unlinked.
            }
        }
    }

    internal val openSessionCount: Int get() = synchronized(connections) { connections.size }

    override fun handleServiceRequest(callback: IGmsCallbacks, request: GetServiceRequest, service: GmsService) {
        // Both are read on the broker's binder thread, before anything asynchronous happens.
        val callingUid = Binder.getCallingUid()
        val packageName = PackageUtils.getAndCheckCallingPackage(this, request.packageName)
        if (packageName == null) {
            Log.w(TAG, "No package for calling UID $callingUid")
            callback.onPostInitComplete(CommonStatusCodes.DEVELOPER_ERROR, null, null)
            return
        }
        val endpoint = Endpoint(callingUid, packageName, callback.asBinder())
        val connection = endpoint.acquire()
        try {
            callback.onPostInitCompleteWithConnectionInfo(
                CommonStatusCodes.SUCCESS,
                RecaptchaBaseServiceImpl(endpoint::dispatch, callingUid),
                ConnectionInfo().apply { features = RECAPTCHA_BASE_FEATURES }
            )
        } catch (e: Exception) {
            // The client never received this session, so nothing else can use or close it.
            retire(connection)
            throw e
        } finally {
            checkIdle(connection, endDispatch = true)
        }
    }

    /** Called with the registry lock held. A busy connection never occupies an idle slot. */
    private fun removeIdle(connection: Connection) {
        val uid = connection.endpoint.uid
        val idle = idleByUid[uid] ?: return
        idle.remove(connection)
        if (idle.isEmpty()) idleByUid.remove(uid)
    }

    /** Dispatch and async work can finish in either order. Only the last one returns the session to the idle set. */
    private fun checkIdle(connection: Connection, endDispatch: Boolean = false) {
        val evicted = synchronized(connections) {
            if (endDispatch) connection.dispatches--
            if (connection !in connections || connection.dispatches != 0 || connection.session.inFlightCount != 0) return
            val idle = idleByUid.getOrPut(connection.endpoint.uid) { LinkedHashSet() }
            idle.add(connection)
            if (idle.size <= MAX_IDLE_SESSIONS_PER_UID) return
            idle.first().also {
                idle.remove(it)
                connections.remove(it)
                it.endpoint.current = null
            }
        }
        // A racing request may already have created a new session. Only unlink and close the evicted generation.
        evicted.unlink()
        evicted.session.close()
    }

    private fun register(connection: Connection) {
        val registered = synchronized(connections) { !destroyed && connections.add(connection) }
        if (!registered) {
            connection.session.close()
            return
        }
        try {
            connection.client.linkToDeath(connection, 0)
        } catch (e: RemoteException) {
            retire(connection)
            return
        }
        // onDestroy may have taken the connection between registering and linking; it closed the session but could not
        // unlink a recipient that was not linked yet.
        val stillOpen = synchronized(connections) { connection in connections }
        if (!stillOpen) connection.unlink()
    }

    /** Removes [connection] and closes its session, once: client death, delivery failure and onDestroy each try. */
    private fun retire(connection: Connection) {
        synchronized(connections) {
            if (!connections.remove(connection)) return
            removeIdle(connection)
        }
        connection.unlink()
        connection.session.close()
    }

    override fun onDestroy() {
        val open = synchronized(connections) {
            destroyed = true
            idleByUid.clear()
            connections.toList().also { connections.clear() }
        }
        open.forEach {
            it.unlink()
            it.session.close()
        }
        scope.cancel()
        super.onDestroy()
    }
}

/**
 * The binder handed to one verified caller. Every transaction must come from [boundUid]; another UID that obtains this
 * binder is refused with a [SecurityException] before any request is read into the session.
 */
internal class RecaptchaBaseServiceImpl(
    private val dispatch: ((RecaptchaBaseSession) -> Unit) -> Unit,
    private val boundUid: Int,
    private val callingUid: () -> Int = Binder::getCallingUid,
) : IRecaptchaBaseService.Stub() {

    internal constructor(
        session: RecaptchaBaseSession,
        boundUid: Int,
        callingUid: () -> Int = Binder::getCallingUid,
    ) : this({ request -> request(session) }, boundUid, callingUid)

    override fun init(callbacks: IRecaptchaBaseCallbacks?, request: InitRequest?) {
        checkCaller()
        requireNotNull(callbacks) { "callbacks required" }
        dispatch { it.init(callbacks) }
    }

    override fun execute(callbacks: IRecaptchaBaseCallbacks?, request: ExecuteRequest?) {
        checkCaller()
        requireNotNull(callbacks) { "callbacks required" }
        dispatch { it.execute(callbacks, request?.nonce, request?.executeId) }
    }

    private fun checkCaller() {
        val uid = callingUid()
        if (uid != boundUid) {
            Log.w(TAG, "UID $uid used a reCAPTCHA Base connection of UID $boundUid")
            throw SecurityException("reCAPTCHA Base connection belongs to another caller")
        }
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean =
        warnOnTransactionIssues(code, reply, flags, TAG) { super.onTransact(code, data, reply, flags) }
}
