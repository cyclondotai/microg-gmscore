/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package com.google.android.gms.asterism;

import android.os.Bundle;
import android.os.Parcel;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.gms.common.internal.safeparcel.AbstractSafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelableCreatorAndWriter;

import org.microg.gms.common.Hide;

import java.util.Arrays;

/**
 * Records the owner's answer to an Asterism consent screen.
 * <p>
 * Google Messages sends two kinds: the phone number verification consent ({@link #consentType} 0, {@link #consentIds}
 * {@code [0]}, extras with {@code is_pnv_consent=true}) and a terms consent ({@link #consentType} 3 with message ID,
 * account and source).
 */
@Hide
@SafeParcelable.Class
public class SetAsterismConsentRequest extends AbstractSafeParcelable {
    /** A consent shown as a text message (needs {@link #messageId} and {@link #unknownString11}). */
    public static final int CONSENT_TYPE_1 = 1;
    public static final int CONSENT_TYPE_2 = 2;
    /** A consent tied to a Google account (needs message ID, {@link #unknownString11}, account, source and package). */
    public static final int CONSENT_TYPE_ACCOUNT = 3;

    @Field(1)
    public final int requestCode;
    @Field(2)
    public final int asterismClient;
    /** Where in the app the consent was shown; Messages sends 2. */
    @Field(3)
    public final int flowContext;
    /** Consent IDs; Messages sends {@code [0]} for phone number verification. */
    @Field(4)
    @Nullable
    public final int[] consentIds;
    /** When the owner answered (milliseconds since the epoch). */
    @Field(5)
    @Nullable
    public final Long timestampMillis;
    /** 1 consented, 2 or 3 not consented. */
    @Field(6)
    public final int consentValue;
    @Field(7)
    @Nullable
    public final Bundle extras;
    @Field(8)
    public final int consentType;
    @Field(9)
    @Nullable
    public final String appVersion;
    @Field(10)
    @Nullable
    public final String messageId;
    @Field(11)
    @Nullable
    public final String unknownString11;
    @Field(12)
    @Nullable
    public final String unknownString12;
    @Field(13)
    @Nullable
    public final String unknownString13;
    @Field(14)
    @Nullable
    public final String accountName;
    @Field(15)
    @Nullable
    public final String consentSource;
    /** The calling package as the client names it (Messages: {@code pkg-<suffix>}). */
    @Field(16)
    @Nullable
    public final String callingPackageTag;
    @Field(17)
    public final int unknownInt17;
    @Field(18)
    public final int unknownInt18;
    @Field(19)
    public final int unknownInt19;

    @Constructor
    public SetAsterismConsentRequest(@Param(1) int requestCode, @Param(2) int asterismClient, @Param(3) int flowContext,
                                     @Param(4) @Nullable int[] consentIds, @Param(5) @Nullable Long timestampMillis,
                                     @Param(6) int consentValue, @Param(7) @Nullable Bundle extras, @Param(8) int consentType,
                                     @Param(9) @Nullable String appVersion, @Param(10) @Nullable String messageId,
                                     @Param(11) @Nullable String unknownString11, @Param(12) @Nullable String unknownString12,
                                     @Param(13) @Nullable String unknownString13, @Param(14) @Nullable String accountName,
                                     @Param(15) @Nullable String consentSource, @Param(16) @Nullable String callingPackageTag,
                                     @Param(17) int unknownInt17, @Param(18) int unknownInt18, @Param(19) int unknownInt19) {
        this.requestCode = requestCode;
        this.asterismClient = asterismClient;
        this.flowContext = flowContext;
        this.consentIds = consentIds;
        this.timestampMillis = timestampMillis;
        this.consentValue = consentValue;
        this.extras = extras;
        this.consentType = consentType;
        this.appVersion = appVersion;
        this.messageId = messageId;
        this.unknownString11 = unknownString11;
        this.unknownString12 = unknownString12;
        this.unknownString13 = unknownString13;
        this.accountName = accountName;
        this.consentSource = consentSource;
        this.callingPackageTag = callingPackageTag;
        this.unknownInt17 = unknownInt17;
        this.unknownInt18 = unknownInt18;
        this.unknownInt19 = unknownInt19;
    }

    @NonNull
    @Override
    public String toString() {
        return "SetAsterismConsentRequest{requestCode=" + requestCode + ", asterismClient=" + asterismClient
                + ", flowContext=" + flowContext + ", consentIds=" + Arrays.toString(consentIds) + ", consentValue=" + consentValue
                + ", consentType=" + consentType + ", appVersion=" + appVersion + ", consentSource=" + consentSource
                + ", hasAccount=" + (accountName != null && !accountName.isEmpty()) + "}";
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<SetAsterismConsentRequest> CREATOR = findCreator(SetAsterismConsentRequest.class);
}
