/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package com.google.android.gms.ads.adshield

import android.content.Context
import android.os.BadParcelableException
import android.os.IBinder
import android.os.Parcel
import androidx.annotation.Keep
import com.google.android.gms.ads.adshield.internal.IAdShieldCreator
import com.google.android.gms.dynamic.IObjectWrapper
import com.google.android.gms.dynamic.ObjectWrapper
import java.util.concurrent.Executor

/** Loaded by name into the publisher process via RemoteCreator. */
@Keep
open class AdShieldCreatorImpl : IAdShieldCreator.Stub() {
    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code in 1..3) data.checkArguments(IAdShieldCreator.DESCRIPTOR) {
            if (code == 3) {
                readStrongBinder()
                readStrongBinder()
                createByteArray()
            } else {
                readString()
                readStrongBinder()
            }
        }
        return super.onTransact(code, data, reply, flags)
    }

    override fun newAdShieldClient(version: String?, context: IObjectWrapper?): IBinder =
        legacy(version, context, useAdvertisingId = true)

    override fun newAdShieldClientWithoutAdvertisingId(version: String?, context: IObjectWrapper?): IBinder =
        legacy(version, context, useAdvertisingId = false)

    private fun legacy(version: String?, context: IObjectWrapper?, useAdvertisingId: Boolean): IBinder {
        val publisher = requireNotNull(ObjectWrapper.unwrap(context) as? Context) { "Missing AdShield context" }
        return AdShieldClient(publisherPal(publisher, version, useAdvertisingId))
    }

    // If the publisher has stripped or changed its SDK, a null Binder lets PAL
    // perform its own local initialization. Never substitute a legacy client.
    override fun newUnifiedAdShieldClient(
        context: IObjectWrapper?, executor: IObjectWrapper?, config: ByteArray?
    ): IBinder? {
        val app = requireNotNull(ObjectWrapper.unwrap(context) as? Context)
        val worker = requireNotNull(ObjectWrapper.unwrap(executor) as? Executor)
        return unifiedPublisherPal(app, worker, requireNotNull(config))?.let { AdShieldClient(it, unified = true) }
    }
}

/** The same entry point as requested by the Ads Dynamite module. */
@Keep
class ChimeraAdShieldCreatorImpl : AdShieldCreatorImpl()

// The AIDL compiler omits enforceNoDataAvail for this library's API 19 minimum.
// Reject excess arguments before the generated stub can change state or start work.
internal inline fun Parcel.checkArguments(descriptor: String, readArguments: Parcel.() -> Unit) {
    val start = dataPosition()
    try {
        enforceInterface(descriptor)
        readArguments()
        if (dataAvail() != 0) throw BadParcelableException("Unread AdShield arguments: ${dataAvail()} bytes")
    } finally {
        setDataPosition(start)
    }
}
