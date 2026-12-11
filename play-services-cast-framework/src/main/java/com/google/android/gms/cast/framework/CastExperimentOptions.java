/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.cast.framework;

import org.microg.gms.common.Hide;
import org.microg.safeparcel.AutoSafeParcelable;

@Hide
public class CastExperimentOptions extends AutoSafeParcelable {
    @Field(2)
    public boolean appVisibilityDetectorFixed;

    public static final Creator<CastExperimentOptions> CREATOR = new AutoCreator<CastExperimentOptions>(CastExperimentOptions.class);
}
