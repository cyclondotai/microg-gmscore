/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.mirroring

import android.os.Binder
import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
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
        method.invoke(proxy, *method.parameterTypes.map { if (it == Int::class.javaPrimitiveType) 0 else null }.toTypedArray())
        val oneway = if (sentFlags and IBinder.FLAG_ONEWAY != 0) "oneway " else ""
        sentCode to oneway + method.returnType.simpleName + " " + method.name + method.parameterTypes.joinToString(", ", "(", ")") { it.simpleName }
    }.sortedBy { it.first }.map { (code, method) -> "$code $method" }
}
