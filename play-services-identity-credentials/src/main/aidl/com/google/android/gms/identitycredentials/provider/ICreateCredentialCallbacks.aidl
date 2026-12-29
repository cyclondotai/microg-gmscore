/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.identitycredentials.provider;

import android.app.PendingIntent;
import com.google.android.gms.identitycredentials.CreateCredentialResponse;

interface ICreateCredentialCallbacks {
    void onSuccess() = 0;
    void onFailure(String errorType, String errorMessage) = 1;
    void onSuccessV2(in CreateCredentialResponse response, in PendingIntent pendingIntent) = 2;
}
