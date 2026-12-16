// SPDX-License-Identifier: Apache-2.0
package com.google.android.gms.ads.adshield.internal;

import com.google.android.gms.dynamic.IObjectWrapper;

// The wire transaction number is FIRST_CALL_TRANSACTION + the explicit ID.
// There is no transaction 16 in PAL 20.0.1 or the AdsDynamite client.
interface IAdShieldClient {
    String getSignalParameter() = 0;
    void setAdEndpoint(String host, String path) = 1;
    boolean isAdEndpoint(IObjectWrapper uri) = 2;
    boolean isAdDomain(IObjectWrapper uri) = 3;
    void setAdDomains(String domains) = 4;
    IObjectWrapper appendImpressionSignals(IObjectWrapper uri, IObjectWrapper context) = 5;
    String getSignals(IObjectWrapper context) = 6;
    String getClickSignals(IObjectWrapper context, String key) = 7;
    void onTouch(IObjectWrapper event) = 8;
    IObjectWrapper appendClickSignals(IObjectWrapper uri, IObjectWrapper context) = 9;
    boolean setAdvertisingId(String id, boolean limited) = 10;
    String getSignalsWithData(IObjectWrapper context, in byte[] data) = 11;
    String getImpressionSignals(IObjectWrapper context) = 12;
    String getViewSignals(IObjectWrapper context, IObjectWrapper view, IObjectWrapper activity) = 13;
    void registerView(IObjectWrapper view) = 14;
    String getViewClickSignals(IObjectWrapper context, IObjectWrapper key, IObjectWrapper view, IObjectWrapper activity) = 16;
    boolean isReady() = 17;
    boolean awaitReady() = 18;
    int getSignalType() = 19;
}
