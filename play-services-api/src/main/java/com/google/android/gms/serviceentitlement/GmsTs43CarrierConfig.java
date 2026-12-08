/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package com.google.android.gms.serviceentitlement;

import android.net.Network;
import android.os.Parcel;

import androidx.annotation.NonNull;

import com.google.android.gms.common.internal.safeparcel.AbstractSafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelableCreatorAndWriter;

import org.microg.gms.common.Hide;

/**
 * How to reach a carrier's TS.43 entitlement server. Google Messages fills it from its own carrier configuration.
 */
@Hide
@SafeParcelable.Class
public class GmsTs43CarrierConfig extends AbstractSafeParcelable {
    /** The entitlement server (ES) URL. */
    @Field(1)
    public final String serverUrl;
    /** The client name in the {@code User-Agent}, such as {@code CLIENT-TS43-PRD}; often empty. */
    @Field(2)
    public final String clientTs43;
    /** Sends the request parameters as a JSON body instead of a query string. */
    @Field(3)
    public final boolean useHttpPost;
    /** Connect and read timeout in seconds; 0 means 30. */
    @Field(4)
    public final int timeoutInSec;
    /** The realm in the EAP-AKA identity; empty means {@code nai.epc}. */
    @Field(5)
    public final String eapAkaRealm;
    /** The network to use, or {@code null} for the default network. */
    @Field(6)
    public final Network network;

    @Constructor
    public GmsTs43CarrierConfig(@Param(1) String serverUrl, @Param(2) String clientTs43, @Param(3) boolean useHttpPost,
                                @Param(4) int timeoutInSec, @Param(5) String eapAkaRealm, @Param(6) Network network) {
        this.serverUrl = serverUrl;
        this.clientTs43 = clientTs43;
        this.useHttpPost = useHttpPost;
        this.timeoutInSec = timeoutInSec;
        this.eapAkaRealm = eapAkaRealm;
        this.network = network;
    }

    @NonNull
    @Override
    public String toString() {
        return "GmsTs43CarrierConfig{serverUrl=" + serverUrl + ", clientTs43=" + clientTs43 + ", useHttpPost="
                + useHttpPost + ", timeoutInSec=" + timeoutInSec + ", eapAkaRealm=" + eapAkaRealm + ", network="
                + network + "}";
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<GmsTs43CarrierConfig> CREATOR = findCreator(GmsTs43CarrierConfig.class);
}
