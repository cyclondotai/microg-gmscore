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

import java.util.List;

/**
 * A TS.43 authentication token with the cookies of the exchange that produced it.
 */
@Hide
@SafeParcelable.Class
public class AuthenticationToken extends AbstractSafeParcelable {
    /** The token. */
    @Field(1)
    public final String token;
    /** The cookies to send with requests that use the token. */
    @Field(2)
    public final List<String> cookies;
    /** How long the token is valid, in seconds. */
    @Field(3)
    public final long validity;

    @Constructor
    public AuthenticationToken(@Param(1) String token, @Param(2) List<String> cookies, @Param(3) long validity) {
        this.token = token;
        this.cookies = cookies;
        this.validity = validity;
    }

    @NonNull
    @Override
    public String toString() {
        // token, cookies stay out of logs.
        return "AuthenticationToken{validity=" + validity + "}";
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<AuthenticationToken> CREATOR = findCreator(AuthenticationToken.class);
}
