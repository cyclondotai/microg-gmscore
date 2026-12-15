// SPDX-License-Identifier: Apache-2.0
package com.google.android.gms.ads.adshield.internal;

import com.google.android.gms.dynamic.IObjectWrapper;

interface IAdShieldCreator {
    IBinder newAdShieldClient(String version, IObjectWrapper context) = 0;
    IBinder newAdShieldClientWithoutAdvertisingId(String version, IObjectWrapper context) = 1;
    IBinder newUnifiedAdShieldClient(IObjectWrapper context, IObjectWrapper executor, in byte[] config) = 2;
}
