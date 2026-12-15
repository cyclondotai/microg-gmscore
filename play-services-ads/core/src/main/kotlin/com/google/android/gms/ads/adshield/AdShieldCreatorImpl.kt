/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package com.google.android.gms.ads.adshield

import android.content.Context
import android.os.IBinder
import androidx.annotation.Keep
import com.google.android.gms.ads.adshield.internal.IAdShieldCreator
import com.google.android.gms.dynamic.IObjectWrapper
import com.google.android.gms.dynamic.ObjectWrapper

/** Loaded by name into the publisher process via RemoteCreator. */
@Keep
open class AdShieldCreatorImpl : IAdShieldCreator.Stub() {
    override fun newAdShieldClient(version: String?, context: IObjectWrapper?): IBinder =
        legacy(version, context, useAdvertisingId = true)

    override fun newAdShieldClientWithoutAdvertisingId(version: String?, context: IObjectWrapper?): IBinder =
        legacy(version, context, useAdvertisingId = false)

    private fun legacy(version: String?, context: IObjectWrapper?, useAdvertisingId: Boolean): IBinder {
        requireNotNull(version)
        val publisher = requireNotNull(ObjectWrapper.unwrap(context) as? Context) { "Missing AdShield context" }
        return AdShieldClient(publisherPal(publisher, version, useAdvertisingId), useAdvertisingId)
    }

    // Unified clients have their own newer signal engine. Returning a legacy
    // client here would suppress it and regress apps already generating signals.
    override fun newUnifiedAdShieldClient(
        context: IObjectWrapper?, executor: IObjectWrapper?, config: ByteArray?
    ): IBinder? = null
}

/** The same entry point as requested by the Ads Dynamite module. */
@Keep
class ChimeraAdShieldCreatorImpl : AdShieldCreatorImpl()
