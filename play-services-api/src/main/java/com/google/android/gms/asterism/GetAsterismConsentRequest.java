/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package com.google.android.gms.asterism;

import android.os.Parcel;

import androidx.annotation.NonNull;

import com.google.android.gms.common.internal.safeparcel.AbstractSafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelableCreatorAndWriter;

import org.microg.gms.common.Hide;

/** Asks for the consent an Asterism client (an app that uses verified phone numbers) recorded for this device. */
@Hide
@SafeParcelable.Class
public class GetAsterismConsentRequest extends AbstractSafeParcelable {
    /** The caller's own request number, echoed in the response. */
    @Field(1)
    public final int requestCode;
    /** {@link AsterismClient#MESSAGES} or {@link AsterismClient#CLIENT_2}. */
    @Field(2)
    public final int asterismClient;

    @Constructor
    public GetAsterismConsentRequest(@Param(1) int requestCode, @Param(2) int asterismClient) {
        this.requestCode = requestCode;
        this.asterismClient = asterismClient;
    }

    @NonNull
    @Override
    public String toString() {
        return "GetAsterismConsentRequest{requestCode=" + requestCode + ", asterismClient=" + asterismClient + "}";
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<GetAsterismConsentRequest> CREATOR = findCreator(GetAsterismConsentRequest.class);
}
