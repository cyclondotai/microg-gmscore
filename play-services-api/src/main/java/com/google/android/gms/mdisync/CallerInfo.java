/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.mdisync;

import android.os.Parcel;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.gms.common.internal.safeparcel.AbstractSafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelableCreatorAndWriter;

import org.microg.gms.common.Hide;

@Hide
@SafeParcelable.Class
public class CallerInfo extends AbstractSafeParcelable {
    @Field(1)
    @Nullable
    public final String instanceId;

    @Field(2)
    public final long callerVersion;

    @Constructor
    public CallerInfo(@Param(1) @Nullable String instanceId, @Param(2) long callerVersion) {
        this.instanceId = instanceId;
        this.callerVersion = callerVersion;
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<CallerInfo> CREATOR = findCreator(CallerInfo.class);
}
