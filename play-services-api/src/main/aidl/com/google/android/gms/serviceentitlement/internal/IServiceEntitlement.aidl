package com.google.android.gms.serviceentitlement.internal;

import com.google.android.gms.serviceentitlement.AuthenticationRequest;
import com.google.android.gms.serviceentitlement.GmsTs43CarrierConfig;
import com.google.android.gms.serviceentitlement.GmsTs43Operator;
import com.google.android.gms.serviceentitlement.GmsTs43ServiceEntitlementRequest;
import com.google.android.gms.serviceentitlement.internal.IAuthenticationResult;
import com.google.android.gms.serviceentitlement.internal.ITempTokenResult;

// Service Entitlement service 359. "= N" is Binder transaction N + 1; the numbers match Play services.
interface IServiceEntitlement {
    void requestEapAkaAuthentication(in AuthenticationRequest request, IAuthenticationResult callback) = 0;
    void requestOidcAuthenticationServer(in AuthenticationRequest request, IAuthenticationResult callback) = 1;
    void requestOidcAuthentication(in AuthenticationRequest request, IAuthenticationResult callback) = 2;
    void requestTempTokenForGetPhoneNumber(boolean allowDebugOverrides, String reserved, int subId, ITempTokenResult callback) = 3;
    void requestTempTokenForVerifyPhoneNumber(boolean allowDebugOverrides, String reserved, int subId, ITempTokenResult callback) = 4;
    void requestRawResponseForGetPhoneNumber(int subId, in GmsTs43ServiceEntitlementRequest request, in GmsTs43Operator operator, in GmsTs43CarrierConfig carrierConfig, ITempTokenResult callback) = 5;
    void requestRawResponseForGetPhoneNumberWithJustification(int subId, in GmsTs43ServiceEntitlementRequest request, in GmsTs43Operator operator, in GmsTs43CarrierConfig carrierConfig, int justification, ITempTokenResult callback) = 6;
    int getDynamicSimCarrierId(int subId) = 7;
    String getDynamicSimCarrierIdName(int subId) = 8;
    int getDynamicSimSpecificCarrierId(int subId) = 9;
    String getDynamicSimSpecificCarrierIdName(int subId) = 10;
    int getDynamicCarrierIdFromMccMnc(int subId) = 11;
}
