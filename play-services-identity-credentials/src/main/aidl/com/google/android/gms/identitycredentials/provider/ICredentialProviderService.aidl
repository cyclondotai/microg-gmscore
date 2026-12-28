/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.identitycredentials.provider;

import com.google.android.gms.identitycredentials.CallingAppInfoParcelable;
import com.google.android.gms.identitycredentials.CreateCredentialRequest;
import com.google.android.gms.identitycredentials.SignalCredentialStateRequest;
import com.google.android.gms.identitycredentials.provider.ICreateCredentialCallbacks;
import com.google.android.gms.identitycredentials.provider.ISignalCredentialStateCallbacks;

oneway interface ICredentialProviderService {
    void onCreateCredentialRequest(in CreateCredentialRequest request, in CallingAppInfoParcelable callingAppInfo, ICreateCredentialCallbacks callback) = 0;
    void onSignalCredentialStateRequest(in SignalCredentialStateRequest request, in CallingAppInfoParcelable callingAppInfo, ISignalCredentialStateCallbacks callback) = 1;
}
