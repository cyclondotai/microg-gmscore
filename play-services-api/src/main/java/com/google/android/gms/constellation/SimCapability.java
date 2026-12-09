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

/** One active SIM and the verification methods it supports. */
@Hide
@SafeParcelable.Class
public class SimCapability extends AbstractSafeParcelable {
    @Field(1)
    public final int simSlotIndex;
    /** Base64 (no wrap) of SHA-256 over the subscriber ID (IMSI), or empty when it cannot be read. */
    @Field(2)
    @Nullable
    public final String imsiHash;
    /** Android carrier ID of the SIM ({@code TelephonyManager.getSimCarrierId()}). */
    @Field(3)
    public final int carrierId;
    @Field(4)
    @Nullable
    public final String simOperatorName;
    @Field(5)
    @Nullable
    public final List<VerificationCapability> verificationCapabilities;
    @Field(6)
    @Nullable
    public final String simCountryIso;

    @Constructor
    public SimCapability(@Param(1) int simSlotIndex, @Param(2) @Nullable String imsiHash, @Param(3) int carrierId,
                         @Param(4) @Nullable String simOperatorName,
                         @Param(5) @Nullable List<VerificationCapability> verificationCapabilities,
                         @Param(6) @Nullable String simCountryIso) {
        this.simSlotIndex = simSlotIndex;
        this.imsiHash = imsiHash;
        this.carrierId = carrierId;
        this.simOperatorName = simOperatorName;
        this.verificationCapabilities = verificationCapabilities;
        this.simCountryIso = simCountryIso;
    }

    @NonNull
    @Override
    public String toString() {
        return "SimCapability{simSlotIndex=" + simSlotIndex + ", carrierId=" + carrierId + ", simOperatorName=" + simOperatorName
                + ", simCountryIso=" + simCountryIso + ", verificationCapabilities=" + verificationCapabilities + "}";
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<SimCapability> CREATOR = findCreator(SimCapability.class);
}
