/*
 * SPDX-FileCopyrightText: 2023 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.credential.manager.common;

import android.app.PendingIntent;
import com.google.android.gms.common.api.ApiMetadata;
import com.google.android.gms.common.api.Status;

interface IPendingIntentCallback {
    oneway void onPendingIntent(in Status status, in PendingIntent pendingIntent, in ApiMetadata apiMetadata) = 0;
}
