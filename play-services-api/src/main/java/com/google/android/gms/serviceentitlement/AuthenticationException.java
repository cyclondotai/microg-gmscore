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
 * Why a Service Entitlement request failed. Despite its name this is a parcel, not a {@link Throwable}: Play services
 * returns it inside {@link TempTokenBundle} and {@link AuthenticationResult}, and Google Messages turns it into its own
 * exception and decides from {@link #httpStatusCode} and {@link #stage} whether the carrier is ineligible for TS.43.
 */
@Hide
@SafeParcelable.Class
public class AuthenticationException extends AbstractSafeParcelable {
    /** The failure was not in a TS.43 exchange (validation, missing service). */
    public static final int STAGE_NONE = 0;
    /** The failure was in the EAP-AKA authentication that obtains the authentication token. */
    public static final int STAGE_AUTHENTICATION = 1;
    /** The failure was in the {@code AcquireTemporaryToken} request. */
    public static final int STAGE_TEMPORARY_TOKEN = 2;

    /** The Service Entitlement status code, 51500 to 51512 (the same code as the call's {@code Status}). */
    @Field(1)
    public final int errorCode;
    /** The HTTP status of the entitlement server's failing response, or -1 when there was none. */
    @Field(2)
    public final int httpStatusCode;
    /** The failing response's {@code Retry-After} header, or an empty string. */
    @Field(3)
    public final String retryAfter;
    /** A description for logs. */
    @Field(4)
    public final String message;
    /** The failing response's body, or an empty string. */
    @Field(5)
    public final String errorHttpBody;
    /** Where the exchange failed: {@link #STAGE_AUTHENTICATION}, {@link #STAGE_TEMPORARY_TOKEN} or
     * {@link #STAGE_NONE}. */
    @Field(6)
    public final int stage;

    @Constructor
    public AuthenticationException(@Param(1) int errorCode, @Param(2) int httpStatusCode, @Param(3) String retryAfter,
                                   @Param(4) String message, @Param(5) String errorHttpBody, @Param(6) int stage) {
        this.errorCode = errorCode;
        this.httpStatusCode = httpStatusCode;
        this.retryAfter = retryAfter;
        this.message = message;
        this.errorHttpBody = errorHttpBody;
        this.stage = stage;
    }

    @NonNull
    @Override
    public String toString() {
        // errorHttpBody stays out of logs.
        return "AuthenticationException{errorCode=" + errorCode + ", httpStatusCode=" + httpStatusCode
                + ", retryAfter=" + retryAfter + ", message=" + message + ", stage=" + stage + "}";
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<AuthenticationException> CREATOR = findCreator(AuthenticationException.class);
}
