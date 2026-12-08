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

import java.util.Collections;
import java.util.List;

@Hide
@SafeParcelable.Class
public class E2eeSelfKeyListParcelable extends AbstractSafeParcelable {
    @Field(1)
    public final List<E2eeSelfKeyParcelable> selfKeys;

    @Constructor
    public E2eeSelfKeyListParcelable(@Param(1) List<E2eeSelfKeyParcelable> selfKeys) {
        this.selfKeys = selfKeys == null ? Collections.emptyList() : selfKeys;
    }

    @Override
    public boolean equals(Object o) {
        return this == o || (o instanceof E2eeSelfKeyListParcelable && selfKeys.equals(((E2eeSelfKeyListParcelable) o).selfKeys));
    }

    @Override
    public int hashCode() {
        return selfKeys.hashCode();
    }

    @NonNull
    @Override
    public String toString() {
        return "E2eeSelfKeyListParcelable" + selfKeys;
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<E2eeSelfKeyListParcelable> CREATOR = findCreator(E2eeSelfKeyListParcelable.class);
}
