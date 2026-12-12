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
public class GetAsterismConsentResponse extends AbstractSafeParcelable {
    @Field(1)
    public final int requestCode;
    /** {@link AsterismClient#CONSENT_UNKNOWN}, {@link AsterismClient#CONSENT_CONSENTED} or {@link AsterismClient#CONSENT_NOT_CONSENTED}. */
    @Field(2)
    public final int consentValue;
    /** Play services' Instance ID token for the Asterism project. */
    @Field(3)
    @Nullable
    public final String iidToken;
    /** The Instance ID the token belongs to. */
    @Field(4)
    @Nullable
    public final String instanceId;
    @Field(5)
    public final int consentVersion;

    @Constructor
    public GetAsterismConsentResponse(@Param(1) int requestCode, @Param(2) int consentValue, @Param(3) @Nullable String iidToken,
                                      @Param(4) @Nullable String instanceId, @Param(5) int consentVersion) {
        this.requestCode = requestCode;
        this.consentValue = consentValue;
        this.iidToken = iidToken;
        this.instanceId = instanceId;
        this.consentVersion = consentVersion;
    }

    @NonNull
    @Override
    public String toString() {
        return "GetAsterismConsentResponse{requestCode=" + requestCode + ", consentValue=" + consentValue
                + ", consentVersion=" + consentVersion + ", hasToken=" + (iidToken != null && !iidToken.isEmpty()) + "}";
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<GetAsterismConsentResponse> CREATOR = findCreator(GetAsterismConsentResponse.class);
}
