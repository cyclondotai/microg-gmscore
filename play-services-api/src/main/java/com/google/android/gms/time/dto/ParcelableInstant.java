/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package com.google.android.gms.time.dto;

import android.os.Parcel;

import androidx.annotation.NonNull;

import com.google.android.gms.common.internal.safeparcel.AbstractSafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelableCreatorAndWriter;

import org.microg.gms.common.Hide;

/** A point on the Unix epoch time line as seconds plus nanoseconds, like {@code java.time.Instant}. */
@Hide
@SafeParcelable.Class
public class ParcelableInstant extends AbstractSafeParcelable {
    @Field(1)
    public final long epochSecond;
    /** 0 to 999,999,999. */
    @Field(2)
    public final int nanos;

    @Constructor
    public ParcelableInstant(@Param(1) long epochSecond, @Param(2) int nanos) {
        if (nanos < 0 || nanos > 999_999_999) throw new IllegalArgumentException("nanos out of range: " + nanos);
        this.epochSecond = epochSecond;
        this.nanos = nanos;
    }

    public static ParcelableInstant ofEpochMilli(long millis) {
        return new ParcelableInstant(Math.floorDiv(millis, 1000L), (int) Math.floorMod(millis, 1000L) * 1_000_000);
    }

    public long toEpochMilli() {
        return Math.addExact(Math.multiplyExact(epochSecond, 1000L), nanos / 1_000_000);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof ParcelableInstant)) return false;
        ParcelableInstant that = (ParcelableInstant) o;
        return epochSecond == that.epochSecond && nanos == that.nanos;
    }

    @Override
    public int hashCode() {
        return Long.hashCode(epochSecond) * 31 + nanos;
    }

    @NonNull
    @Override
    public String toString() {
        return "ParcelableInstant{epochSecond=" + epochSecond + ", nanos=" + nanos + "}";
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<ParcelableInstant> CREATOR = findCreator(ParcelableInstant.class);
}
