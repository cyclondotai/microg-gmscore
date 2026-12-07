/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package com.google.android.gms.constellation;

import android.os.Bundle;
import android.os.Parcel;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.gms.common.internal.safeparcel.AbstractSafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelableCreatorAndWriter;

import org.microg.gms.common.Hide;

@Hide
@SafeParcelable.Class
public class VerifyPhoneNumberResponse extends AbstractSafeParcelable {
    @Field(1)
    @Nullable
    public final PhoneNumberVerification[] verifications;
    @Field(2)
    @Nullable
    public final Bundle extras;

    @Constructor
    public VerifyPhoneNumberResponse(@Param(1) @Nullable PhoneNumberVerification[] verifications, @Param(2) @Nullable Bundle extras) {
        this.verifications = verifications;
        this.extras = extras;
    }

    @NonNull
    @Override
    public String toString() {
        return "VerifyPhoneNumberResponse{verifications=" + (verifications == null ? 0 : verifications.length) + "}";
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<VerifyPhoneNumberResponse> CREATOR = findCreator(VerifyPhoneNumberResponse.class);
}
