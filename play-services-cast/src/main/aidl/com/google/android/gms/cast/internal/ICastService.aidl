/*
 * SPDX-FileCopyrightText: 2021, microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.cast.internal;

import com.google.android.gms.cast.RequestItem;
import com.google.android.gms.cast.internal.IBundleCallback;
import com.google.android.gms.common.api.ApiMetadata;
import com.google.android.gms.common.api.internal.IStatusCallback;

interface ICastService {
    oneway void broadcastPrecacheMessageLegacy(IStatusCallback callback, in String[] arg2, String precacheData, in ApiMetadata apiMetadata) = 0;
    oneway void broadcastPrecacheMessage(IStatusCallback callback, in String[] arg2, String precacheData, in List<RequestItem> requestItems, in ApiMetadata apiMetadata) = 1;
    // Does nothing in Google Play Services
    oneway void unused(in byte[] data, in ApiMetadata apiMetadata) = 2;
    oneway void getCxLessStatus(IStatusCallback callback, in ApiMetadata apiMetadata) = 3;
    oneway void getFeatureFlags(IBundleCallback callback, in String[] flags, in ApiMetadata apiMetadata) = 4;
    oneway void getCastStatusCodeDictionary(IBundleCallback callback, in String[] dictionaries, in ApiMetadata apiMetadata) = 5;
    oneway void getIntegerMaps(IBundleCallback callback, in String[] keys, in ApiMetadata apiMetadata) = 6;
    oneway void getBundle(IBundleCallback callback, in List<String> keys, in ApiMetadata apiMetadata) = 7;
}
