/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package com.google.android.gms.serviceentitlement;

import android.os.Parcel;

import androidx.annotation.NonNull;

import com.google.android.gms.common.internal.safeparcel.AbstractSafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelableCreatorAndWriter;

import org.microg.gms.common.Hide;

/**
 * The result of a temporary-token request: the entitlement server's raw response, or why it failed.
 */
@Hide
@SafeParcelable.Class
public class TempTokenBundle extends AbstractSafeParcelable {
    /** The raw body of the server's {@code AcquireTemporaryToken} response, from which Google Messages reads the token;
     * empty on failure. */
    @Field(1)
    public final String rawResponse;
    /** Why the request failed, or {@code null}. */
    @Field(2)
    public final AuthenticationException exception;
    /** How long authentication took, in milliseconds, or -1. */
    @Field(3)
    public final long authenticationMillis;
    /** How long the temporary-token request took, in milliseconds, or -1. */
    @Field(4)
    public final long temporaryTokenMillis;

    @Constructor
    public TempTokenBundle(@Param(1) String rawResponse, @Param(2) AuthenticationException exception,
                           @Param(3) long authenticationMillis, @Param(4) long temporaryTokenMillis) {
        this.rawResponse = rawResponse;
        this.exception = exception;
        this.authenticationMillis = authenticationMillis;
        this.temporaryTokenMillis = temporaryTokenMillis;
    }

    @NonNull
    @Override
    public String toString() {
        // rawResponse stays out of logs.
        return "TempTokenBundle{exception=" + exception + ", authenticationMillis=" + authenticationMillis
                + ", temporaryTokenMillis=" + temporaryTokenMillis + "}";
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<TempTokenBundle> CREATOR = findCreator(TempTokenBundle.class);
}
