/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.cast.firstparty.internal;

import com.google.android.gms.common.api.ApiMetadata;

interface ICastSettingsCallback {
    oneway void onCastSettings(in Bundle settings, in ApiMetadata apiMetadata) = 0;
}
