/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package com.google.android.gms.time.trustedtime.internal;

import com.google.android.gms.common.api.ApiMetadata;
import com.google.android.gms.time.trustedtime.internal.IOnLatestTimeSignalCallback;
import com.google.android.gms.time.trustedtime.internal.IOnRetrieveGlobalStateCallback;

// TrustedTime service 326 (com.google.android.gms.time.trustedtime.service.START), feature trusted_time (1).
// Transaction codes are the method IDs + 1: 1 retrieveGlobalState, 4 getLatestTimeSignal (2 and 3 are unused).
interface ITrustedTimeService {
    void retrieveGlobalState(IOnRetrieveGlobalStateCallback callback, in ApiMetadata apiMetadata) = 0;
    void getLatestTimeSignal(IOnLatestTimeSignalCallback callback, in ApiMetadata apiMetadata) = 3;
}
