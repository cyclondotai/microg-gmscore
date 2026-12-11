/*
 * SPDX-FileCopyrightText: 2015 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 * Notice: Portions of this file are reproduced from work created and shared by Google and used
 *         according to terms described in the Creative Commons 4.0 Attribution License.
 *         See https://developers.google.com/readme/policies for details.
 */

package com.google.android.gms.cast;

import androidx.annotation.NonNull;
import com.google.android.gms.common.api.GoogleApiClient;
import org.microg.gms.utils.ToStringHelper;
import org.microg.safeparcel.AutoSafeParcelable;

import java.util.Arrays;
import java.util.Locale;

/**
 * An object that holds options that affect how a receiver application is launched. See
 * {@link Cast.CastApi#launchApplication(GoogleApiClient, String, LaunchOptions)}.
 */
public class LaunchOptions extends AutoSafeParcelable {
    @Field(1)
    private int versionCode = 1;
    @Field(2)
    private boolean relaunchIfRunning = false;
    @Field(3)
    private String language;
    @Field(4)
    private boolean androidReceiverCompatible = false;
    @Field(5)
    private CredentialsData credentialsData = null;

    /**
     * The constructor of {@link LaunchOptions}.
     */
    public LaunchOptions() {
        language = CastMediaControlIntent.languageTagForLocale(Locale.getDefault());
    }

    /**
     * Returns {@code true} if the sender app supports casting to an Android TV app.
     */
    public boolean getAndroidReceiverCompatible() {
        return androidReceiverCompatible;
    }

    /**
     * Returns the {@link CredentialsData}.
     */
    public CredentialsData getCredentialsData() {
        return credentialsData;
    }

    /**
     * Returns the language, or {@code null} if none was specified.
     */
    public String getLanguage() {
        return language;
    }

    /**
     * Returns the "relaunch if running" flag.
     */
    public boolean getRelaunchIfRunning() {
        return relaunchIfRunning;
    }

    /**
     * Sets whether the sender app supports casting to an Android TV app.
     */
    public void setAndroidReceiverCompatible(boolean androidReceiverCompatible) {
        this.androidReceiverCompatible = androidReceiverCompatible;
    }

    /**
     * Sets the {@link CredentialsData} that identifies the user of the sender app.
     */
    public void setCredentialsData(CredentialsData credentialsData) {
        this.credentialsData = credentialsData;
    }

    /**
     * Sets the language to be used by the receiver application. If not specified, the sender device's default language is used.
     *
     * @param language The language
     */
    public void setLanguage(String language) {
        this.language = language;
    }

    /**
     * Sets the "relaunch if running" flag. If the flag is set, the receiver application will be relaunched even if it is already running. The flag is not set by default.
     */
    public void setRelaunchIfRunning(boolean relaunchIfRunning) {
        this.relaunchIfRunning = relaunchIfRunning;
    }

    private Object[] values() {
        return new Object[]{relaunchIfRunning, language, androidReceiverCompatible, credentialsData};
    }

    @Override
    public boolean equals(Object o) {
        return this == o || (o instanceof LaunchOptions && Arrays.equals(values(), ((LaunchOptions) o).values()));
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(values());
    }

    @NonNull
    @Override
    public String toString() {
        return ToStringHelper.name("LaunchOptions")
                .field("relaunchIfRunning", relaunchIfRunning)
                .field("language", language)
                .field("androidReceiverCompatible", androidReceiverCompatible)
                .end();
    }

    /**
     * Builder for {@link LaunchOptions}.
     */
    public static final class Builder {
        private final LaunchOptions options;

        public Builder() {
            this.options = new LaunchOptions();
        }

        public Builder(LaunchOptions options) {
            this.options = copy(options);
        }

        public Builder setAndroidReceiverCompatible(boolean androidReceiverCompatible) {
            options.setAndroidReceiverCompatible(androidReceiverCompatible);
            return this;
        }

        public Builder setCredentialsData(CredentialsData credentialsData) {
            options.setCredentialsData(credentialsData);
            return this;
        }

        public Builder setLocale(Locale locale) {
            options.setLanguage(CastMediaControlIntent.languageTagForLocale(locale));
            return this;
        }

        public Builder setRelaunchIfRunning(boolean relaunchIfRunning) {
            options.setRelaunchIfRunning(relaunchIfRunning);
            return this;
        }

        public LaunchOptions build() {
            return copy(options);
        }

        private static LaunchOptions copy(LaunchOptions options) {
            LaunchOptions copy = new LaunchOptions();
            copy.relaunchIfRunning = options.relaunchIfRunning;
            copy.language = options.language;
            copy.androidReceiverCompatible = options.androidReceiverCompatible;
            copy.credentialsData = options.credentialsData;
            return copy;
        }
    }

    public static final Creator<LaunchOptions> CREATOR = new AutoCreator<LaunchOptions>(LaunchOptions.class);
}
