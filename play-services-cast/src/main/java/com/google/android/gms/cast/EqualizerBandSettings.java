/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.cast;

import org.microg.gms.common.Hide;
import org.microg.gms.utils.ToStringHelper;
import org.microg.safeparcel.AutoSafeParcelable;

import java.util.Arrays;

@Hide
public class EqualizerBandSettings extends AutoSafeParcelable {
    @Field(2)
    public float frequency;
    @Field(3)
    public float qualityFactor;
    @Field(4)
    public float gainDb;

    public EqualizerBandSettings() {
    }

    public EqualizerBandSettings(float frequency, float qualityFactor, float gainDb) {
        this.frequency = frequency;
        this.qualityFactor = qualityFactor;
        this.gainDb = gainDb;
    }

    private Object[] values() {
        return new Object[]{frequency, qualityFactor, gainDb};
    }

    @Override
    public boolean equals(Object o) {
        return this == o || (o instanceof EqualizerBandSettings && Arrays.equals(values(), ((EqualizerBandSettings) o).values()));
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(values());
    }

    @Override
    public String toString() {
        return ToStringHelper.name("EqualizerBandSettings").field("frequency", frequency).field("qualityFactor", qualityFactor).field("gainDb", gainDb).end();
    }

    public static final Creator<EqualizerBandSettings> CREATOR = new AutoCreator<EqualizerBandSettings>(EqualizerBandSettings.class);
}
