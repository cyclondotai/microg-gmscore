/*
 * Copyright (C) 2013-2017 microG Project Team
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.android.gms.cast;

import org.microg.gms.utils.ToStringHelper;
import org.microg.safeparcel.AutoSafeParcelable;
import org.microg.safeparcel.SafeParceled;

import java.util.Arrays;

public class CastDeviceStatus extends AutoSafeParcelable {

    public CastDeviceStatus() {
    }

    public CastDeviceStatus(double volume, boolean mute, int activeInputState, ApplicationMetadata applicationMetadata, int standbyState) {
        this.volume = volume;
        this.mute = mute;
        this.activeInputState = activeInputState;
        this.applicationMetadata = applicationMetadata;
        this.standbyState = standbyState;
    }

    public CastDeviceStatus(double volume, boolean mute, int activeInputState, ApplicationMetadata applicationMetadata, int standbyState, EqualizerSettings equalizerSettings, double stepInterval) {
        this(volume, mute, activeInputState, applicationMetadata, standbyState);
        this.equalizerSettings = equalizerSettings;
        this.stepInterval = stepInterval;
    }

    @SafeParceled(1)
    private int versionCode = 1;
    @SafeParceled(2)
    private double volume = Double.NaN;
    @SafeParceled(3)
    private boolean mute;
    @SafeParceled(4)
    private int activeInputState = -1;
    @SafeParceled(5)
    private ApplicationMetadata applicationMetadata;
    @SafeParceled(6)
    private int standbyState = -1;
    @SafeParceled(7)
    private EqualizerSettings equalizerSettings;
    @SafeParceled(8)
    private double stepInterval = Double.NaN;

    /**
     * Returns the volume from 0 to 1 or {@link Double#NaN} if it is not known.
     */
    public double getVolume() {
        return volume;
    }

    public boolean isMute() {
        return mute;
    }

    /**
     * Returns one of the {@code Cast.ACTIVE_INPUT_STATE_*} constants.
     */
    public int getActiveInputState() {
        return activeInputState;
    }

    public ApplicationMetadata getApplicationMetadata() {
        return applicationMetadata;
    }

    /**
     * Returns one of the {@code Cast.STANDBY_STATE_*} constants.
     */
    public int getStandbyState() {
        return standbyState;
    }

    public EqualizerSettings getEqualizerSettings() {
        return equalizerSettings;
    }

    /**
     * Returns the smallest step the volume can be changed by or {@link Double#NaN} if it is not known.
     */
    public double getStepInterval() {
        return stepInterval;
    }

    private Object[] values() {
        return new Object[]{volume, mute, activeInputState, applicationMetadata, standbyState, equalizerSettings, stepInterval};
    }

    @Override
    public boolean equals(Object o) {
        return this == o || (o instanceof CastDeviceStatus && Arrays.equals(values(), ((CastDeviceStatus) o).values()));
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(values());
    }

    @Override
    public String toString() {
        return ToStringHelper.name("CastDeviceStatus")
                .field("volume", volume)
                .field("mute", mute)
                .field("activeInputState", activeInputState)
                .field("applicationMetadata", applicationMetadata)
                .field("standbyState", standbyState)
                .field("equalizerSettings", equalizerSettings)
                .field("stepInterval", stepInterval)
                .end();
    }

    public static final Creator<CastDeviceStatus> CREATOR = new AutoCreator<CastDeviceStatus>(CastDeviceStatus.class);
}
