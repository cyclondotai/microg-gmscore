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

/** A signed duration as seconds plus a non-negative nanosecond adjustment, like {@code java.time.Duration}. */
@Hide
@SafeParcelable.Class
public class ParcelableDuration extends AbstractSafeParcelable {
    @Field(1)
    public final long seconds;
    /** 0 to 999,999,999. */
    @Field(2)
    public final int nanos;

    @Constructor
    public ParcelableDuration(@Param(1) long seconds, @Param(2) int nanos) {
        if (nanos < 0 || nanos > 999_999_999) throw new IllegalArgumentException("nanos out of range: " + nanos);
        this.seconds = seconds;
        this.nanos = nanos;
    }

    public static ParcelableDuration ofMillis(long millis) {
        return new ParcelableDuration(Math.floorDiv(millis, 1000L), (int) Math.floorMod(millis, 1000L) * 1_000_000);
    }

    /** Whole milliseconds, rounded towards negative infinity. */
    public long toMillis() {
        return Math.addExact(Math.multiplyExact(seconds, 1000L), nanos / 1_000_000);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof ParcelableDuration)) return false;
        ParcelableDuration that = (ParcelableDuration) o;
        return seconds == that.seconds && nanos == that.nanos;
    }

    @Override
    public int hashCode() {
        return Long.hashCode(seconds) * 31 + nanos;
    }

    @NonNull
    @Override
    public String toString() {
        return "ParcelableDuration{seconds=" + seconds + ", nanos=" + nanos + "}";
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<ParcelableDuration> CREATOR = findCreator(ParcelableDuration.class);
}
