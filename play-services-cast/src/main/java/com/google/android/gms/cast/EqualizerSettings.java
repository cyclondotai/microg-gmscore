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
public class EqualizerSettings extends AutoSafeParcelable {
    @Field(2)
    public EqualizerBandSettings lowShelf;
    @Field(3)
    public EqualizerBandSettings highShelf;

    public EqualizerSettings() {
    }

    public EqualizerSettings(EqualizerBandSettings lowShelf, EqualizerBandSettings highShelf) {
        this.lowShelf = lowShelf;
        this.highShelf = highShelf;
    }

    private Object[] values() {
        return new Object[]{lowShelf, highShelf};
    }

    @Override
    public boolean equals(Object o) {
        return this == o || (o instanceof EqualizerSettings && Arrays.equals(values(), ((EqualizerSettings) o).values()));
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(values());
    }

    @Override
    public String toString() {
        return ToStringHelper.name("EqualizerSettings").field("lowShelf", lowShelf).field("highShelf", highShelf).end();
    }

    public static final Creator<EqualizerSettings> CREATOR = new AutoCreator<EqualizerSettings>(EqualizerSettings.class);
}
