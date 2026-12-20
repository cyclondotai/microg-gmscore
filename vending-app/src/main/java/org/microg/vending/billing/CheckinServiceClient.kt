/*
 * SPDX-FileCopyrightText: 2024 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.vending.billing

import android.content.ComponentName
import android.content.Context
import android.content.Context.BIND_AUTO_CREATE
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.util.Log
import com.google.android.gms.checkin.internal.ICheckinService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

// TODO: Connect to check-in settings provider instead
object CheckinServiceClient {
    private val serviceQueue = LinkedBlockingQueue<ICheckinService>()

    suspend fun getConsistencyTokenSuspend(context: Context, timeoutMs: Long = 10_000L): String {
        return try {
            withTimeoutOrNull(timeoutMs) {
                suspendCancellableCoroutine { cont ->
                    var unbound = false
                    val conn = object : ServiceConnection {
                        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                            val token = runCatching {
                                service?.let { ICheckinService.Stub.asInterface(it).deviceDataVersionInfo }.orEmpty()
                            }.getOrDefault("")
                            if (!unbound) {
                                unbound = true
                                runCatching { context.unbindService(this) }
                            }
                            if (cont.isActive) cont.resume(token)
                        }

                        override fun onServiceDisconnected(name: ComponentName?) {}
                    }
                    val intent = Intent("com.google.android.gms.checkin.BIND_TO_SERVICE")
                    intent.setPackage("com.google.android.gms")
                    val bound = runCatching { context.bindService(intent, conn, BIND_AUTO_CREATE) }.getOrDefault(false)
                    if (!bound) {
                        if (cont.isActive) cont.resume("")
                        return@suspendCancellableCoroutine
                    }
                    cont.invokeOnCancellation {
                        if (!unbound) {
                            unbound = true
                            runCatching { context.unbindService(conn) }
                        }
                    }
                }
            }.orEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "getConsistencyTokenSuspend", e)
            ""
        }
    }

    fun getConsistencyToken(context: Context): String {
        try {
            val conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                    service?.let { serviceQueue.add(ICheckinService.Stub.asInterface(it)) }
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    serviceQueue.clear()
                }
            }
            val intent = Intent("com.google.android.gms.checkin.BIND_TO_SERVICE")
            intent.setPackage("com.google.android.gms")
            val res = context.bindService(intent, conn, BIND_AUTO_CREATE)
            if (!res) return ""
            try {
                val service = serviceQueue.poll(10, TimeUnit.SECONDS) ?: return ""
                return service.deviceDataVersionInfo ?: ""
            } finally {
                context.unbindService(conn)
            }
        } catch (e: Exception) {
            Log.e(TAG, "getConsistencyToken", e)
            return ""
        }
    }
}