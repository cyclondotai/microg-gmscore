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

package org.microg.gms.wallet;

import android.content.Context;
import android.os.Binder;
import android.os.Bundle;
import android.os.Parcel;
import android.os.RemoteException;
import android.util.Log;

import com.google.android.gms.common.api.CommonStatusCodes;
import com.google.android.gms.common.api.Status;
import com.google.android.gms.wallet.CreateWalletObjectsRequest;
import com.google.android.gms.wallet.GetClientTokenRequest;
import com.google.android.gms.wallet.GetClientTokenResponse;
import com.google.android.gms.wallet.IsReadyToPayRequest;
import com.google.android.gms.wallet.PaymentCardRecognitionIntentRequest;
import com.google.android.gms.wallet.PaymentDataRequest;
import com.google.android.gms.wallet.internal.IOwService;
import com.google.android.gms.wallet.internal.IWalletServiceCallbacks;

import org.microg.gms.common.GmsService;
import org.microg.gms.cyclon.UnsupportedApiRecorder;
import org.microg.gms.cyclon.UnsupportedApiStore;

public class OwServiceImpl extends IOwService.Stub {
    private static final String TAG = "GmsWalletOwSvc";
    private static final Status NOT_SUPPORTED = new Status(CommonStatusCodes.INTERNAL_ERROR, "Google Pay is not available on this device");
    private Context context;

    public OwServiceImpl(Context context) {
        this.context = context;
    }

    /** An app asks whether to offer Google Pay. The honest answer is no; nothing has failed. */
    @Override
    public void isReadyToPay(IsReadyToPayRequest request, Bundle args, IWalletServiceCallbacks callbacks) throws RemoteException {
        Log.d(TAG, "isReadyToPay");
        try {
            callbacks.onIsReadyToPayResponse(Status.SUCCESS, false, Bundle.EMPTY);
        } catch (Exception e) {
            Log.w(TAG, e);
        }
        UnsupportedApiRecorder.recordAvailabilityCheck(context, GmsService.WALLET, "isReadyToPay", Binder.getCallingUid());
    }

    @Override
    public void getClientToken(GetClientTokenRequest getClientTokenRequest, Bundle options, IWalletServiceCallbacks callbacks) throws RemoteException {
        Log.d(TAG, "getClientToken");
        try {
            callbacks.onClientTokenReceived(Status.INTERNAL_ERROR, new GetClientTokenResponse(), Bundle.EMPTY);
        } catch (Exception e) {
            Log.w(TAG, e);
        }
        refused("getClientToken", false);
    }

    /**
     * The owner pressed an app's Google Pay button. Apps send this one-way, so without an answer their payment waits
     * forever with no error (CYC-6614). The answer is the one Google's library gives itself when the service fails.
     */
    @Override
    public void loadPaymentData(PaymentDataRequest request, Bundle args, IWalletServiceCallbacks callbacks) throws RemoteException {
        Log.d(TAG, "loadPaymentData: refused");
        try {
            callbacks.onPaymentDataLoaded(NOT_SUPPORTED, null, Bundle.EMPTY);
        } catch (Exception e) {
            Log.w(TAG, e);
        }
        refused(UnsupportedApiStore.OPERATION_PAY, true);
    }

    @Override
    public void createWalletObjects(CreateWalletObjectsRequest request, Bundle args, IWalletServiceCallbacks callbacks) throws RemoteException {
        Log.d(TAG, "createWalletObjects: refused");
        try {
            callbacks.onWalletObjectsCreated(CommonStatusCodes.INTERNAL_ERROR, Bundle.EMPTY);
        } catch (Exception e) {
            Log.w(TAG, e);
        }
        refused("createWalletObjects", false);
    }

    @Override
    public void getPaymentCardRecognitionIntent(PaymentCardRecognitionIntentRequest request, Bundle args, IWalletServiceCallbacks callbacks) throws RemoteException {
        Log.d(TAG, "getPaymentCardRecognitionIntent: refused");
        try {
            callbacks.onPaymentCardRecognitionIntent(NOT_SUPPORTED, null, Bundle.EMPTY);
        } catch (Exception e) {
            Log.w(TAG, e);
        }
        refused("getPaymentCardRecognitionIntent", false);
    }

    private void refused(String operation, boolean tellCore) {
        UnsupportedApiRecorder.recordUnsupportedOperation(context, GmsService.WALLET, operation,
                CommonStatusCodes.INTERNAL_ERROR, Binder.getCallingUid(), tellCore);
    }

    @Override
    public boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
        if (super.onTransact(code, data, reply, flags)) return true;
        Log.d(TAG, "onTransact [unknown]: " + code + ", " + data + ", " + flags);
        refused("transaction_" + code, false);
        return false;
    }
}
