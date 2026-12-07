/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package com.google.android.gms.asterism.internal;

import com.google.android.gms.asterism.GetAsterismConsentResponse;
import com.google.android.gms.asterism.SetAsterismConsentResponse;
import com.google.android.gms.common.api.ApiMetadata;
import com.google.android.gms.common.api.Status;

interface IAsterismCallbacks {
    oneway void onConsentFetched(in Status status, in GetAsterismConsentResponse response, in ApiMetadata apiMetadata) = 0;
    oneway void onConsentRegistered(in Status status, in SetAsterismConsentResponse response, in ApiMetadata apiMetadata) = 1;
    oneway void onIsPnvrConstellationDevice(in Status status, boolean isPnvrDevice, in ApiMetadata apiMetadata) = 2;
}
