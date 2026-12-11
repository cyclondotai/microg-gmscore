/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.mdisync.internal;

import com.google.android.gms.common.api.ApiMetadata;
import com.google.android.gms.common.api.Status;
import com.google.android.gms.mdisync.internal.SyncResult;

interface IMdiSyncCallbacks {
    oneway void onSyncComplete(in Status status, in SyncResult result, in ApiMetadata apiMetadata) = 0;
}
