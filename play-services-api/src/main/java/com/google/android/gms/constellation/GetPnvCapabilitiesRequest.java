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

/** Asks which phone number verification methods each active SIM supports. */
@Hide
@SafeParcelable.Class
public class GetPnvCapabilitiesRequest extends AbstractSafeParcelable {
    @Field(1)
    @Nullable
    public final String policyId;
    /** Verification methods to report ({@link VerificationCapability#METHOD_TS43} is the only one Play services 26.45 reports). */
    @Field(2)
    @Nullable
    public final List<Integer> verificationMethods;
    /** SIM slot indexes to report, or null for every active SIM. */
    @Field(3)
    @Nullable
    public final List<Integer> simSlotIndexes;

    @Constructor
    public GetPnvCapabilitiesRequest(@Param(1) @Nullable String policyId, @Param(2) @Nullable List<Integer> verificationMethods,
                                     @Param(3) @Nullable List<Integer> simSlotIndexes) {
        this.policyId = policyId;
        this.verificationMethods = verificationMethods;
        this.simSlotIndexes = simSlotIndexes;
    }

    @NonNull
    @Override
    public String toString() {
        return "GetPnvCapabilitiesRequest{policyId=" + policyId + ", verificationMethods=" + verificationMethods + ", simSlotIndexes=" + simSlotIndexes + "}";
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<GetPnvCapabilitiesRequest> CREATOR = findCreator(GetPnvCapabilitiesRequest.class);
}
