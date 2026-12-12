/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package com.google.android.gms.asterism.internal;

import com.google.android.gms.asterism.GetAsterismConsentRequest;
import com.google.android.gms.asterism.SetAsterismConsentRequest;
import com.google.android.gms.asterism.internal.IAsterismCallbacks;
import com.google.android.gms.common.api.ApiMetadata;

// Asterism service 199 (com.google.android.gms.asterism.service.START), phone number verification consent.
// Feature asterism_consent (3). Transaction codes are the method IDs + 1 (Play services 26.45.31).
interface IAsterismApiService {
    void getAsterismConsent(IAsterismCallbacks callbacks, in GetAsterismConsentRequest request, in ApiMetadata apiMetadata) = 0;
    void setAsterismConsent(IAsterismCallbacks callbacks, in SetAsterismConsentRequest request, in ApiMetadata apiMetadata) = 1;
    void getIsPnvrConstellationDevice(IAsterismCallbacks callbacks, in ApiMetadata apiMetadata) = 2;
}
