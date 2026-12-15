/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package com.google.android.gms.ads.adshield

import android.net.Uri
import com.google.android.gms.ads.adshield.internal.IAdShieldClient
import com.google.android.gms.dynamic.IObjectWrapper
import com.google.android.gms.dynamic.ObjectWrapper

/**
 * Legacy PAL falls back to its own dex loader when the creator returns no client.
 * Keep the client usable in AdShield's no-signal state. The publisher's PAL SDK
 * still builds the nonce and omits empty fields. Never manufacture an ad signal.
 */
internal class AdShieldClient : IAdShieldClient.Stub() {
    private fun IObjectWrapper?.uri(): Uri? = ObjectWrapper.unwrap(this) as? Uri

    private var endpoint = "googleads.g.doubleclick.net" to "/pagead/ads"
    private var domains = listOf(".doubleclick.net", ".googleadservices.com", ".googlesyndication.com")

    override fun getSignalParameter() = "ms"

    override fun setAdEndpoint(host: String, path: String) {
        endpoint = host to path
    }

    override fun isAdEndpoint(uri: IObjectWrapper?) = uri.uri()?.let {
        endpoint == (it.host to it.path)
    } ?: false

    override fun setAdDomains(domains: String) {
        this.domains = domains.split(',').filter { it.isNotEmpty() }
    }

    override fun isAdDomain(uri: IObjectWrapper?) = uri.uri()?.host?.let { host ->
        domains.any { host.endsWith(it) }
    } ?: false

    override fun getSignals(context: IObjectWrapper?) = ""
    override fun getSignalsWithData(context: IObjectWrapper?, data: ByteArray?) = ""
    override fun getImpressionSignals(context: IObjectWrapper?) = ""
    override fun getClickSignals(context: IObjectWrapper?, key: String?) = ""
    override fun getViewSignals(context: IObjectWrapper?, view: IObjectWrapper?, activity: IObjectWrapper?) = ""
    override fun getViewClickSignals(
        context: IObjectWrapper?, key: IObjectWrapper?, view: IObjectWrapper?, activity: IObjectWrapper?
    ) = ""

    // Without a signal there is nothing to append. Preserve the original wrapper,
    // including the caller's class loader and the exact encoding of redirect URLs.
    private fun unchanged(uri: IObjectWrapper?): IObjectWrapper? {
        val value = uri.uri() ?: return null
        if (!value.isHierarchical) return null
        val matrix = value.host == "ad.doubleclick.net" && ';' in value.path.orEmpty()
        if (matrix && "dc_ms=" in value.toString()) return null
        if (!matrix && value.getQueryParameter(signalParameter) != null) return null
        return uri
    }

    override fun appendImpressionSignals(uri: IObjectWrapper?, context: IObjectWrapper?) = unchanged(uri)
    override fun appendClickSignals(uri: IObjectWrapper?, context: IObjectWrapper?) = unchanged(uri)

    // No collector is active. In particular, do not retain references to the
    // publisher's Activity, recycled MotionEvent or advertising ID.
    override fun registerView(view: IObjectWrapper?) = Unit
    override fun onTouch(event: IObjectWrapper?) = Unit
    override fun setAdvertisingId(id: String?, limited: Boolean) = false
    override fun isReady() = false
    override fun awaitReady() = false
    override fun getSignalType() = -1
}
