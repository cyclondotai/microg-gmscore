/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package org.microg.test.adshield

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ProbeActivity : Activity() {
    val destroyed = CountDownLatch(1)
    lateinit var content: View

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        content = View(this)
        setContentView(content)
    }

    override fun onDestroy() {
        super.onDestroy()
        destroyed.countDown()
    }
}

// Match the single private field used by a foreign ObjectWrapper, including wrapped nulls.
private class Wrapper(private val value: Any?) : Binder()

private fun IBinder.invokeClient(code: Int, vararg values: Any?): String? {
    val data = Parcel.obtain()
    val reply = Parcel.obtain()
    try {
        data.writeInterfaceToken(checkNotNull(interfaceDescriptor))
        values.forEach { data.writeStrongBinder(Wrapper(it)) }
        check(transact(code, data, reply, 0))
        reply.readException()
        val signal = if (code == 14 || code == 17) checkNotNull(reply.readString()) else null
        check(reply.dataAvail() == 0)
        return signal
    } finally {
        reply.recycle()
        data.recycle()
    }
}

/** Use one client across two real view hierarchies. No ad or playback requests. */
internal fun Instrumentation.exerciseLifecycle(client: IBinder, publisher: Context, result: Bundle) {
    repeat(2) { index ->
        val intent = Intent(targetContext, ProbeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val activity = startActivitySync(intent) as ProbeActivity
        val view = activity.content
        try {
            runOnMainSync {
                check(view.isAttachedToWindow && view.isShown)
                client.invokeClient(15, view)
            }
            val before = checkNotNull(client.invokeClient(14, publisher, view, activity))
            result.putInt("viewBlocks$index", parseSignalStructure(before).blockCount)
            runOnMainSync {
                val end = if (index == 0) MotionEvent.ACTION_UP else MotionEvent.ACTION_CANCEL
                val start = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, end)) {
                    val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, 12f, 18f, 0)
                    try {
                        client.invokeClient(9, event)
                    } finally {
                        event.recycle()
                    }
                }
            }
            val after = checkNotNull(client.invokeClient(17, publisher, "", view, activity))
            result.putInt("viewClickBlocks$index", parseSignalStructure(after).blockCount)
        } finally {
            runOnMainSync { activity.finish() }
            check(activity.destroyed.await(10, TimeUnit.SECONDS))
            runOnMainSync { check(!view.isAttachedToWindow) }
        }
    }
    runOnMainSync { client.invokeClient(15, null) }
    val detached = checkNotNull(client.invokeClient(14, publisher, null, null))
    result.putInt("detachedViewBlocks", parseSignalStructure(detached).blockCount)
}
