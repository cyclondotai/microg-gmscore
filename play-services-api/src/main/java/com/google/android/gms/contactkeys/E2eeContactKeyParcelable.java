/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package com.google.android.gms.contactkeys;

import android.os.Parcel;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.gms.common.internal.safeparcel.AbstractSafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelableCreatorAndWriter;

import org.microg.gms.common.Hide;

import java.util.Arrays;
import java.util.Objects;

/** A contact's end-to-end encryption key as one app stored it, like Android 15's {@code E2eeContactKey}. */
@Hide
@SafeParcelable.Class
public class E2eeContactKeyParcelable extends AbstractSafeParcelable {
    public static final int VERIFICATION_STATE_UNVERIFIED = 0;
    public static final int VERIFICATION_STATE_VERIFICATION_FAILED = 1;
    public static final int VERIFICATION_STATE_VERIFIED = 2;

    @Field(1)
    public final String lookupKey;
    @Field(2)
    public final String deviceId;
    @Field(3)
    public final String accountId;
    @Field(4)
    public final String ownerPackageName;
    @Field(5)
    public final long timeUpdated;
    @Field(6)
    public final byte[] keyValue;
    @Field(7)
    public final int localVerificationState;
    @Field(8)
    public final int remoteVerificationState;
    @Field(9)
    @Nullable
    public final String displayName;
    @Field(10)
    @Nullable
    public final String phoneNumber;
    @Field(11)
    @Nullable
    public final String emailAddress;

    @Constructor
    public E2eeContactKeyParcelable(@Param(1) String lookupKey, @Param(2) String deviceId, @Param(3) String accountId,
                                    @Param(4) String ownerPackageName, @Param(5) long timeUpdated, @Param(6) byte[] keyValue,
                                    @Param(7) int localVerificationState, @Param(8) int remoteVerificationState,
                                    @Param(9) @Nullable String displayName, @Param(10) @Nullable String phoneNumber,
                                    @Param(11) @Nullable String emailAddress) {
        this.lookupKey = lookupKey;
        this.deviceId = deviceId;
        this.accountId = accountId;
        this.ownerPackageName = ownerPackageName;
        this.timeUpdated = timeUpdated;
        this.keyValue = keyValue;
        this.localVerificationState = localVerificationState;
        this.remoteVerificationState = remoteVerificationState;
        this.displayName = displayName;
        this.phoneNumber = phoneNumber;
        this.emailAddress = emailAddress;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof E2eeContactKeyParcelable)) return false;
        E2eeContactKeyParcelable that = (E2eeContactKeyParcelable) o;
        return timeUpdated == that.timeUpdated && localVerificationState == that.localVerificationState
                && remoteVerificationState == that.remoteVerificationState && Objects.equals(lookupKey, that.lookupKey)
                && Objects.equals(deviceId, that.deviceId) && Objects.equals(accountId, that.accountId)
                && Objects.equals(ownerPackageName, that.ownerPackageName) && Arrays.equals(keyValue, that.keyValue)
                && Objects.equals(displayName, that.displayName) && Objects.equals(phoneNumber, that.phoneNumber)
                && Objects.equals(emailAddress, that.emailAddress);
    }

    @Override
    public int hashCode() {
        return Objects.hash(lookupKey, deviceId, accountId, ownerPackageName, timeUpdated, Arrays.hashCode(keyValue),
                localVerificationState, remoteVerificationState, displayName, phoneNumber, emailAddress);
    }

    @NonNull
    @Override
    public String toString() {
        return "E2eeContactKeyParcelable{lookupKey=" + lookupKey + ", deviceId=" + deviceId + ", owner=" + ownerPackageName
                + ", keyBytes=" + (keyValue == null ? 0 : keyValue.length) + ", local=" + localVerificationState
                + ", remote=" + remoteVerificationState + "}";
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<E2eeContactKeyParcelable> CREATOR = findCreator(E2eeContactKeyParcelable.class);
}
