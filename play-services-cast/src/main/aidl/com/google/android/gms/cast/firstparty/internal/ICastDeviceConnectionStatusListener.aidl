/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.cast.firstparty.internal;

import com.google.android.gms.common.api.Status;

interface ICastDeviceConnectionStatusListener {
    // Google Play Services 26.11.36 never sends transaction 1
    oneway void onConnectionFailed(in Status status, String deviceId) = 1;
}
