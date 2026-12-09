/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package com.google.android.gms.constellation;

import android.os.Parcel;

import androidx.annotation.NonNull;

import com.google.android.gms.common.internal.safeparcel.AbstractSafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelableCreatorAndWriter;

import org.microg.gms.common.Hide;

/** Whether a SIM supports one verification method. */
@Hide
@SafeParcelable.Class
public class VerificationCapability extends AbstractSafeParcelable {
    /** Carrier-backed verification (GSMA TS.43 temporary token), the method Firebase phone number verification uses. */
    public static final int METHOD_TS43 = 9;

    /** The SIM supports the method. */
    public static final int STATUS_SUPPORTED = 1;
    /** The SIM's carrier is not one the method works with. */
    public static final int STATUS_CARRIER_NOT_SUPPORTED = 2;
    /** The carrier is supported but the SIM is not ready. */
    public static final int STATUS_SIM_NOT_READY = 4;

    @Field(1)
    public final int verificationMethod;
    @Field(2)
    public final int capabilityStatus;

    @Constructor
    public VerificationCapability(@Param(1) int verificationMethod, @Param(2) int capabilityStatus) {
        this.verificationMethod = verificationMethod;
        this.capabilityStatus = capabilityStatus;
    }

    @NonNull
    @Override
    public String toString() {
        return "VerificationCapability{verificationMethod=" + verificationMethod + ", capabilityStatus=" + capabilityStatus + "}";
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<VerificationCapability> CREATOR = findCreator(VerificationCapability.class);
}
