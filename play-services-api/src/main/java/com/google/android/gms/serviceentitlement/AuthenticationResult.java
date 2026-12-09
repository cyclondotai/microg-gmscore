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
 * The result of an {@link AuthenticationRequest}.
 */
@Hide
@SafeParcelable.Class
public class AuthenticationResult extends AbstractSafeParcelable {
    /** The entitlement server's authentication token, or {@code null}. */
    @Field(1)
    public final AuthenticationToken token;
    /** The OpenID Connect server URL, for {@code requestOidcAuthenticationServer}. */
    @Field(2)
    public final String oidcServerUrl;
    /** Why the request failed, or {@code null}. */
    @Field(3)
    public final AuthenticationException exception;

    @Constructor
    public AuthenticationResult(@Param(1) AuthenticationToken token, @Param(2) String oidcServerUrl,
                                @Param(3) AuthenticationException exception) {
        this.token = token;
        this.oidcServerUrl = oidcServerUrl;
        this.exception = exception;
    }

    @NonNull
    @Override
    public String toString() {
        // token stays out of logs.
        return "AuthenticationResult{oidcServerUrl=" + oidcServerUrl + ", exception=" + exception + "}";
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<AuthenticationResult> CREATOR = findCreator(AuthenticationResult.class);
}
