package com.google.android.gms.wallet.internal;

import com.google.android.gms.common.api.Status;
import com.google.android.gms.wallet.GetClientTokenResponse;
import com.google.android.gms.wallet.PaymentCardRecognitionIntentResponse;
import com.google.android.gms.wallet.PaymentData;

interface IWalletServiceCallbacks {
    oneway void onWalletObjectsCreated(int statusCode, in Bundle extras) = 3;
    void onIsReadyToPayResponse(in Status status, boolean result, in Bundle args) = 8;
    void onClientTokenReceived(in Status status, in GetClientTokenResponse response, in Bundle extras) = 9;
    oneway void onPaymentDataLoaded(in Status status, in PaymentData data, in Bundle extras) = 13;
    oneway void onPaymentCardRecognitionIntent(in Status status, in PaymentCardRecognitionIntentResponse response, in Bundle extras) = 18;
}
