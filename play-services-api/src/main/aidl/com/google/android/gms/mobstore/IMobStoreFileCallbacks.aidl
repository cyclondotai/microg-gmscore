/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.mobstore;

import com.google.android.gms.common.api.ApiMetadata;
import com.google.android.gms.common.api.Status;
import com.google.android.gms.mobstore.OpenFileDescriptorResponse;

interface IMobStoreFileCallbacks {
    oneway void onFileDescriptorOpened(in Status status, in OpenFileDescriptorResponse response, in ApiMetadata apiMetadata) = 0;
    oneway void onFileDeleted(in Status status, in ApiMetadata apiMetadata) = 1;
    oneway void onRenamed(in Status status, in ApiMetadata apiMetadata) = 2;
}
