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
import java.util.Objects;

/** One of the owner's own end-to-end encryption keys as an app stored it, like Android 15's {@code E2eeSelfKey}. */
@Hide
@SafeParcelable.Class
public class E2eeSelfKeyParcelable extends AbstractSafeParcelable {
    @Field(1)
    public final String deviceId;
    @Field(2)
    public final String accountId;
    @Field(3)
    public final String ownerPackageName;
    @Field(4)
    public final long timeUpdated;
    @Field(5)
    public final byte[] keyValue;
    @Field(6)
    public final int remoteVerificationState;

    @Constructor
    public E2eeSelfKeyParcelable(@Param(1) String deviceId, @Param(2) String accountId, @Param(3) String ownerPackageName,
                                 @Param(4) long timeUpdated, @Param(5) byte[] keyValue, @Param(6) int remoteVerificationState) {
        this.deviceId = deviceId;
        this.accountId = accountId;
        this.ownerPackageName = ownerPackageName;
        this.timeUpdated = timeUpdated;
        this.keyValue = keyValue;
        this.remoteVerificationState = remoteVerificationState;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof E2eeSelfKeyParcelable)) return false;
        E2eeSelfKeyParcelable that = (E2eeSelfKeyParcelable) o;
        return timeUpdated == that.timeUpdated && remoteVerificationState == that.remoteVerificationState
                && Objects.equals(deviceId, that.deviceId) && Objects.equals(accountId, that.accountId)
                && Objects.equals(ownerPackageName, that.ownerPackageName) && Arrays.equals(keyValue, that.keyValue);
    }

    @Override
    public int hashCode() {
        return Objects.hash(deviceId, accountId, ownerPackageName, timeUpdated, Arrays.hashCode(keyValue), remoteVerificationState);
    }

    @NonNull
    @Override
    public String toString() {
        return "E2eeSelfKeyParcelable{deviceId=" + deviceId + ", owner=" + ownerPackageName + ", keyBytes="
                + (keyValue == null ? 0 : keyValue.length) + ", remote=" + remoteVerificationState + "}";
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<E2eeSelfKeyParcelable> CREATOR = findCreator(E2eeSelfKeyParcelable.class);
}
