/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package com.google.android.gms.ads.adshield

import android.net.Uri
import android.os.RemoteException
import com.google.android.gms.ads.adshield.internal.IAdShieldClient
import com.google.android.gms.dynamic.IObjectWrapper
import com.google.android.gms.dynamic.ObjectWrapper

/**
 * Legacy PAL falls back to its own dex loader when the creator returns no client.
 * For unknown publishers keep the client usable in AdShield's no-signal state.
 * For a compatible client forward original events and return the SDK's own data.
 */
internal class AdShieldClient(
    private val publisher: IAdShieldClient?,
    private val useAdvertisingId: Boolean
) : IAdShieldClient.Stub() {
    // A publisher can have a partially stripped SDK or pass a wrapper of the
    // wrong type. Never let a failure in its optional collector kill the app.
    private inline fun <T> withPal(call: IAdShieldClient.() -> T): T? {
        val client = publisher ?: return null
        return try {
            client.call()
        } catch (_: RemoteException) {
            null
        } catch (_: RuntimeException) {
            null
        } catch (_: LinkageError) {
            null
        }
    }

    private fun IObjectWrapper?.uri(): Uri? = ObjectWrapper.unwrap(this) as? Uri

    private var endpoint = "googleads.g.doubleclick.net" to "/pagead/ads"
    private var domains = listOf(".doubleclick.net", ".googleadservices.com", ".googlesyndication.com")

    override fun getSignalParameter() = "ms"

    override fun setAdEndpoint(host: String, path: String) {
        endpoint = host to path
        withPal { setAdEndpoint(host, path) }
    }

    override fun isAdEndpoint(uri: IObjectWrapper?) = uri.uri()?.let {
        endpoint == (it.host to it.path)
    } ?: false

    override fun setAdDomains(domains: String) {
        this.domains = domains.split(',').filter { it.isNotEmpty() }
        withPal { setAdDomains(domains) }
    }

    override fun isAdDomain(uri: IObjectWrapper?) = uri.uri()?.host?.let { host ->
        domains.any { host.endsWith(it) }
    } ?: false

    override fun getSignals(context: IObjectWrapper?) = withPal { getSignals(context) }.orEmpty()
    override fun getSignalsWithData(context: IObjectWrapper?, data: ByteArray?) =
        withPal { getSignalsWithData(context, data) }.orEmpty()

    override fun getImpressionSignals(context: IObjectWrapper?) = withPal { getImpressionSignals(context) }.orEmpty()
    override fun getClickSignals(context: IObjectWrapper?, key: String?) = withPal { getClickSignals(context, key) }.orEmpty()
    override fun getViewSignals(context: IObjectWrapper?, view: IObjectWrapper?, activity: IObjectWrapper?) =
        withPal { getViewSignals(context, view, activity) }.orEmpty()

    override fun getViewClickSignals(
        context: IObjectWrapper?, key: IObjectWrapper?, view: IObjectWrapper?, activity: IObjectWrapper?
    ) = withPal { getViewClickSignals(context, key, view, activity) }.orEmpty()

    // Without a signal there is nothing to append. Preserve the original wrapper,
    // including the caller's class loader and the exact encoding of redirect URLs.
    private fun unchanged(uri: IObjectWrapper?): IObjectWrapper? {
        val value = uri.uri() ?: return null
        if (!value.isHierarchical) return null
        val matrix = value.host == "ad.doubleclick.net"
        if (matrix && "dc_ms=" in value.toString()) return null
        if (!matrix && value.getQueryParameter(signalParameter) != null) return null
        return uri
    }

    override fun appendImpressionSignals(uri: IObjectWrapper?, context: IObjectWrapper?): IObjectWrapper? {
        val original = unchanged(uri) ?: return null
        return withPal { appendImpressionSignals(original, context).uri()?.let { ObjectWrapper.wrap(it) } } ?: original
    }

    override fun appendClickSignals(uri: IObjectWrapper?, context: IObjectWrapper?): IObjectWrapper? {
        val original = unchanged(uri) ?: return null
        return withPal { appendClickSignals(original, context).uri()?.let { ObjectWrapper.wrap(it) } } ?: original
    }

    override fun registerView(view: IObjectWrapper?) {
        withPal { registerView(view) }
    }

    override fun onTouch(event: IObjectWrapper?) {
        withPal { onTouch(event) }
    }

    override fun setAdvertisingId(id: String?, limited: Boolean) =
        useAdvertisingId && withPal { setAdvertisingId(id, limited) } == true

    override fun isReady() = withPal { isReady } == true
    override fun awaitReady() = withPal { awaitReady() } == true
    override fun getSignalType() = withPal { signalType } ?: -1
}
