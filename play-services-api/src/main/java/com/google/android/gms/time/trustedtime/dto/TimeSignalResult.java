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
import com.google.android.gms.time.dto.ParcelableInstant;

import org.microg.gms.common.Hide;

import java.util.Collections;
import java.util.List;

/**
 * A trusted time signal: the Unix epoch time {@link #currentTime} was true, give or take {@link #estimatedError}, when
 * the ticker read {@link #acquisitionTicks}. Clients compute the current time as
 * {@code currentTime + (elapsedRealtime() - acquisitionTicks)}, corrected by the leap second smears in the two lists.
 * Play services also sends it, serialized, in the {@code NEW_TIME_SIGNAL} broadcast.
 */
@Hide
@SafeParcelable.Class
public class TimeSignalResult extends AbstractSafeParcelable {
    @Field(1)
    public final ParcelableDuration estimatedError;
    @Field(2)
    public final ParcelableInstant currentTime;
    @Field(3)
    public final ParcelableTicks acquisitionTicks;
    /** Smears before the acquisition, most recent first. */
    @Field(4)
    public final List<ParcelableClockAdjustmentPeriod> pastUnixEpochClockAdjustments;
    /** Announced smears after the acquisition, soonest first. */
    @Field(5)
    public final List<ParcelableClockAdjustmentPeriod> futureUnixEpochClockAdjustments;

    @Constructor
    public TimeSignalResult(@Param(1) ParcelableDuration estimatedError, @Param(2) ParcelableInstant currentTime,
                            @Param(3) ParcelableTicks acquisitionTicks, @Param(4) List<ParcelableClockAdjustmentPeriod> pastUnixEpochClockAdjustments,
                            @Param(5) List<ParcelableClockAdjustmentPeriod> futureUnixEpochClockAdjustments) {
        if (estimatedError == null || currentTime == null || acquisitionTicks == null) throw new NullPointerException();
        this.estimatedError = estimatedError;
        this.currentTime = currentTime;
        this.acquisitionTicks = acquisitionTicks;
        this.pastUnixEpochClockAdjustments = pastUnixEpochClockAdjustments == null ? Collections.emptyList() : pastUnixEpochClockAdjustments;
        this.futureUnixEpochClockAdjustments = futureUnixEpochClockAdjustments == null ? Collections.emptyList() : futureUnixEpochClockAdjustments;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof TimeSignalResult)) return false;
        TimeSignalResult that = (TimeSignalResult) o;
        return estimatedError.equals(that.estimatedError) && currentTime.equals(that.currentTime) && acquisitionTicks.equals(that.acquisitionTicks)
                && pastUnixEpochClockAdjustments.equals(that.pastUnixEpochClockAdjustments)
                && futureUnixEpochClockAdjustments.equals(that.futureUnixEpochClockAdjustments);
    }

    @Override
    public int hashCode() {
        return (((estimatedError.hashCode() * 31 + currentTime.hashCode()) * 31 + acquisitionTicks.hashCode()) * 31
                + pastUnixEpochClockAdjustments.hashCode()) * 31 + futureUnixEpochClockAdjustments.hashCode();
    }

    @NonNull
    @Override
    public String toString() {
        return "TimeSignalResult{estimatedError=" + estimatedError + ", currentTime=" + currentTime + ", acquisitionTicks=" + acquisitionTicks
                + ", past=" + pastUnixEpochClockAdjustments.size() + ", future=" + futureUnixEpochClockAdjustments.size() + "}";
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<TimeSignalResult> CREATOR = findCreator(TimeSignalResult.class);
}
