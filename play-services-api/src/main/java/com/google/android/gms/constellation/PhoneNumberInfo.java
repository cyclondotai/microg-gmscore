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

/** A verified phone number in the shape of the first verification API ({@code verifyPhoneNumberV1}). */
@Hide
@SafeParcelable.Class
public class PhoneNumberInfo extends AbstractSafeParcelable {
    @Field(1)
    public final int versionCode;
    @Field(2)
    @Nullable
    public final String phoneNumber;
    @Field(3)
    @Nullable
    public final Long verificationTimeMillis;
    /** {@code id_token}, {@code rcs_state}, {@code sim_slot_index} and {@code verification_method}. */
    @Field(4)
    @Nullable
    public final Bundle extras;

    public PhoneNumberInfo(@Nullable String phoneNumber, @Nullable Long verificationTimeMillis, @Nullable Bundle extras) {
        this(1, phoneNumber, verificationTimeMillis, extras);
    }

    @Constructor
    public PhoneNumberInfo(@Param(1) int versionCode, @Param(2) @Nullable String phoneNumber,
                           @Param(3) @Nullable Long verificationTimeMillis, @Param(4) @Nullable Bundle extras) {
        this.versionCode = versionCode;
        this.phoneNumber = phoneNumber;
        this.verificationTimeMillis = verificationTimeMillis;
        this.extras = extras;
    }

    @NonNull
    @Override
    public String toString() {
        return "PhoneNumberInfo{hasNumber=" + (phoneNumber != null && !phoneNumber.isEmpty()) + ", verificationTimeMillis=" + verificationTimeMillis + "}";
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<PhoneNumberInfo> CREATOR = findCreator(PhoneNumberInfo.class);
}
