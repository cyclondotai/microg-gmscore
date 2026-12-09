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

/** Play services' Instance ID token for the requested sender, with the instance ID and a client signature. */
@Hide
@SafeParcelable.Class
public class GetIidTokenResponse extends AbstractSafeParcelable {
    /** The registration token ({@code <instance ID>:<token>}). Google Messages reads only this field. */
    @Field(1)
    @Nullable
    public final String iidToken;
    /** The Instance ID (FID) the token belongs to. */
    @Field(2)
    @Nullable
    public final String instanceId;
    /** SHA256withECDSA signature over {@code <iidToken>:<seconds>:<nanos>} by Constellation's device key, or null. */
    @Field(3)
    @Nullable
    public final byte[] clientSignature;
    /** When {@link #clientSignature} was made (milliseconds since the epoch), 0 without a signature. */
    @Field(4)
    public final long signatureTimeMillis;

    @Constructor
    public GetIidTokenResponse(@Param(1) @Nullable String iidToken, @Param(2) @Nullable String instanceId,
                               @Param(3) @Nullable byte[] clientSignature, @Param(4) long signatureTimeMillis) {
        this.iidToken = iidToken;
        this.instanceId = instanceId;
        this.clientSignature = clientSignature;
        this.signatureTimeMillis = signatureTimeMillis;
    }

    @NonNull
    @Override
    public String toString() {
        // The token identifies this phone's Play services to Google; it stays out of logs.
        return "GetIidTokenResponse{hasToken=" + (iidToken != null && !iidToken.isEmpty()) + ", signed=" + (clientSignature != null) + "}";
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<GetIidTokenResponse> CREATOR = findCreator(GetIidTokenResponse.class);
}
