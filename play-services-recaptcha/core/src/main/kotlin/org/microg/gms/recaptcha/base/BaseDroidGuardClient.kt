/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.recaptcha.base

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import com.google.android.gms.common.api.internal.ConnectionCallbacks
import com.google.android.gms.common.api.internal.OnConnectionFailedListener
import com.google.android.gms.droidguard.DroidGuardClient
import com.google.android.gms.droidguard.DroidGuardHandle
import com.google.android.gms.droidguard.internal.DroidGuardResultsRequest
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import org.microg.gms.droidguard.DroidGuardApiClient
import org.microg.gms.droidguard.DroidGuardResponseFrame
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Called only on the guard's bounded workers. Each open owns one logical connection through
 * MultiConnectionKeeper. The handle disconnects it on close, independently of other callers.
 * Using GoogleApiManager here would permanently cache a client per Options instance and run
 * cold opens inline in onConnected under the manager lock. Only signal readiness there.
 */
internal class BaseDroidGuardClient(
    private val create: (ConnectionCallbacks, OnConnectionFailedListener, Handler) -> DroidGuardApiClient,
) : DroidGuardClient {
    constructor(context: Context) : this({ callbacks, failure, handler ->
        DroidGuardApiClient(context, callbacks, failure, handler)
    })

    private fun open(flow: String, request: DroidGuardResultsRequest?): DroidGuardHandle {
        val trace = DroidGuardResponseFrame.startTrace(flow)
        val options = request ?: DroidGuardResultsRequest()
        val ready = CountDownLatch(1)
        val callbacks = object : ConnectionCallbacks {
            override fun onConnected(connectionHint: Bundle?) = ready.countDown()
            override fun onConnectionSuspended(cause: Int) = ready.countDown()
        }
        val client = create(callbacks, OnConnectionFailedListener { ready.countDown() }, handler)
        try {
            client.connect()
            if (!ready.await(options.timeoutMillis.toLong(), TimeUnit.MILLISECONDS) || !client.isConnected) {
                throw GuardUnavailableException("DroidGuard connection unavailable")
            }
            val handle = client.openHandle(flow, options, trace)
            if (!handle.isOpened) {
                handle.close()
                throw GuardUnavailableException("DroidGuard open failed")
            }
            return handle
        } catch (failure: Throwable) {
            client.abandonConnection()
            throw failure
        }
    }

    override fun init(flow: String, request: DroidGuardResultsRequest?): Task<DroidGuardHandle> =
        Tasks.forResult(open(flow, request))

    override fun getResults(flow: String, data: Map<String, String>?, request: DroidGuardResultsRequest?): Task<String> {
        val handle = open(flow, request)
        return try {
            Tasks.forResult(handle.snapshot(data))
        } finally {
            handle.close()
        }
    }

    companion object {
        // Snapshot and close must stay ordered for a handle, including after a snapshot timeout.
        private val handler by lazy {
            Handler(HandlerThread("RecaptchaBase-DG-handle").apply { start() }.looper)
        }
    }
}
