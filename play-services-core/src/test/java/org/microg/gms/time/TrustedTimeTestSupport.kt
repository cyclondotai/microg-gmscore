/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.time

import android.content.Context
import android.content.SharedPreferences
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Parcelable
import com.google.android.gms.common.api.ApiMetadata
import com.google.android.gms.common.internal.safeparcel.SafeParcelReader
import com.google.android.gms.time.trustedtime.dto.TimeSignalResult
import org.robolectric.RuntimeEnvironment
import java.util.UUID
import java.util.concurrent.Executor

internal fun testPrefs(): SharedPreferences =
    RuntimeEnvironment.getApplication().getSharedPreferences("trusted-time-test-${UUID.randomUUID()}", Context.MODE_PRIVATE)

/** Writes [value] like a binder call does and reads it back with [creator]. */
internal fun <T : Parcelable> roundTrip(value: T, creator: Parcelable.Creator<T>): T {
    val parcel = Parcel.obtain()
    try {
        value.writeToParcel(parcel, 0)
        parcel.setDataPosition(0)
        return creator.createFromParcel(parcel)
    } finally {
        parcel.recycle()
    }
}

/** The SafeParcelable field numbers [value] puts on the wire, in order. */
internal fun wireFieldIds(value: Parcelable): List<Int> {
    val parcel = Parcel.obtain()
    try {
        value.writeToParcel(parcel, 0)
        parcel.setDataPosition(0)
        val end = SafeParcelReader.readObjectHeader(parcel)
        val ids = mutableListOf<Int>()
        while (parcel.dataPosition() < end) {
            val header = SafeParcelReader.readHeader(parcel)
            ids += SafeParcelReader.getFieldId(header)
            SafeParcelReader.skip(parcel, header)
        }
        return ids
    } finally {
        parcel.recycle()
    }
}

/** Runs tasks only when asked, so tests decide when the background refresh happens. */
internal class QueueExecutor : Executor {
    val tasks = ArrayDeque<Runnable>()
    override fun execute(command: Runnable) {
        tasks += command
    }

    fun runAll() {
        while (tasks.isNotEmpty()) tasks.removeFirst().run()
    }
}

/** A network source that answers from a queue (null = no answer) and counts reads. */
internal class FakeNetworkSource : TimeSource {
    val answers = ArrayDeque<TimeAnchor?>()
    var reads = 0
    override fun read(): TimeAnchor? {
        reads++
        return answers.removeFirstOrNull()
    }
}

/** What a client computes from a signal at elapsed realtime [now], ignoring smears (none apply after 2017). */
internal fun TimeSignalResult.projectAt(now: Long): Long = currentTime.toEpochMilli() + (now - acquisitionTicks.value)

/** Stands in for a remote binder, recording transaction codes; the parcel then goes to [target]. */
internal class TapBinder(private val target: IBinder) : Binder() {
    val codes = mutableListOf<Int>()
    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        codes += code
        data.setDataPosition(0)
        return target.transact(code, data, reply, flags)
    }
}

internal fun Parcel.writeApiMetadata() {
    writeInt(1)
    ApiMetadata.DEFAULT.writeToParcel(this, 0)
}

internal const val TRUSTED_TIME_DESCRIPTOR = "com.google.android.gms.time.trustedtime.internal.ITrustedTimeService"
