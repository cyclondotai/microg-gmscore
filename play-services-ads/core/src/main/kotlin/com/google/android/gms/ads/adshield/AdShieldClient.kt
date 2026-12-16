/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package com.google.android.gms.ads.adshield

import android.net.Uri
import android.os.Parcel
import android.os.RemoteException
import android.view.MotionEvent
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
    unified: Boolean = false
) : IAdShieldClient.Stub() {
    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        // The no-argument transactions (1 and 18–20) do not check for trailing bytes.
        if (code in 2..15 || code == 17) data.checkArguments(IAdShieldClient.DESCRIPTOR) {
            when (code) {
                2 -> { readString(); readString() }
                5 -> readString()
                6, 10 -> repeat(2) { readStrongBinder() }
                8 -> { readStrongBinder(); readString() }
                11 -> { readString(); readInt() }
                12 -> { readStrongBinder(); createByteArray() }
                14 -> repeat(3) { readStrongBinder() }
                17 -> repeat(4) { readStrongBinder() }
                else -> readStrongBinder()
            }
        }
        return super.onTransact(code, data, reply, flags)
    }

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

    private var endpoint: Pair<String?, String?> = "googleads.g.doubleclick.net" to "/pagead/ads"
    private var domains = listOf(".doubleclick.net", ".googleadservices.com", ".googlesyndication.com")

    override fun getSignalParameter() = "ms"

    override fun setAdEndpoint(host: String?, path: String?) {
        endpoint = host to path
    }

    override fun isAdEndpoint(uri: IObjectWrapper?) = uri.uri()?.let {
        it.host != null && it.path != null && endpoint == (it.host to it.path)
    } ?: false

    override fun setAdDomains(domains: String) {
        // Match Java String.split(",") including its special case for an empty input.
        this.domains = if (domains.isEmpty()) listOf("") else domains.split(',').dropLastWhile { it.isEmpty() }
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

    // Older publisher SDKs search the entire URL for "adurl" or the path and can
    // insert a signal in the authority or fragment. Only ask PAL for the signal.
    private fun append(uri: IObjectWrapper?, context: IObjectWrapper?, click: Boolean): IObjectWrapper? {
        val value = uri.uri() ?: return null
        if (!value.isHierarchical) return null
        val matrix = value.host == "ad.doubleclick.net" && ';' in value.path.orEmpty()
        if (matrix && "dc_ms=" in value.toString()) return null
        if (!matrix && value.getQueryParameter(signalParameter) != null) return null

        val signal = if (click) getClickSignals(context, value.getQueryParameter("ai")) else getImpressionSignals(context)
        if (signal.isEmpty()) return uri
        val updated = if (matrix) {
            val raw = value.toString()
            val body = raw.substringBefore('#')
            val destination = MATRIX_REDIRECT.find(body)?.range?.first
            val signed = if (destination == null) "$body;dc_ms=$signal;"
                else body.replaceRange(destination, destination, ";dc_ms=$signal")
            Uri.parse(signed + raw.substring(body.length))
        } else {
            val query = value.encodedQuery.orEmpty()
            val destination = QUERY_REDIRECT.find(query)?.groups?.get(1)?.range?.first
            val builder = value.buildUpon()
            if (destination == null) builder.appendQueryParameter(signalParameter, signal)
            else builder.encodedQuery(query.replaceRange(destination, destination, "ms=$signal&"))
            builder.build()
        }
        return ObjectWrapper.wrap(updated)
    }

    override fun appendImpressionSignals(uri: IObjectWrapper?, context: IObjectWrapper?) = append(uri, context, false)
    override fun appendClickSignals(uri: IObjectWrapper?, context: IObjectWrapper?) = append(uri, context, true)

    private companion object {
        val MATRIX_REDIRECT = Regex(";adurl(?==|;|$)")
        val QUERY_REDIRECT = Regex("(?:^|&)(adurl)(?==|&|$)")
    }

    override fun registerView(view: IObjectWrapper?) {
        withPal { registerView(view) }
    }

    @Volatile private var initializing = unified

    override fun onTouch(event: IObjectWrapper?) {
        withPal {
            // Unified PAL queues the original object until its executor runs.
            // Android callers can recycle the event immediately after this IPC.
            if (initializing && !isReady) {
                val motion = ObjectWrapper.unwrap(event) as? MotionEvent ?: return@withPal
                onTouch(ObjectWrapper.wrap(MotionEvent.obtain(motion)))
            } else {
                initializing = false
                onTouch(event)
            }
        }
    }

    // Both stock creators acknowledge this deprecated transaction with false.
    override fun setAdvertisingId(id: String?, limited: Boolean) = false

    override fun isReady() = withPal { isReady } == true
    override fun awaitReady() = withPal { awaitReady() } == true
    override fun getSignalType() = withPal { signalType } ?: -1
}
