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

/** A SIM a verification request targets. Play services passes these on to its verification flow unread. */
@Hide
@SafeParcelable.Class
public class ImsiRequest extends AbstractSafeParcelable {
    /** Presumably the subscriber ID (IMSI) of the targeted SIM. */
    @Field(1)
    @Nullable
    public final String imsi;
    @Field(2)
    @Nullable
    public final String unknownString2;

    @Constructor
    public ImsiRequest(@Param(1) @Nullable String imsi, @Param(2) @Nullable String unknownString2) {
        this.imsi = imsi;
        this.unknownString2 = unknownString2;
    }

    @NonNull
    @Override
    public String toString() {
        return "ImsiRequest{hasImsi=" + (imsi != null && !imsi.isEmpty()) + "}";
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<ImsiRequest> CREATOR = findCreator(ImsiRequest.class);
}
