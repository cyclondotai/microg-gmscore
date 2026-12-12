package com.google.android.gms.serviceentitlement.internal;

import com.google.android.gms.common.api.Status;
import com.google.android.gms.serviceentitlement.TempTokenBundle;

interface ITempTokenResult {
    oneway void onResult(in Status status, in TempTokenBundle bundle) = 0;
}
