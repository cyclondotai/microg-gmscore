/*
 * SPDX-FileCopyrightText: 2021, microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.cast.internal;

import com.google.android.gms.common.api.ApiMetadata;

interface IBundleCallback {
    // Clients check that they read all data, so pass ApiMetadata.SKIP to the ones that did not send any metadata themselves.
    oneway void onBundle(in Bundle bundle, in ApiMetadata apiMetadata) = 0;
}
