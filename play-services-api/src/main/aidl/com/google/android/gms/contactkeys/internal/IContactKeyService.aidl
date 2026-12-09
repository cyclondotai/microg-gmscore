/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package com.google.android.gms.contactkeys.internal;

import com.google.android.gms.common.api.ApiMetadata;
import com.google.android.gms.common.data.DataHolder;
import com.google.android.gms.contactkeys.ContactInfoParcelable;
import com.google.android.gms.contactkeys.internal.IContactKeyCallback;
import com.google.android.gms.contactkeys.internal.IContactKeyIntCallback;
import com.google.android.gms.contactkeys.internal.IContactKeyIntentCallback;
import com.google.android.gms.contactkeys.internal.IContactKeyStatusCallback;
import com.google.android.gms.contactkeys.internal.IContactKeysDataHolderCallback;
import com.google.android.gms.contactkeys.internal.IOnAccountContactKeysUpdatedListener;
import com.google.android.gms.contactkeys.internal.ISelfKeyCallback;
import com.google.android.gms.contactkeys.internal.ISelfKeysCallback;

// ContactKeys service 382 (com.google.android.gms.contactkeys.service.ContactKeyApiService.START): end-to-end
// encryption keys of the owner (self keys) and of contacts' accounts, with their verification states.
// Transaction codes are the method IDs + 1, as Google Messages sends them; 2, 6 and 21 are unused.
// A key is identified by (deviceId, accountId, caller package); lookup keys of contacts are attached to it.
interface IContactKeyService {
    void getAllE2eeSelfKeys(ISelfKeysCallback callback) = 0;
    void getE2eeSelfKey(ISelfKeyCallback callback, String deviceId, String accountId) = 2;
    void getE2eeContactKey(IContactKeyCallback callback, String lookupKey, String deviceId, String accountId) = 3;
    void getOwnerE2eeSelfKeys(ISelfKeysCallback callback) = 4;
    void updateOrInsertE2eeContactKey(IContactKeyStatusCallback callback, String lookupKey, String deviceId, String accountId, in byte[] keyValue, String displayName, String phoneNumber, String emailAddress) = 6;
    void updateOrInsertE2eeSelfKey(IContactKeyStatusCallback callback, String deviceId, String accountId, in byte[] keyValue) = 7;
    void updateE2eeSelfKeyRemoteVerificationState(IContactKeyStatusCallback callback, String deviceId, String accountId, int state) = 8;
    void updateE2eeSelfKeyRemoteVerificationStateForPackage(IContactKeyStatusCallback callback, String deviceId, String accountId, String ownerPackageName, int state) = 9;
    void updateE2eeContactKeyLocalVerificationState(IContactKeyStatusCallback callback, String deviceId, String accountId, int state) = 10;
    void updateE2eeContactKeyLocalVerificationStateForPackage(IContactKeyStatusCallback callback, String deviceId, String accountId, String ownerPackageName, int state) = 11;
    void updateE2eeContactKeyRemoteVerificationState(IContactKeyStatusCallback callback, String deviceId, String accountId, int state) = 12;
    void updateE2eeContactKeyRemoteVerificationStateForPackage(IContactKeyStatusCallback callback, String deviceId, String accountId, String ownerPackageName, int state) = 13;
    void removeE2eeContactKey(IContactKeyStatusCallback callback, String lookupKey, String deviceId, String accountId) = 14;
    void removeE2eeSelfKey(IContactKeyStatusCallback callback, String deviceId, String accountId) = 15;
    void getMaxKeySizeBytes(IContactKeyIntCallback callback) = 16;
    void getShowQrCodeIntent(IContactKeyIntentCallback callback, String accountId, boolean flag) = 17;
    void getScanQrCodeIntent(IContactKeyIntentCallback callback, String lookupKey, boolean flag) = 18;
    void getOnboardingIntent(IContactKeyIntentCallback callback, String arg1, String arg2, String arg3) = 19;
    void isEnabled(IContactKeyStatusCallback callback) = 21;
    void getAllE2eeContactKeysWithDataHolder(IContactKeysDataHolderCallback callback, String lookupKey) = 22;
    void getOwnerE2eeContactKeysWithDataHolder(IContactKeysDataHolderCallback callback, String lookupKey) = 23;
    void getAllOwnerE2eeContactKeysWithDataHolder(IContactKeysDataHolderCallback callback) = 24;
    void updateOrInsertE2eeContactKeyWithContactInfos(IContactKeyStatusCallback callback, String deviceId, String accountId, in byte[] keyValue, in List<ContactInfoParcelable> contactInfos) = 25;
    void getAllOwnerE2eeAccountContactKeys(IContactKeysDataHolderCallback callback) = 26;
    void removeE2eeAccountContactKey(IContactKeyStatusCallback callback, String deviceId, String accountId) = 27;
    void getE2eeAccountKeysForAccount(IContactKeysDataHolderCallback callback, String accountId) = 28;
    void updateAllE2eeAccountKeys(IContactKeyStatusCallback callback, in DataHolder accountKeyInfos) = 29;
    void getScanQrCodeIntentForAccount(IContactKeyIntentCallback callback, String packageName, String accountId) = 30;
    void registerAccountContactKeysListener(IContactKeyStatusCallback callback, in List<String> accountIds, IOnAccountContactKeysUpdatedListener listener, in ApiMetadata apiMetadata) = 31;
    void getAllOwnerE2eeAccountContactKeysV2(IContactKeysDataHolderCallback callback) = 32;
    void getE2eeAccountKeysForAccountV2(IContactKeysDataHolderCallback callback, String accountId) = 33;
}
