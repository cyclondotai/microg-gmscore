/*
 * SPDX-FileCopyrightText: 2023 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.credential.manager.firstparty.internal;

import com.google.android.gms.common.api.ApiMetadata;
import com.google.android.gms.common.api.internal.IStatusCallback;
import com.google.android.gms.credential.manager.common.IBooleanCallback;
import com.google.android.gms.credential.manager.common.IPendingIntentCallback;
import com.google.android.gms.credential.manager.common.ISettingsCallback;
import com.google.android.gms.credential.manager.common.IStringCallback;
import com.google.android.gms.credential.manager.invocationparams.CredentialManagerInvocationParams;

// Wire format of Play services 26.45.31 (transaction codes 1 to 6).
interface ICredentialManagerService {
    void getCredentialManagerIntent(IPendingIntentCallback callback, in CredentialManagerInvocationParams params, in ApiMetadata apiMetadata) = 0;
    void getSetting(ISettingsCallback callback, String key, in ApiMetadata apiMetadata) = 1;
    void setSetting(IStatusCallback callback, String key, in byte[] value, in ApiMetadata apiMetadata) = 2;
    // Play services 26.19.30+: Chrome reads and writes "use screen lock before filling passwords".
    void isBiometricReauthBeforeAutofillingRequired(IBooleanCallback callback, in ApiMetadata apiMetadata) = 3;
    void setIsReauthBeforeAutofillingRequired(IStatusCallback callback, boolean required, in ApiMetadata apiMetadata) = 4;
    void retrieveSmsOtp(IStringCallback callback, in ApiMetadata apiMetadata) = 5;
}
