/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package com.google.android.gms.time.trustedtime.dto;

import android.os.Parcel;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.gms.common.internal.safeparcel.AbstractSafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelableCreatorAndWriter;

import org.microg.gms.common.Hide;

/**
 * What a TrustedTime client needs before it reads signals: how fast the ticker's error grows, which broadcast carries
 * new signals, and how confident the error rate is (0 limits the client's error estimate to one day after acquisition).
 */
@Hide
@SafeParcelable.Class
public class GlobalState extends AbstractSafeParcelable {
    public static final String ACTION_NEW_TIME_SIGNAL = "com.google.android.gms.time.NEW_TIME_SIGNAL";

    /** Absent when the drift of the ticker is unknown; the client then reports no error estimate. */
    @Field(1)
    @Nullable
    public final Long basicPhysicalTickerErrorRateMicrosPerSecond;
    @Field(2)
    public final String timeSignalIntentAction;
    @Field(3)
    public final int clockErrorConfidence;

    @Constructor
    public GlobalState(@Param(1) @Nullable Long basicPhysicalTickerErrorRateMicrosPerSecond, @Param(2) String timeSignalIntentAction,
                       @Param(3) int clockErrorConfidence) {
        if (timeSignalIntentAction == null) throw new NullPointerException("timeSignalIntentAction");
        this.basicPhysicalTickerErrorRateMicrosPerSecond = basicPhysicalTickerErrorRateMicrosPerSecond;
        this.timeSignalIntentAction = timeSignalIntentAction;
        this.clockErrorConfidence = clockErrorConfidence;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof GlobalState)) return false;
        GlobalState that = (GlobalState) o;
        return clockErrorConfidence == that.clockErrorConfidence && timeSignalIntentAction.equals(that.timeSignalIntentAction)
                && (basicPhysicalTickerErrorRateMicrosPerSecond == null ? that.basicPhysicalTickerErrorRateMicrosPerSecond == null
                : basicPhysicalTickerErrorRateMicrosPerSecond.equals(that.basicPhysicalTickerErrorRateMicrosPerSecond));
    }

    @Override
    public int hashCode() {
        return ((basicPhysicalTickerErrorRateMicrosPerSecond == null ? 0 : basicPhysicalTickerErrorRateMicrosPerSecond.hashCode()) * 31
                + timeSignalIntentAction.hashCode()) * 31 + clockErrorConfidence;
    }

    @NonNull
    @Override
    public String toString() {
        return "GlobalState{errorRateMicrosPerSecond=" + basicPhysicalTickerErrorRateMicrosPerSecond + ", action=" + timeSignalIntentAction
                + ", clockErrorConfidence=" + clockErrorConfidence + "}";
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<GlobalState> CREATOR = findCreator(GlobalState.class);
}
