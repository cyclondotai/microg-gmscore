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

/** Asks for an ID token (a signed statement of the verified number) bound to the caller's certificate and a nonce. */
@Hide
@SafeParcelable.Class
public class IdTokenRequest extends AbstractSafeParcelable {
    @Field(1)
    @Nullable
    public final String certificateHash;
    @Field(2)
    @Nullable
    public final String tokenNonce;

    @Constructor
    public IdTokenRequest(@Param(1) @Nullable String certificateHash, @Param(2) @Nullable String tokenNonce) {
        this.certificateHash = certificateHash;
        this.tokenNonce = tokenNonce;
    }

    @NonNull
    @Override
    public String toString() {
        return "IdTokenRequest{certificateHash=" + certificateHash + ", hasNonce=" + (tokenNonce != null && !tokenNonce.isEmpty()) + "}";
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<IdTokenRequest> CREATOR = findCreator(IdTokenRequest.class);
}
