/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.mobstore;

import android.net.Uri;
import android.os.Parcel;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.gms.common.internal.safeparcel.AbstractSafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelableCreatorAndWriter;

import org.microg.gms.common.Hide;

@Hide
@SafeParcelable.Class
public class RenameRequest extends AbstractSafeParcelable {
    @Field(1)
    @Nullable
    public final Uri fromUri;

    @Field(2)
    @Nullable
    public final Uri toUri;

    @Constructor
    public RenameRequest(@Param(1) @Nullable Uri fromUri, @Param(2) @Nullable Uri toUri) {
        this.fromUri = fromUri;
        this.toUri = toUri;
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<RenameRequest> CREATOR = findCreator(RenameRequest.class);
}
