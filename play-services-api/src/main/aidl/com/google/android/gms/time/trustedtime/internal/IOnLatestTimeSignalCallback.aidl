/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package com.google.android.gms.time.trustedtime.internal;

import com.google.android.gms.common.api.ApiMetadata;
import com.google.android.gms.common.api.Status;
import com.google.android.gms.time.trustedtime.dto.TimeSignalResult;

interface IOnLatestTimeSignalCallback {
    // A null result with a success status means no time signal has been acquired yet.
    oneway void onLatestTimeSignal(in Status status, in TimeSignalResult result, in ApiMetadata apiMetadata) = 0;
}
