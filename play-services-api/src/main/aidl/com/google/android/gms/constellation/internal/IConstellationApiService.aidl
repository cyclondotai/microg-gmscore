/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package com.google.android.gms.constellation.internal;

import com.google.android.gms.common.api.ApiMetadata;
import com.google.android.gms.constellation.GetIidTokenRequest;
import com.google.android.gms.constellation.GetPnvCapabilitiesRequest;
import com.google.android.gms.constellation.VerifyPhoneNumberRequest;
import com.google.android.gms.constellation.internal.IConstellationCallbacks;

// Constellation service 155 (com.google.android.gms.constellation.service.START), phone number verification.
// Transaction codes are the method IDs + 1 (Play services 26.45.31).
interface IConstellationApiService {
    // Bundle API: answers IConstellationCallbacks.onPhoneNumberVerified.
    void verifyPhoneNumberV1(IConstellationCallbacks callbacks, in Bundle extras, in ApiMetadata apiMetadata) = 0;
    // Bundle API with one_time_verification=True: answers onPhoneNumberVerified.
    void verifyPhoneNumberSingleUse(IConstellationCallbacks callbacks, in Bundle extras, in ApiMetadata apiMetadata) = 1;
    // Feature verify_phone_number (2), plus verify_phone_number_local_read (1) for mode 3: answers onPhoneNumberVerificationsCompleted.
    void verifyPhoneNumber(IConstellationCallbacks callbacks, in VerifyPhoneNumberRequest request, in ApiMetadata apiMetadata) = 2;
    // Feature get_iid_token (1): answers onIidTokenGenerated.
    void getIidToken(IConstellationCallbacks callbacks, in GetIidTokenRequest request, in ApiMetadata apiMetadata) = 3;
    // Feature get_pnv_capabilities (1): answers onGetPnvCapabilitiesCompleted.
    void getPnvCapabilities(IConstellationCallbacks callbacks, in GetPnvCapabilitiesRequest request, in ApiMetadata apiMetadata) = 4;
}
