package com.google.android.gms.wallet.internal;

import com.google.android.gms.wallet.internal.IWalletServiceCallbacks;
import com.google.android.gms.wallet.IsReadyToPayRequest;
import com.google.android.gms.wallet.CreateWalletObjectsRequest;
import com.google.android.gms.wallet.GetClientTokenRequest;
import com.google.android.gms.wallet.PaymentCardRecognitionIntentRequest;
import com.google.android.gms.wallet.PaymentDataRequest;

interface IOwService {
    oneway void createWalletObjects(in CreateWalletObjectsRequest request, in Bundle args, IWalletServiceCallbacks callbacks) = 5;
    void isReadyToPay(in IsReadyToPayRequest request, in Bundle args, IWalletServiceCallbacks callbacks) = 13;
    void getClientToken(in GetClientTokenRequest getClientTokenRequest, in Bundle options, IWalletServiceCallbacks callbacks) = 14;
    oneway void loadPaymentData(in PaymentDataRequest request, in Bundle args, IWalletServiceCallbacks callbacks) = 18;
    oneway void getPaymentCardRecognitionIntent(in PaymentCardRecognitionIntentRequest request, in Bundle args, IWalletServiceCallbacks callbacks) = 23;
}
