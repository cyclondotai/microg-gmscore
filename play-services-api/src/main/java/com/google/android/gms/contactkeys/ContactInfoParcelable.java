/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package com.google.android.gms.contactkeys;

import android.os.Parcel;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.gms.common.internal.safeparcel.AbstractSafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelableCreatorAndWriter;

import org.microg.gms.common.Hide;

import java.util.Objects;

/** A contact a key is attached to: its Contacts lookup key and the details the client read from Contacts. */
@Hide
@SafeParcelable.Class
public class ContactInfoParcelable extends AbstractSafeParcelable {
    @Field(1)
    public final String lookupKey;
    @Field(2)
    @Nullable
    public final String displayName;
    @Field(3)
    @Nullable
    public final String phoneNumber;
    @Field(4)
    @Nullable
    public final String emailAddress;

    @Constructor
    public ContactInfoParcelable(@Param(1) String lookupKey, @Param(2) @Nullable String displayName, @Param(3) @Nullable String phoneNumber,
                                 @Param(4) @Nullable String emailAddress) {
        this.lookupKey = lookupKey;
        this.displayName = displayName;
        this.phoneNumber = phoneNumber;
        this.emailAddress = emailAddress;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof ContactInfoParcelable)) return false;
        ContactInfoParcelable that = (ContactInfoParcelable) o;
        return Objects.equals(lookupKey, that.lookupKey) && Objects.equals(displayName, that.displayName)
                && Objects.equals(phoneNumber, that.phoneNumber) && Objects.equals(emailAddress, that.emailAddress);
    }

    @Override
    public int hashCode() {
        return Objects.hash(lookupKey, displayName, phoneNumber, emailAddress);
    }

    @NonNull
    @Override
    public String toString() {
        return "ContactInfoParcelable{lookupKey=" + lookupKey + "}";
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<ContactInfoParcelable> CREATOR = findCreator(ContactInfoParcelable.class);
}
