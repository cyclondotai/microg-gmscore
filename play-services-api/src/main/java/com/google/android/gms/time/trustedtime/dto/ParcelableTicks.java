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

import org.microg.gms.common.Hide;

/**
 * A reading of a ticker. The only ticker is {@link #TICKER_BASIC_PHYSICAL}: {@code SystemClock.elapsedRealtime()} in
 * milliseconds, which the client library reads again to project the signal's time to "now".
 */
@Hide
@SafeParcelable.Class
public class ParcelableTicks extends AbstractSafeParcelable {
    public static final int TICKER_BASIC_PHYSICAL = 1;

    @Field(1)
    public final int tickerType;
    @Field(2)
    public final long value;

    @Constructor
    public ParcelableTicks(@Param(1) int tickerType, @Param(2) long value) {
        if (tickerType != TICKER_BASIC_PHYSICAL) throw new IllegalArgumentException("Unknown ticker type " + tickerType);
        this.tickerType = tickerType;
        this.value = value;
    }

    public static ParcelableTicks elapsedRealtime(long elapsedRealtimeMillis) {
        return new ParcelableTicks(TICKER_BASIC_PHYSICAL, elapsedRealtimeMillis);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof ParcelableTicks)) return false;
        ParcelableTicks that = (ParcelableTicks) o;
        return tickerType == that.tickerType && value == that.value;
    }

    @Override
    public int hashCode() {
        return tickerType * 31 + Long.hashCode(value);
    }

    @NonNull
    @Override
    public String toString() {
        return "ParcelableTicks{tickerType=" + tickerType + ", value=" + value + "}";
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<ParcelableTicks> CREATOR = findCreator(ParcelableTicks.class);
}
