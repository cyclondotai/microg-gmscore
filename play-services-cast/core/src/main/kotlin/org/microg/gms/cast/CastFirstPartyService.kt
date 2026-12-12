/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast

import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import android.os.RemoteException
import android.util.Log
import com.google.android.gms.cast.firstparty.internal.ICastDeviceConnectionStatusListener
import com.google.android.gms.cast.firstparty.internal.ICastFirstPartyCallbacks
import com.google.android.gms.cast.firstparty.internal.ICastFirstPartyService
import com.google.android.gms.cast.firstparty.internal.ICastRemoteControlNotificationEnabledStatusCallbacks
import com.google.android.gms.cast.firstparty.internal.ICastSettingsCallback
import com.google.android.gms.cast.firstparty.internal.IRelayAccessTokenMapCallback
import com.google.android.gms.common.api.ApiMetadata
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.internal.IGmsCallbacks
import org.microg.gms.BaseService
import org.microg.gms.common.GmsService

private const val TAG = "GmsCastFirstPartySvc"

/** Used by apps of Google, like Google Home. */
class CastFirstPartyService : BaseService(TAG, GmsService.CAST_FIRST_PARTY) {
    override fun handleServiceRequest(callback: IGmsCallbacks, request: GetServiceRequest, service: GmsService) {
        callback.onPostInitComplete(CommonStatusCodes.SUCCESS, CastFirstPartyServiceImpl(this), null)
    }
}

class CastFirstPartyServiceImpl(context: Context) : ICastFirstPartyService.Stub() {
    private val preferences: SharedPreferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    // Settings

    override fun getCastSettings(callback: ICastSettingsCallback?, metadata: ApiMetadata?) = reply(callback) {
        it.onCastSettings(Bundle().apply {
            putBoolean(KEY_CAST_ENABLED, preferences.getBoolean(KEY_CAST_ENABLED, true))
            putBoolean(KEY_RELAY_CASTING_ENABLED, false)
            putInt(CastServiceImpl.KEY_CAST_ENABLED_STATUS, CastServiceImpl.CAST_ENABLED)
            putBoolean(CastServiceImpl.KEY_NEARBY_TOGGLE_STATE, preferences.getBoolean(CastServiceImpl.KEY_NEARBY_TOGGLE_STATE, false))
            putLong(CastServiceImpl.KEY_NEARBY_TOGGLE_TIMESTAMP, preferences.getLong(CastServiceImpl.KEY_NEARBY_TOGGLE_TIMESTAMP, 0))
        }, replyMetadata(metadata))
    }

    override fun setBooleanSetting(key: String?, value: Boolean, metadata: ApiMetadata?) {
        if (key in BOOLEAN_SETTINGS) preferences.edit().putBoolean(key, value).apply()
    }

    override fun setSettings(keys: MutableList<String>?, types: MutableList<Any?>?, values: Bundle?, metadata: ApiMetadata?) {
        if (values == null) return
        for (key in keys.orEmpty()) {
            when (key) {
                in BOOLEAN_SETTINGS -> setBooleanSetting(key, values.getBoolean(key), metadata)
                in LONG_SETTINGS -> preferences.edit().putLong(key, values.getLong(key)).apply()
            }
        }
    }

    override fun getRemoteControlNotificationEnabledStatus(callbacks: ICastRemoteControlNotificationEnabledStatusCallbacks?, metadata: ApiMetadata?) =
        reply(callbacks) { it.onEnabledStatus(false, replyMetadata(metadata)) }

    // Devices that are linked to the account or connected through the cloud are not supported

    override fun getEncryptedWifiPassword(callbacks: ICastFirstPartyCallbacks?, metadata: ApiMetadata?) =
        reply(callbacks) { it.onEncryptedWifiPassword(Status.INTERNAL_ERROR, null, replyMetadata(metadata)) }

    override fun addDeviceConnectionStatusListener(deviceId: String?, listener: ICastDeviceConnectionStatusListener?, metadata: ApiMetadata?) =
        reply(listener) { it.onConnectionFailed(Status.INTERNAL_ERROR, deviceId) }

    override fun getRelayAccessTokens(callback: IRelayAccessTokenMapCallback?, deviceIds: MutableList<String>?, metadata: ApiMetadata?) =
        reply(callback) { it.onRelayAccessTokens(Status(RELAY_CASTING_UNAVAILABLE), HashMap<String, String>(), replyMetadata(metadata)) }

    override fun fetchLinkedDevices(accountName: String?, metadata: ApiMetadata?) {}

    override fun addDeviceByAddress(hostAddress: String?, port: Int, metadata: ApiMetadata?) {}

    override fun setRelayCastingActiveAccount(accountName: String?, metadata: ApiMetadata?) {}

    override fun setStandby(standby: Boolean, metadata: ApiMetadata?) {}

    private fun <T : Any> reply(callback: T?, block: (T) -> Unit) {
        try {
            callback?.let(block)
        } catch (e: RemoteException) {
            Log.w(TAG, e)
        }
    }

    companion object {
        private const val PREFERENCES = "cast_settings"
        private const val KEY_CAST_ENABLED = "googlecast-isEnabled"
        private const val KEY_RELAY_CASTING_ENABLED = "SETTINGS_RELAY_CASTING_ENABLED"
        private val BOOLEAN_SETTINGS = setOf(KEY_CAST_ENABLED, CastServiceImpl.KEY_NEARBY_TOGGLE_STATE)
        private val LONG_SETTINGS = setOf(CastServiceImpl.KEY_NEARBY_TOGGLE_TIMESTAMP)
        private const val RELAY_CASTING_UNAVAILABLE = 2400
    }
}
