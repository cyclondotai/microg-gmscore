/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.mdisync.internal;

import android.os.Parcel;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.gms.common.internal.safeparcel.AbstractSafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelableCreatorAndWriter;
import com.google.android.gms.mdisync.SyncOptions;

import org.microg.gms.common.Hide;

@Hide
@SafeParcelable.Class
public class SyncRequest extends AbstractSafeParcelable {
    public static final int OPERATION_UNKNOWN = 0;
    public static final int OPERATION_PROFILE_FORCE_SYNC = 1;
    public static final int OPERATION_PROFILE_UPDATE_PERSON_ME = 2;
    public static final int OPERATION_PROFILE_UPDATE_PHOTO_ME = 3;
    public static final int OPERATION_GIS_SYNC = 4;

    @Field(1)
    public final int operation;

    @Field(2)
    @Nullable
    public final byte[] data;

    @Field(3)
    @Nullable
    public final SyncOptions syncOptions;

    @Field(4)
    public final long syncTimeMillis;

    @Constructor
    public SyncRequest(
            @Param(1) int operation,
            @Param(2) @Nullable byte[] data,
            @Param(3) @Nullable SyncOptions syncOptions,
            @Param(4) long syncTimeMillis) {
        this.operation = operation;
        this.data = data;
        this.syncOptions = syncOptions;
        this.syncTimeMillis = syncTimeMillis;
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<SyncRequest> CREATOR = findCreator(SyncRequest.class);
}
