/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.contactkeys

import android.app.PendingIntent
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Parcelable
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.data.DataHolder
import com.google.android.gms.common.internal.safeparcel.SafeParcelReader
import com.google.android.gms.common.internal.safeparcel.SafeParcelableSerializer
import com.google.android.gms.contactkeys.ContactInfoParcelable
import com.google.android.gms.contactkeys.E2eeAccountContactKeyParcelable
import com.google.android.gms.contactkeys.E2eeContactKeyParcelable
import com.google.android.gms.contactkeys.E2eeSelfKeyListParcelable
import com.google.android.gms.contactkeys.E2eeSelfKeyParcelable
import com.google.android.gms.contactkeys.internal.IContactKeyCallback
import com.google.android.gms.contactkeys.internal.IContactKeyIntCallback
import com.google.android.gms.contactkeys.internal.IContactKeyIntentCallback
import com.google.android.gms.contactkeys.internal.IContactKeyStatusCallback
import com.google.android.gms.contactkeys.internal.IContactKeysDataHolderCallback
import com.google.android.gms.contactkeys.internal.IOnAccountContactKeysUpdatedListener
import com.google.android.gms.contactkeys.internal.ISelfKeyCallback
import com.google.android.gms.contactkeys.internal.ISelfKeysCallback
import org.robolectric.RuntimeEnvironment

internal const val MESSAGES = "com.google.android.apps.messaging"
internal const val OTHER_APP = "org.example.chat"
internal const val DEVICE = "google_messages_v2"
internal const val ALICE = "+15550100001"
internal const val BOB = "+15550100002"

/** An in-memory database; tests close it after each test. */
internal fun memoryDatabase() = ContactKeyStore.OpenHelper(RuntimeEnvironment.getApplication(), null)

internal fun contact(lookupKey: String, name: String? = "Name $lookupKey", phone: String? = null) = ContactInfoParcelable(lookupKey, name, phone, null)

internal fun key(vararg bytes: Int) = ByteArray(bytes.size) { bytes[it].toByte() }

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

/** microG's DataHolder.hasColumn does not work; clients use their own, so tests read the column list directly. */
@Suppress("UNCHECKED_CAST")
internal fun DataHolder.columnNames(): List<String> =
    (DataHolder::class.java.getDeclaredField("columns").apply { isAccessible = true }.get(this) as Array<String>).toList()

/** Reads a contact key table the way the client does: by column name, row by row. */
internal fun DataHolder.readContactKeys(): List<E2eeContactKeyParcelable> = (0 until count).map { row ->
    val w = getWindowIndex(row)
    E2eeContactKeyParcelable(
        getString("lookupKey", row, w), getString("deviceId", row, w), getString("accountId", row, w),
        getString("ownerPackageName", row, w), getLong("timeUpdated", row, w), getByteArray("keyValue", row, w),
        getInteger("localVerificationState", row, w), getInteger("remoteVerificationState", row, w),
        getString("displayName", row, w), getString("phoneNumber", row, w), getString("emailAddress", row, w),
    )
}

/**
 * Reads an account key table by the documented contract: without an isContactInfo column each row is a serialized
 * key; with it, key rows and contact rows share a keyId, and a key counts only when its contactInfosSize matches.
 */
