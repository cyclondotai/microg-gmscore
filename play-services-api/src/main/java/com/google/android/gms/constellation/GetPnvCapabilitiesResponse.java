/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package com.google.android.gms.constellation;

import android.os.Parcel;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.gms.common.internal.safeparcel.AbstractSafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelableCreatorAndWriter;

import org.microg.gms.common.Hide;

import java.util.List;

@Hide
@SafeParcelable.Class
public class GetPnvCapabilitiesResponse extends AbstractSafeParcelable {
    @Field(1)
    @Nullable
    public final List<SimCapability> simCapabilities;

    @Constructor
    public GetPnvCapabilitiesResponse(@Param(1) @Nullable List<SimCapability> simCapabilities) {
        this.simCapabilities = simCapabilities;
    }

    @NonNull
    @Override
    public String toString() {
        return "GetPnvCapabilitiesResponse{simCapabilities=" + simCapabilities + "}";
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<GetPnvCapabilitiesResponse> CREATOR = findCreator(GetPnvCapabilitiesResponse.class);
}
