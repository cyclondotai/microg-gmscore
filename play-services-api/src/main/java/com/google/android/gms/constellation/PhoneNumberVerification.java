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

/** One phone number and the state of its verification. */
@Hide
@SafeParcelable.Class
public class PhoneNumberVerification extends AbstractSafeParcelable {
    public static final int STATUS_UNKNOWN = 0;
    public static final int STATUS_VERIFIED = 1;

    public static final int METHOD_UNKNOWN = 0;

    @Field(1)
    @Nullable
    public final String phoneNumber;
    @Field(2)
    public final long verificationTimeMillis;
    @Field(3)
    public final int verificationMethod;
    @Field(4)
    public final int simSlotIndex;
    @Field(5)
    @Nullable
    public final String idToken;
    /** Extra values, such as {@code rcs_state}. */
    @Field(6)
    @Nullable
    public final Bundle extras;
    @Field(7)
    public final int verificationStatus;
    /** When the caller may try again (milliseconds since the epoch), -1 when not set. */
    @Field(8)
    public final long retryAfterMillis;

    @Constructor
    public PhoneNumberVerification(@Param(1) @Nullable String phoneNumber, @Param(2) long verificationTimeMillis,
                                   @Param(3) int verificationMethod, @Param(4) int simSlotIndex, @Param(5) @Nullable String idToken,
                                   @Param(6) @Nullable Bundle extras, @Param(7) int verificationStatus, @Param(8) long retryAfterMillis) {
        this.phoneNumber = phoneNumber;
        this.verificationTimeMillis = verificationTimeMillis;
        this.verificationMethod = verificationMethod;
        this.simSlotIndex = simSlotIndex;
        this.idToken = idToken;
        this.extras = extras;
        this.verificationStatus = verificationStatus;
        this.retryAfterMillis = retryAfterMillis;
    }

    @NonNull
    @Override
    public String toString() {
        return "PhoneNumberVerification{hasNumber=" + (phoneNumber != null && !phoneNumber.isEmpty())
                + ", verificationStatus=" + verificationStatus + ", verificationMethod=" + verificationMethod
                + ", simSlotIndex=" + simSlotIndex + ", verificationTimeMillis=" + verificationTimeMillis + "}";
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<PhoneNumberVerification> CREATOR = findCreator(PhoneNumberVerification.class);
}
