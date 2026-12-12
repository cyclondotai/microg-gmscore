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
 * An EAP-AKA or OpenID Connect entitlement authentication request (transactions 1 to 3). Play
 * services serves these only to apps on its own hosting allowlist; microG answers them with {@code 51501}.
 */
@Hide
@SafeParcelable.Class
public class AuthenticationRequest extends AbstractSafeParcelable {
    /** The SIM's Android carrier ID. */
    @Field(1)
    public final int carrierId;
    /** The calling app's version. */
    @Field(2)
    public final String appVersion;
    /** The SIM slot. */
    @Field(3)
    public final int slotIndex;
    /** The TS.43 entitlement server URL. */
    @Field(4)
    public final String entitlementServerAddress;
    /** The TS.43 entitlement version, such as {@code 12.0}. */
    @Field(5)
    public final String entitlementVersion;
    /** The TS.43 application ID, such as {@code ap2004}. */
    @Field(6)
    public final String appId;
    /** The OpenID Connect authentication endpoint (AES) URL. */
    @Field(7)
    public final String aesUrl;

    @Constructor
    public AuthenticationRequest(@Param(1) int carrierId, @Param(2) String appVersion, @Param(3) int slotIndex,
                                 @Param(4) String entitlementServerAddress, @Param(5) String entitlementVersion,
                                 @Param(6) String appId, @Param(7) String aesUrl) {
        this.carrierId = carrierId;
        this.appVersion = appVersion;
        this.slotIndex = slotIndex;
        this.entitlementServerAddress = entitlementServerAddress;
        this.entitlementVersion = entitlementVersion;
        this.appId = appId;
        this.aesUrl = aesUrl;
    }

    @NonNull
    @Override
    public String toString() {
        return "AuthenticationRequest{carrierId=" + carrierId + ", appVersion=" + appVersion + ", slotIndex="
                + slotIndex + ", entitlementServerAddress=" + entitlementServerAddress + ", entitlementVersion="
                + entitlementVersion + ", appId=" + appId + ", aesUrl=" + aesUrl + "}";
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<AuthenticationRequest> CREATOR = findCreator(AuthenticationRequest.class);
}
