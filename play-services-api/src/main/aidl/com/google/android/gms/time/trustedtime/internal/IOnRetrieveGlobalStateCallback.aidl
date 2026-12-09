/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package com.google.android.gms.time.trustedtime.internal;

import com.google.android.gms.common.api.ApiMetadata;
import com.google.android.gms.common.api.Status;
import com.google.android.gms.time.trustedtime.dto.GlobalState;

interface IOnRetrieveGlobalStateCallback {
    oneway void onRetrieveGlobalState(in Status status, in GlobalState globalState, in ApiMetadata apiMetadata) = 0;
}
