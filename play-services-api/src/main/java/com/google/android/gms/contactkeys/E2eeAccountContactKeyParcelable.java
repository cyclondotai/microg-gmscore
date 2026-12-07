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

/** A key of a remote account (for Messages: a phone number) with the contacts it is attached to. */
@Hide
@SafeParcelable.Class
public class E2eeAccountContactKeyParcelable extends AbstractSafeParcelable {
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
    public final int localVerificationState;
    @Field(7)
    public final int remoteVerificationState;
    @Field(8)
    public final List<ContactInfoParcelable> contactInfos;

    @Constructor
    public E2eeAccountContactKeyParcelable(@Param(1) String deviceId, @Param(2) String accountId, @Param(3) String ownerPackageName,
                                           @Param(4) long timeUpdated, @Param(5) byte[] keyValue, @Param(6) int localVerificationState,
                                           @Param(7) int remoteVerificationState, @Param(8) List<ContactInfoParcelable> contactInfos) {
        this.deviceId = deviceId;
        this.accountId = accountId;
        this.ownerPackageName = ownerPackageName;
        this.timeUpdated = timeUpdated;
        this.keyValue = keyValue;
        this.localVerificationState = localVerificationState;
        this.remoteVerificationState = remoteVerificationState;
        this.contactInfos = contactInfos == null ? Collections.emptyList() : contactInfos;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof E2eeAccountContactKeyParcelable)) return false;
        E2eeAccountContactKeyParcelable that = (E2eeAccountContactKeyParcelable) o;
        return timeUpdated == that.timeUpdated && localVerificationState == that.localVerificationState
                && remoteVerificationState == that.remoteVerificationState && Objects.equals(deviceId, that.deviceId)
                && Objects.equals(accountId, that.accountId) && Objects.equals(ownerPackageName, that.ownerPackageName)
                && Arrays.equals(keyValue, that.keyValue) && contactInfos.equals(that.contactInfos);
    }

    @Override
    public int hashCode() {
        return Objects.hash(deviceId, accountId, ownerPackageName, timeUpdated, Arrays.hashCode(keyValue), localVerificationState,
                remoteVerificationState, contactInfos);
    }

    @NonNull
    @Override
    public String toString() {
        return "E2eeAccountContactKeyParcelable{deviceId=" + deviceId + ", owner=" + ownerPackageName + ", keyBytes="
                + (keyValue == null ? 0 : keyValue.length) + ", local=" + localVerificationState + ", remote=" + remoteVerificationState
                + ", contacts=" + contactInfos.size() + "}";
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<E2eeAccountContactKeyParcelable> CREATOR = findCreator(E2eeAccountContactKeyParcelable.class);
}
