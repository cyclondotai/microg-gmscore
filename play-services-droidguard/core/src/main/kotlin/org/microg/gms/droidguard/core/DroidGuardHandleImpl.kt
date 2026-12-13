// Modified by Cyclon in 2026: reports initialization state and closes replaced or failed runtimes.
/*
 * SPDX-FileCopyrightText: 2021 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.droidguard.core

import android.annotation.SuppressLint
import android.content.Context
import android.os.ConditionVariable
import android.os.ParcelFileDescriptor
import android.os.Parcelable
import android.util.Log
import com.google.android.gms.droidguard.internal.DroidGuardInitReply
import com.google.android.gms.droidguard.internal.DroidGuardResultsRequest
import com.google.android.gms.droidguard.internal.IDroidGuardHandle
import org.microg.gms.droidguard.BytesException
import org.microg.gms.droidguard.DroidGuardHandleImpl as ClientHandle
import org.microg.gms.droidguard.GuardCallback
import org.microg.gms.droidguard.HandleProxy
import java.io.FileNotFoundException

class DroidGuardHandleImpl(private val context: Context, private val packageName: String, private val factory: NetworkHandleProxyFactory, private val callback: GuardCallback) : IDroidGuardHandle.Stub() {
    private val condition = ConditionVariable()
    // A runtime must not be closed by init/close while a snapshot is using it.
    private val runtimeLock = Any()

    private var flow: String? = null
    private var handleProxy: HandleProxy? = null
    private var handleInitError: Throwable? = null
    // Older Companion clients decode an empty success reply as absent and repeat init without its request.
    // The one-way repeat can arrive after the first snapshot. Only another init or close consumes this flag.
    private var expectLegacyFallback = false

    /** Whether the latest init left a usable runtime; init errors are otherwise only visible as ERROR snapshots. */
    @Volatile
    private var initialized = false

    override fun init(flow: String?) {
        Log.d(TAG, "init($flow)")
        synchronized(runtimeLock) {
            if (expectLegacyFallback && this.flow == flow) {
                expectLegacyFallback = false
                return
            }
            initWithRequest(flow, null)
        }
    }

    @SuppressLint("SetWorldReadable")
    override fun initWithRequest(flow: String?, request: DroidGuardResultsRequest?): DroidGuardInitReply = synchronized(runtimeLock) {
        Log.d(TAG, "initWithRequest($flow, pkg=$packageName, reqKeys=${request?.bundle?.keySet()})")
        expectLegacyFallback = false
        initialized = false
        handleInitError = null
        this.flow = flow
        val previous = this.handleProxy
        this.handleProxy = null
        closeProxy(previous)
        var handleProxy: HandleProxy? = null
        try {
            if (!LOW_LATENCY_ENABLED || flow in NOT_LOW_LATENCY_FLOWS) {
                handleProxy = null
            } else {
                try {
                    handleProxy = factory.createLowLatencyHandle(flow, callback, request)
                    Log.d(TAG, "Using low-latency handle")
                } catch (e: Exception) {
                    Log.w(TAG, e)
                    handleProxy = null
                }
            }
            if (handleProxy == null) {
                handleProxy = factory.createHandle(packageName, flow, callback, request)
            }
            if (!handleProxy.init()) {
                throw Exception("init failed")
            }
            val `object` = handleProxy.handle.javaClass.getDeclaredMethod("rb").invoke(handleProxy.handle) as? Parcelable?
            val reply = if (`object` != null) {
                val vmKey = handleProxy.vmKey
                val theApk = factory.getTheApkFile(vmKey)
                try {
                    theApk.setReadable(true, false)
                    DroidGuardInitReply(ParcelFileDescriptor.open(theApk, ParcelFileDescriptor.MODE_READ_ONLY), `object`)
                } catch (e: FileNotFoundException) {
                    throw Exception("Files for VM $vmKey not found on disk")
                }
            } else {
                DroidGuardInitReply(null, null)
            }
            this.handleProxy = handleProxy
            handleProxy = null // Ownership transfers only after the entire initialization succeeds.
            expectLegacyFallback = request != null && `object` == null
            initialized = true
            reply
        } catch (e: Exception) {
            Log.w(TAG, "Error during handle init for $flow", e)
            handleInitError = e
            DroidGuardInitReply(null, null)
        } finally {
            closeProxy(handleProxy)
            condition.open()
        }
    }

    override fun getInitState(): Int =
        if (initialized) ClientHandle.INIT_STATE_INITIALIZED else ClientHandle.INIT_STATE_NOT_INITIALIZED

    override fun snapshot(map: MutableMap<Any?, Any?>): ByteArray {
        Log.d(TAG, "snapshot($flow, pkg=$packageName, keys=${map.keys})")
        condition.block()
        return synchronized(runtimeLock) {
            handleInitError?.let { return FallbackCreator.create(flow, context, map, it) }
            val handleProxy = this.handleProxy ?: return FallbackCreator.create(flow, context, map, IllegalStateException())
            try {
                handleProxy.handle::class.java.getDeclaredMethod("ss", Map::class.java).invoke(handleProxy.handle, map) as ByteArray
            } catch (e: Exception) {
                try {
                    Log.w(TAG, "Snapshot failed for $flow", e)
                    throw BytesException(handleProxy.extra, e)
                } catch (e2: Exception) {
                    FallbackCreator.create(flow, context, map, e2)
                }
            }
        }
    }

    override fun close() {
        Log.d(TAG, "close()")
        condition.block()
        synchronized(runtimeLock) {
            expectLegacyFallback = false
            initialized = false
            val handleProxy = this.handleProxy
            this.handleProxy = null
            handleInitError = null
            closeProxy(handleProxy)
        }
    }

    private fun closeProxy(handleProxy: HandleProxy?) {
        try {
            handleProxy?.close()
        } catch (e: Exception) {
            Log.w(TAG, "Error during handle close", e)
        }
    }

    companion object {
        private const val TAG = "GmsGuardHandleImpl"
        private val LOW_LATENCY_ENABLED = false
        private val NOT_LOW_LATENCY_FLOWS = setOf("ad_attest", "attest", "checkin", "federatedMachineLearningReduced", "msa-f", "ad-event-attest-token")
    }
}
