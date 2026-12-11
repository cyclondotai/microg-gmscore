/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.cast.firstparty.internal;

import com.google.android.gms.common.api.ApiMetadata;
import com.google.android.gms.common.api.Status;

interface IRelayAccessTokenMapCallback {
    oneway void onRelayAccessTokens(in Status status, in Map/*<String, String>*/ tokensByDeviceId, in ApiMetadata apiMetadata) = 0;
}
