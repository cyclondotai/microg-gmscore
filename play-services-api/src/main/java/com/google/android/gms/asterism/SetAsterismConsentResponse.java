/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package com.google.android.gms.asterism;

import android.os.Parcel;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.gms.common.internal.safeparcel.AbstractSafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelableCreatorAndWriter;

import org.microg.gms.common.Hide;

@Hide
@SafeParcelable.Class
public class SetAsterismConsentResponse extends AbstractSafeParcelable {
    @Field(1)
    public final int requestCode;
    @Field(2)
    @Nullable
    public final String iidToken;
    @Field(3)
    @Nullable
    public final String instanceId;

    @Constructor
    public SetAsterismConsentResponse(@Param(1) int requestCode, @Param(2) @Nullable String iidToken, @Param(3) @Nullable String instanceId) {
        this.requestCode = requestCode;
        this.iidToken = iidToken;
        this.instanceId = instanceId;
    }

    @NonNull
    @Override
    public String toString() {
        return "SetAsterismConsentResponse{requestCode=" + requestCode + ", hasToken=" + (iidToken != null && !iidToken.isEmpty()) + "}";
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<SetAsterismConsentResponse> CREATOR = findCreator(SetAsterismConsentResponse.class);
}
