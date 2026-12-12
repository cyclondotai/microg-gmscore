/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.credential.manager.common;

import com.google.android.gms.common.api.ApiMetadata;
import com.google.android.gms.common.api.Status;

interface IStringCallback {
    oneway void onString(in Status status, String value, in ApiMetadata apiMetadata) = 0;
}
