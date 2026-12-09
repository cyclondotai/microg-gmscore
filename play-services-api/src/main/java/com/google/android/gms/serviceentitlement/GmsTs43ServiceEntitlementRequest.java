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
 * The TS.43 request parameters. Google Messages sets the entitlement version, IMEI, device names, its TS.43 app name
 * and app ID {@code ap2014}, {@code application/json} and the SIM's GID1.
 */
@Hide
@SafeParcelable.Class
public class GmsTs43ServiceEntitlementRequest extends AbstractSafeParcelable {
    /** The configuration version ({@code vers}); 0 asks for a new configuration. */
    @Field(1)
    public final int configurationVersion;
    /** The TS.43 version ({@code entitlement_version}), such as {@code 12.0}. */
    @Field(2)
    public final String entitlementVersion;
    /** An authentication token for fast re-authentication, or empty for EAP-AKA. */
    @Field(3)
    public final String authenticationToken;
    /** A temporary token to authenticate with, or empty. */
    @Field(4)
    public final String temporaryToken;
    /** The IMEI ({@code terminal_id}); empty means this phone's IMEI. */
    @Field(5)
    public final String terminalId;
    /** The manufacturer ({@code terminal_vendor}, first 4 characters sent). */
    @Field(6)
    public final String terminalVendor;
    /** The model ({@code terminal_model}, first 10 characters sent). */
    @Field(7)
    public final String terminalModel;
    /** The Android version ({@code terminal_sw_version}, first 20 characters sent). */
    @Field(8)
    public final String terminalSoftwareVersion;
    /** The TS.43 application name ({@code app_name}). */
    @Field(9)
    public final String appName;
    /** The TS.43 application ID ({@code app}), such as {@code ap2014}. */
    @Field(10)
    public final String appId;
    /** The application version ({@code app_version}). */
    @Field(11)
    public final String appVersion;
    /** The {@code Accept} type of the final response, such as {@code application/json}. */
    @Field(12)
    public final String acceptContentType;
    /** The {@code boost_type} parameter. */
    @Field(13)
    public final String boostType;
    /** The SIM's GID1, sent as {@code GID1} for entitlement version 12 and later. */
    @Field(14)
    public final String gid1;

    @Constructor
    public GmsTs43ServiceEntitlementRequest(@Param(1) int configurationVersion, @Param(2) String entitlementVersion,
                                            @Param(3) String authenticationToken, @Param(4) String temporaryToken,
                                            @Param(5) String terminalId, @Param(6) String terminalVendor,
                                            @Param(7) String terminalModel, @Param(8) String terminalSoftwareVersion,
                                            @Param(9) String appName, @Param(10) String appId,
                                            @Param(11) String appVersion, @Param(12) String acceptContentType,
                                            @Param(13) String boostType, @Param(14) String gid1) {
        this.configurationVersion = configurationVersion;
        this.entitlementVersion = entitlementVersion;
        this.authenticationToken = authenticationToken;
        this.temporaryToken = temporaryToken;
        this.terminalId = terminalId;
        this.terminalVendor = terminalVendor;
        this.terminalModel = terminalModel;
        this.terminalSoftwareVersion = terminalSoftwareVersion;
        this.appName = appName;
        this.appId = appId;
        this.appVersion = appVersion;
        this.acceptContentType = acceptContentType;
        this.boostType = boostType;
        this.gid1 = gid1;
    }

    @NonNull
    @Override
    public String toString() {
        // Device identifiers and server messages stay out of logs.
        return "GmsTs43ServiceEntitlementRequest{configurationVersion=" + configurationVersion
                + ", entitlementVersion=" + entitlementVersion + ", terminalVendor=" + terminalVendor
                + ", terminalModel=" + terminalModel + ", terminalSoftwareVersion=" + terminalSoftwareVersion
                + ", appId=" + appId + ", appVersion=" + appVersion + ", acceptContentType=" + acceptContentType
                + ", boostType=" + boostType + "}";
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<GmsTs43ServiceEntitlementRequest> CREATOR = findCreator(GmsTs43ServiceEntitlementRequest.class);
}
