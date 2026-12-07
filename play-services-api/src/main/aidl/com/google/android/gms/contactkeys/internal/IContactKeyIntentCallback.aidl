/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package com.google.android.gms.contactkeys.internal;

import android.app.PendingIntent;
import com.google.android.gms.common.api.Status;

interface IContactKeyIntentCallback {
    oneway void onResult(in Status status, in PendingIntent pendingIntent) = 0;
}
