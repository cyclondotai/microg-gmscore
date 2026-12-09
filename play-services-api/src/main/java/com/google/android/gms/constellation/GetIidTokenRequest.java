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

/**
 * Asks Constellation for Play services' own Instance ID token, registered for a sender (Google Cloud project number).
 * Google Messages sends project 466216207879 before RCS provisioning ("GMSCoreIIDToken").
 */
@Hide
@SafeParcelable.Class
public class GetIidTokenRequest extends AbstractSafeParcelable {
    /** The sender (project number) the token is registered for; Play services' default project when null. */
    @Field(1)
    @Nullable
    public final Long projectNumber;
    /** Asks for a new token. Play services 26.45 ignores it unless a server flag enables it. */
    @Field(2)
    public final boolean forceRefresh;

    @Constructor
    public GetIidTokenRequest(@Param(1) @Nullable Long projectNumber, @Param(2) boolean forceRefresh) {
        this.projectNumber = projectNumber;
        this.forceRefresh = forceRefresh;
    }

    @NonNull
    @Override
    public String toString() {
        return "GetIidTokenRequest{projectNumber=" + projectNumber + ", forceRefresh=" + forceRefresh + "}";
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<GetIidTokenRequest> CREATOR = findCreator(GetIidTokenRequest.class);
}
