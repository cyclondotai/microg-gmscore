/*
 * SPDX-FileCopyrightText: 2020, microG Project Team
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.common.security;

import android.content.Context;

import androidx.annotation.Keep;

/**
 * This is the old entry point, the new one is at {@link com.google.android.gms.providerinstaller.ProviderInstallerImpl}
 */
@Keep
public class ProviderInstallerImpl {
    @Keep
    public static void insertProvider(Context context) {
        com.google.android.gms.providerinstaller.ProviderInstallerImpl.insertProvider(context);
    }

    @Keep
    public void reportRequestStats(Context context, long elapsedRealtimeBeforeLoad, long elapsedRealtimeAfterLoad) {
        com.google.android.gms.providerinstaller.ProviderInstallerImpl.reportRequestStats(context, elapsedRealtimeBeforeLoad, elapsedRealtimeAfterLoad);
    }
}
