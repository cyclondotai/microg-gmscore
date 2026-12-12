/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.cast.internal;

import org.microg.gms.common.Hide;
import org.microg.safeparcel.AutoSafeParcelable;

import java.util.Arrays;

/**
 * What a Cast device says about itself in its device information.
 */
@Hide
public class CastEurekaInfo extends AutoSafeParcelable {
    @Field(2)
    public int version;
    @Field(3)
    public boolean multizoneSupported;
    @Field(4)
    public boolean virtualRemoteSupported;
    @Field(5)
    public String manufacturer;
    @Field(6)
    public String productName;
    @Field(7)
    public String buildType;
    @Field(8)
    public String castBuildVersion;
    @Field(9)
    public String systemBuildNumber;
    @Field(10)
    public boolean multiplexSupported;
    @Field(11)
    public boolean wakeOnLanSupported;
    @Field(12)
    public boolean interactiveCastSupported;

    private Object[] values() {
        return new Object[]{version, multizoneSupported, virtualRemoteSupported, manufacturer, productName, buildType, castBuildVersion, systemBuildNumber, multiplexSupported, wakeOnLanSupported, interactiveCastSupported};
    }

    @Override
    public boolean equals(Object o) {
        return this == o || (o instanceof CastEurekaInfo && Arrays.equals(values(), ((CastEurekaInfo) o).values()));
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(values());
    }

    public static final Creator<CastEurekaInfo> CREATOR = new AutoCreator<CastEurekaInfo>(CastEurekaInfo.class);
}
