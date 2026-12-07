/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package com.google.android.gms.contactkeys.internal;

import com.google.android.gms.common.api.Status;
import com.google.android.gms.contactkeys.E2eeSelfKeyParcelable;

interface ISelfKeyCallback {
    oneway void onResult(in Status status, in E2eeSelfKeyParcelable selfKey) = 0;
}
