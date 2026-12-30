/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.wallet;

import android.os.Parcel;

import androidx.annotation.NonNull;

import com.google.android.gms.common.internal.safeparcel.AbstractSafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelableCreatorAndWriter;

/**
 * Asks for the camera screen that reads a payment card. microG has no Google Pay, so it reads none of the fields: they hold the purchase.
 */
@SafeParcelable.Class
public class PaymentCardRecognitionIntentRequest extends AbstractSafeParcelable {

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<PaymentCardRecognitionIntentRequest> CREATOR = findCreator(PaymentCardRecognitionIntentRequest.class);

}
