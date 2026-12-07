/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package com.google.android.gms.contactkeys;

import android.os.Parcel;

import androidx.annotation.NonNull;

import com.google.android.gms.common.internal.safeparcel.AbstractSafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelableCreatorAndWriter;

import org.microg.gms.common.Hide;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * One key of {@code updateAllE2eeAccountKeys}. It never crosses the binder on its own: each row of that call's
 * DataHolder holds one, serialized with {@code SafeParcelableSerializer}, in the column {@code accountKeyInfo}.
 */
@Hide
@SafeParcelable.Class
public class E2eeAccountKeyInfo extends AbstractSafeParcelable {
    @Field(1)
    public final String deviceId;
    @Field(2)
    public final String accountId;
    @Field(3)
    public final byte[] keyValue;
    @Field(4)
    public final List<ContactInfoParcelable> contactInfos;

    @Constructor
    public E2eeAccountKeyInfo(@Param(1) String deviceId, @Param(2) String accountId, @Param(3) byte[] keyValue,
                              @Param(4) List<ContactInfoParcelable> contactInfos) {
        this.deviceId = deviceId;
        this.accountId = accountId;
        this.keyValue = keyValue;
        this.contactInfos = contactInfos == null ? Collections.emptyList() : contactInfos;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof E2eeAccountKeyInfo)) return false;
        E2eeAccountKeyInfo that = (E2eeAccountKeyInfo) o;
        return Objects.equals(deviceId, that.deviceId) && Objects.equals(accountId, that.accountId) && Arrays.equals(keyValue, that.keyValue)
                && contactInfos.equals(that.contactInfos);
    }

    @Override
    public int hashCode() {
        return Objects.hash(deviceId, accountId, Arrays.hashCode(keyValue), contactInfos);
    }

    @NonNull
    @Override
    public String toString() {
        return "E2eeAccountKeyInfo{deviceId=" + deviceId + ", keyBytes=" + (keyValue == null ? 0 : keyValue.length)
                + ", contacts=" + contactInfos.size() + "}";
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<E2eeAccountKeyInfo> CREATOR = findCreator(E2eeAccountKeyInfo.class);
}
