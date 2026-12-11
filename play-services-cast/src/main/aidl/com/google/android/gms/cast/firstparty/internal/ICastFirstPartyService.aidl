/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.cast.firstparty.internal;

import com.google.android.gms.cast.firstparty.internal.ICastDeviceConnectionStatusListener;
import com.google.android.gms.cast.firstparty.internal.ICastFirstPartyCallbacks;
import com.google.android.gms.cast.firstparty.internal.ICastRemoteControlNotificationEnabledStatusCallbacks;
import com.google.android.gms.cast.firstparty.internal.ICastSettingsCallback;
import com.google.android.gms.cast.firstparty.internal.IRelayAccessTokenMapCallback;
import com.google.android.gms.common.api.ApiMetadata;

/**
 * Transactions of Google Play Services 26.11.36.
 */
interface ICastFirstPartyService {
    oneway void getEncryptedWifiPassword(ICastFirstPartyCallbacks callbacks, in ApiMetadata apiMetadata) = 0;
    oneway void getCastSettings(ICastSettingsCallback callback, in ApiMetadata apiMetadata) = 1;
    oneway void setBooleanSetting(String key, boolean value, in ApiMetadata apiMetadata) = 2;
    oneway void getRemoteControlNotificationEnabledStatus(ICastRemoteControlNotificationEnabledStatusCallbacks callbacks, in ApiMetadata apiMetadata) = 3;
    oneway void addDeviceConnectionStatusListener(String deviceId, ICastDeviceConnectionStatusListener listener, in ApiMetadata apiMetadata) = 4;
    oneway void fetchLinkedDevices(String accountName, in ApiMetadata apiMetadata) = 5;
    oneway void addDeviceByAddress(String hostAddress, int port, in ApiMetadata apiMetadata) = 6;
    oneway void setRelayCastingActiveAccount(String accountName, in ApiMetadata apiMetadata) = 7;
    oneway void setStandby(boolean standby, in ApiMetadata apiMetadata) = 8;
    oneway void getRelayAccessTokens(IRelayAccessTokenMapCallback callback, in List<String> deviceIds, in ApiMetadata apiMetadata) = 9;
    // types has the type of the value for each of keys: 0 for boolean, 1 for long, 2 for String
    oneway void setSettings(in List<String> keys, in List/*<Integer>*/ types, in Bundle values, in ApiMetadata apiMetadata) = 10;
}
