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

import java.util.List;

/**
 * Asks Constellation for this phone's verified number(s).
 * <p>
 * Google Messages sends policy {@code am_profiles} with mode {@link #MODE_ONE} after the owner agreed to phone number
 * verification in Messages.
 */
@Hide
@SafeParcelable.Class
public class VerifyPhoneNumberRequest extends AbstractSafeParcelable {
    /** Play services decides: a read of already verified numbers for read-only policies, otherwise a full verification. */
    public static final int MODE_DEFAULT = 0;
    /** The mode Google Messages uses; Play services runs the full verification for it. */
    public static final int MODE_ONE = 1;
    /** Only read numbers the server already verified for this device (no new verification). */
    public static final int MODE_READ_ONLY = 2;
    /** Only read numbers verified on this device before, without a server round trip. */
    public static final int MODE_LOCAL_READ = 3;

    @Field(1)
    @Nullable
    public final String policyId;
    /** Unknown; non-negative, Google Messages sends 0. */
    @Field(2)
    public final long unknownLong2;
    @Field(3)
    @Nullable
    public final IdTokenRequest idTokenRequest;
    /** Extra options, such as {@code phone_number_selection} and {@code rcs_read_option}. */
    @Field(4)
    @Nullable
    public final Bundle extras;
    @Field(5)
    @Nullable
    public final List<ImsiRequest> imsiRequests;
    /** Unknown; Google Messages' builder sets it to true. */
    @Field(6)
    public final boolean unknownBoolean6;
    @Field(7)
    public final int mode;
    /** Which verified numbers to return (0, 1, 2); Play services defaults to {@code [1]}. */
    @Field(8)
    @Nullable
    public final List<Integer> phoneNumberSelection;

    @Constructor
    public VerifyPhoneNumberRequest(@Param(1) @Nullable String policyId, @Param(2) long unknownLong2,
                                    @Param(3) @Nullable IdTokenRequest idTokenRequest, @Param(4) @Nullable Bundle extras,
                                    @Param(5) @Nullable List<ImsiRequest> imsiRequests, @Param(6) boolean unknownBoolean6,
                                    @Param(7) int mode, @Param(8) @Nullable List<Integer> phoneNumberSelection) {
        this.policyId = policyId;
        this.unknownLong2 = unknownLong2;
        this.idTokenRequest = idTokenRequest;
        this.extras = extras;
        this.imsiRequests = imsiRequests;
        this.unknownBoolean6 = unknownBoolean6;
        this.mode = mode;
        this.phoneNumberSelection = phoneNumberSelection;
    }

    @NonNull
    @Override
    public String toString() {
        return "VerifyPhoneNumberRequest{policyId=" + policyId + ", mode=" + mode + ", unknownLong2=" + unknownLong2
                + ", unknownBoolean6=" + unknownBoolean6 + ", idTokenRequest=" + idTokenRequest
                + ", imsiRequests=" + (imsiRequests == null ? 0 : imsiRequests.size())
                + ", phoneNumberSelection=" + phoneNumberSelection + "}";
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<VerifyPhoneNumberRequest> CREATOR = findCreator(VerifyPhoneNumberRequest.class);
}
