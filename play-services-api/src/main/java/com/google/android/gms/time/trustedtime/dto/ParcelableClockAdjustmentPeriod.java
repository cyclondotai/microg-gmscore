/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package com.google.android.gms.time.trustedtime.dto;

import android.os.Parcel;

import androidx.annotation.NonNull;

import com.google.android.gms.common.internal.safeparcel.AbstractSafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelableCreatorAndWriter;
import com.google.android.gms.time.dto.ParcelableDuration;

import org.microg.gms.common.Hide;

/**
 * A stretch of physical time over which the Unix epoch clock runs at a different rate than physical time (a leap
 * second smear). All values are relative to the time signal's acquisition: going away from it by
 * {@link #beginRelativePhysical} reaches the start of the period, which lasts {@link #durationPhysical}; across it the
 * Unix clock moves by {@link #deltaClock} more than physical time does, give or take {@link #deltaClockError}.
 * Durations of periods before the acquisition are negative.
 */
@Hide
@SafeParcelable.Class
public class ParcelableClockAdjustmentPeriod extends AbstractSafeParcelable {
    @Field(1)
    public final ParcelableDuration beginRelativePhysical;
    @Field(2)
    public final ParcelableDuration durationPhysical;
    /** Never zero. */
    @Field(3)
    public final ParcelableDuration deltaClock;
    /** Never negative. */
    @Field(4)
    public final ParcelableDuration deltaClockError;

    @Constructor
    public ParcelableClockAdjustmentPeriod(@Param(1) ParcelableDuration beginRelativePhysical, @Param(2) ParcelableDuration durationPhysical,
                                           @Param(3) ParcelableDuration deltaClock, @Param(4) ParcelableDuration deltaClockError) {
        if (deltaClock.seconds == 0 && deltaClock.nanos == 0) throw new IllegalArgumentException("deltaClock == 0");
        if (deltaClockError.seconds < 0) throw new IllegalArgumentException("deltaClockError < 0");
        this.beginRelativePhysical = beginRelativePhysical;
        this.durationPhysical = durationPhysical;
        this.deltaClock = deltaClock;
        this.deltaClockError = deltaClockError;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof ParcelableClockAdjustmentPeriod)) return false;
        ParcelableClockAdjustmentPeriod that = (ParcelableClockAdjustmentPeriod) o;
        return beginRelativePhysical.equals(that.beginRelativePhysical) && durationPhysical.equals(that.durationPhysical)
                && deltaClock.equals(that.deltaClock) && deltaClockError.equals(that.deltaClockError);
    }

    @Override
    public int hashCode() {
        return ((beginRelativePhysical.hashCode() * 31 + durationPhysical.hashCode()) * 31 + deltaClock.hashCode()) * 31 + deltaClockError.hashCode();
    }

    @NonNull
    @Override
    public String toString() {
        return "ParcelableClockAdjustmentPeriod{beginRelativePhysical=" + beginRelativePhysical + ", durationPhysical=" + durationPhysical
                + ", deltaClock=" + deltaClock + ", deltaClockError=" + deltaClockError + "}";
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<ParcelableClockAdjustmentPeriod> CREATOR = findCreator(ParcelableClockAdjustmentPeriod.class);
}
