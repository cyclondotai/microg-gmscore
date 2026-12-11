/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.cast.framework;

import org.microg.gms.common.Hide;
import org.microg.safeparcel.AutoSafeParcelable;

@Hide
public class CastFeatureVersions extends AutoSafeParcelable {
    @Field(2)
    public int persistentCastIconVersion;

    public static final Creator<CastFeatureVersions> CREATOR = new AutoCreator<CastFeatureVersions>(CastFeatureVersions.class);
}
