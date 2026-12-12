/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.mobstore;

import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Parcelable;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.gms.common.internal.safeparcel.AbstractSafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelableCreatorAndWriter;

import org.microg.gms.common.Hide;

@Hide
@SafeParcelable.Class
public class OpenFileDescriptorResponse extends AbstractSafeParcelable {
    @Field(1)
    @Nullable
    public final ParcelFileDescriptor fileDescriptor;

    @Constructor
    public OpenFileDescriptorResponse(@Param(1) @Nullable ParcelFileDescriptor fileDescriptor) {
        this.fileDescriptor = fileDescriptor;
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        // Matches stock GMS OpenFileDescriptorResponse: always sets PARCELABLE_WRITE_RETURN_VALUE (flags | 1).
        CREATOR.writeToParcel(this, dest, flags | Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
    }

    public static final SafeParcelableCreatorAndWriter<OpenFileDescriptorResponse> CREATOR = findCreator(OpenFileDescriptorResponse.class);
}