internal fun DataHolder.readAccountKeys(): List<E2eeAccountContactKeyParcelable> {
    if ("isContactInfo" !in columnNames()) {
        return (0 until count).map { row ->
            SafeParcelableSerializer.deserializeFromBytes(getByteArray("accountContactKey", row, getWindowIndex(row)), E2eeAccountContactKeyParcelable.CREATOR)
        }
    }
    val keys = linkedMapOf<Int, Pair<E2eeAccountContactKeyParcelable, Int>>()
    val contacts = mutableMapOf<Int, MutableList<ContactInfoParcelable>>()
    for (row in 0 until count) {
        val w = getWindowIndex(row)
        val keyId = getInteger("keyId", row, w)
        if (getLong("isContactInfo", row, w) == 1L) {
            contacts.getOrPut(keyId) { mutableListOf() } += ContactInfoParcelable(
                getString("lookupKey", row, w), getString("displayName", row, w), getString("phoneNumber", row, w), getString("emailAddress", row, w)
            )
        } else {
            keys[keyId] = E2eeAccountContactKeyParcelable(
                getString("deviceId", row, w), getString("accountId", row, w), getString("ownerPackageName", row, w),
                getLong("timeUpdated", row, w), getByteArray("keyValue", row, w), getInteger("localVerificationState", row, w),
                getInteger("remoteVerificationState", row, w), emptyList()
            ) to getInteger("contactInfosSize", row, w)
        }
    }
    return keys.mapNotNull { (keyId, entry) ->
        val attached = contacts[keyId].orEmpty()
        if (attached.size != entry.second) null
        else entry.first.let { E2eeAccountContactKeyParcelable(it.deviceId, it.accountId, it.ownerPackageName, it.timeUpdated, it.keyValue, it.localVerificationState, it.remoteVerificationState, attached) }
    }
}

/** Stands in for a remote binder, recording transaction codes; the parcel then goes to [target]. */
internal class TapBinder(private val target: IBinder) : Binder() {
    val codes = mutableListOf<Int>()
    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        codes += code
        data.setDataPosition(0)
        return target.transact(code, data, reply, flags)
    }
}

internal class StatusCallback : IContactKeyStatusCallback.Stub() {
    val results = mutableListOf<Status>()
    override fun onResult(status: Status?) {
        results += status!!
    }
}

internal class DataHolderCallback : IContactKeysDataHolderCallback.Stub() {
    val results = mutableListOf<Pair<Status, DataHolder?>>()
    override fun onResult(status: Status?, dataHolder: DataHolder?) {
        results += status!! to dataHolder
    }
}

internal class SelfKeysCallback : ISelfKeysCallback.Stub() {
    val results = mutableListOf<Pair<Status, E2eeSelfKeyListParcelable?>>()
    override fun onResult(status: Status?, selfKeys: E2eeSelfKeyListParcelable?) {
        results += status!! to selfKeys
    }
}

internal class SelfKeyCallback : ISelfKeyCallback.Stub() {
    val results = mutableListOf<Pair<Status, E2eeSelfKeyParcelable?>>()
    override fun onResult(status: Status?, selfKey: E2eeSelfKeyParcelable?) {
        results += status!! to selfKey
    }
}

internal class ContactKeyCallback : IContactKeyCallback.Stub() {
    val results = mutableListOf<Pair<Status, E2eeContactKeyParcelable?>>()
    override fun onResult(status: Status?, contactKey: E2eeContactKeyParcelable?) {
        results += status!! to contactKey
    }
}

internal class IntCallback : IContactKeyIntCallback.Stub() {
    val results = mutableListOf<Pair<Status, Int>>()
    override fun onResult(status: Status?, value: Int) {
        results += status!! to value
    }
}

internal class IntentCallback : IContactKeyIntentCallback.Stub() {
    val results = mutableListOf<Pair<Status, PendingIntent?>>()
    override fun onResult(status: Status?, pendingIntent: PendingIntent?) {
        results += status!! to pendingIntent
    }
}

internal class RecordingListener(private val failing: Boolean = false) : IOnAccountContactKeysUpdatedListener.Stub() {
    val updates = mutableListOf<List<E2eeAccountContactKeyParcelable>>()
    override fun onAccountContactKeysUpdated(accountContactKeys: MutableList<E2eeAccountContactKeyParcelable>?) {
        if (failing) throw IllegalStateException("listener gone")
        updates += accountContactKeys.orEmpty().toList()
    }
}

internal fun placeholder(): () -> PendingIntent = {
    PendingIntent.getBroadcast(RuntimeEnvironment.getApplication(), 0, Intent("test.UNAVAILABLE"), PendingIntent.FLAG_IMMUTABLE)
}
