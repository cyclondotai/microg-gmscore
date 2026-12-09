/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package com.google.android.gms.contactkeys.internal;

import com.google.android.gms.common.api.Status;

interface IContactKeyIntCallback {
    oneway void onResult(in Status status, int value) = 0;
}
