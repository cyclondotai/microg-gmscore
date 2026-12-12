/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.framework

import android.os.Binder
import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import android.os.Parcelable
import com.google.android.gms.common.internal.safeparcel.SafeParcelReader
import com.google.android.gms.common.internal.safeparcel.SafeParcelWriter
import java.lang.reflect.Modifier

/**
 * Lists the transactions of an AIDL interface as `<raw code> [oneway ]<return type> <name>(<parameter types>)`, by calling all
 * methods of the generated proxy and recording what it sends.
 */
internal fun transactionsOf(iface: Class<out IInterface>): List<String> {
    val stub = Class.forName(iface.name + "\$Stub")
    val descriptor = iface.getField("DESCRIPTOR").get(null) as String
    check(descriptor == iface.name) { "Unexpected descriptor $descriptor" }
    return iface.declaredMethods.filter { Modifier.isAbstract(it.modifiers) }.map { method ->
        var sentCode = 0
        var sentFlags = 0
        val binder = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                data.enforceInterface(descriptor)
                sentCode = code
                sentFlags = flags
                return true
            }
        }
        val proxy = stub.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
        method.invoke(proxy, *method.parameterTypes.map { defaultValue(it) }.toTypedArray())
        val constant = stub.getDeclaredField("TRANSACTION_" + method.name).apply { isAccessible = true }.getInt(null)
        check(constant == sentCode) { "Stub of ${method.name} expects $constant, proxy sends $sentCode" }
        val oneway = if (sentFlags and IBinder.FLAG_ONEWAY != 0) "oneway " else ""
        sentCode to oneway + method.returnType.simpleName + " " + method.name + method.parameterTypes.joinToString(", ", "(", ")") { it.simpleName }
    }.sortedBy { it.first }.map { (code, method) -> "$code $method" }
}

private fun defaultValue(type: Class<*>): Any? = when (type) {
    Boolean::class.javaPrimitiveType -> false
    Int::class.javaPrimitiveType -> 0
    Long::class.javaPrimitiveType -> 0L
    Double::class.javaPrimitiveType -> 0.0
    else -> null
}

internal fun <T> withParcel(block: (Parcel) -> T): T {
    val parcel = Parcel.obtain()
    try {
        return block(parcel)
    } finally {
        parcel.recycle()
    }
}

/** Reads an object from a parcel with the given fields, written like the Cast SDK does. */
internal fun <T : Parcelable> readFields(creator: Parcelable.Creator<T>, writeFields: (Parcel) -> Unit): T = withParcel { parcel ->
    val start = SafeParcelWriter.writeObjectHeader(parcel)
    writeFields(parcel)
    SafeParcelWriter.finishObjectHeader(parcel, start)
    val end = parcel.dataPosition()
    parcel.setDataPosition(0)
    creator.createFromParcel(parcel).also { check(parcel.dataPosition() == end) }
}

internal fun <T : Parcelable> parcelRoundTrip(value: T, creator: Parcelable.Creator<T>): T = withParcel { parcel ->
    value.writeToParcel(parcel, 0)
    val end = parcel.dataPosition()
    parcel.setDataPosition(0)
    creator.createFromParcel(parcel).also { check(parcel.dataPosition() == end) }
}

/** The ids of all fields the object has in a parcel. The Cast SDK does not know the version code in field 1 and skips it. */
internal fun fieldIds(value: Parcelable): List<Int> = withParcel { parcel ->
    value.writeToParcel(parcel, 0)
    parcel.setDataPosition(0)
    val end = SafeParcelReader.readObjectHeader(parcel)
    val ids = mutableListOf<Int>()
    while (parcel.dataPosition() < end) {
        val header = SafeParcelReader.readHeader(parcel)
        ids += SafeParcelReader.getFieldId(header)
        SafeParcelReader.skip(parcel, header)
    }
    ids.sorted() - 1
}
