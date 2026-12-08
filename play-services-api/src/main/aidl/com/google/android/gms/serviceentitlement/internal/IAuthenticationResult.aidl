package com.google.android.gms.serviceentitlement.internal;

import com.google.android.gms.common.api.Status;
import com.google.android.gms.serviceentitlement.AuthenticationResult;

interface IAuthenticationResult {
    oneway void onResult(in Status status, in AuthenticationResult result) = 0;
}
