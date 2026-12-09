/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.contactkeys

import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.data.DataHolder
import com.google.android.gms.common.internal.safeparcel.SafeParcelableSerializer
import com.google.android.gms.contactkeys.E2eeAccountContactKeyParcelable
import com.google.android.gms.contactkeys.E2eeAccountKeyInfo
import com.google.android.gms.contactkeys.E2eeContactKeyParcelable

/**
 * The DataHolder tables the ContactKeys client reads and writes. Clients read columns by name, so the names are the
 * contract; every row has every column (null where it does not apply).
 */
internal object ContactKeyDataHolders {
    const val LOOKUP_KEY = "lookupKey"
    const val DEVICE_ID = "deviceId"
    const val ACCOUNT_ID = "accountId"
    const val OWNER_PACKAGE_NAME = "ownerPackageName"
    const val TIME_UPDATED = "timeUpdated"
    const val KEY_VALUE = "keyValue"
    const val REMOTE_VERIFICATION_STATE = "remoteVerificationState"
    const val LOCAL_VERIFICATION_STATE = "localVerificationState"
    const val DISPLAY_NAME = "displayName"
    const val PHONE_NUMBER = "phoneNumber"
    const val EMAIL_ADDRESS = "emailAddress"

    /** Version 1 account keys: one serialized E2eeAccountContactKeyParcelable per row. */
    const val ACCOUNT_CONTACT_KEY = "accountContactKey"

    /** Version 2 account keys: key rows and contact rows, joined by keyId. Clients tell the versions apart by this column. */
    const val IS_CONTACT_INFO = "isContactInfo"
    const val KEY_ID = "keyId"
    const val CONTACT_INFOS_SIZE = "contactInfosSize"

    /** updateAllE2eeAccountKeys input: one serialized E2eeAccountKeyInfo per row. */
    const val ACCOUNT_KEY_INFO = "accountKeyInfo"

    val CONTACT_KEY_COLUMNS = arrayOf(
        LOOKUP_KEY, DEVICE_ID, ACCOUNT_ID, OWNER_PACKAGE_NAME, TIME_UPDATED, KEY_VALUE,
        REMOTE_VERIFICATION_STATE, LOCAL_VERIFICATION_STATE, DISPLAY_NAME, PHONE_NUMBER, EMAIL_ADDRESS,
    )

    val ACCOUNT_KEY_V2_COLUMNS = arrayOf(
        IS_CONTACT_INFO, KEY_ID, LOOKUP_KEY, DISPLAY_NAME, PHONE_NUMBER, EMAIL_ADDRESS, DEVICE_ID, ACCOUNT_ID,
        OWNER_PACKAGE_NAME, TIME_UPDATED, KEY_VALUE, REMOTE_VERIFICATION_STATE, LOCAL_VERIFICATION_STATE, CONTACT_INFOS_SIZE,
    )

    /** Rows of getAll/getOwner…E2eeContactKeysWithDataHolder: one per key and attached contact. */
    fun contactKeys(keys: List<E2eeContactKeyParcelable>): DataHolder {
        val builder = DataHolder.builder(CONTACT_KEY_COLUMNS)
        for (key in keys) {
            builder.withRow(row(
                LOOKUP_KEY to key.lookupKey, DEVICE_ID to key.deviceId, ACCOUNT_ID to key.accountId,
                OWNER_PACKAGE_NAME to key.ownerPackageName, TIME_UPDATED to key.timeUpdated, KEY_VALUE to key.keyValue,
                REMOTE_VERIFICATION_STATE to key.remoteVerificationState, LOCAL_VERIFICATION_STATE to key.localVerificationState,
                DISPLAY_NAME to key.displayName, PHONE_NUMBER to key.phoneNumber, EMAIL_ADDRESS to key.emailAddress,
            ))
        }
        return builder.build(CommonStatusCodes.SUCCESS)
    }

    /** Account keys for clients without account_contact_keys_v2. */
    fun accountKeysV1(keys: List<E2eeAccountContactKeyParcelable>): DataHolder {
        val builder = DataHolder.builder(arrayOf(ACCOUNT_CONTACT_KEY))
        for (key in keys) builder.withRow(row(ACCOUNT_CONTACT_KEY to SafeParcelableSerializer.serializeToBytes(key)))
        return builder.build(CommonStatusCodes.SUCCESS)
    }

    /**
     * Account keys as flat rows: each key row carries its keyId and how many contact rows share it; a client keeps a
     * key only when that count matches, so a key with no contacts is a key row with a count of 0.
     */
    fun accountKeysV2(keys: List<E2eeAccountContactKeyParcelable>): DataHolder {
        val builder = DataHolder.builder(ACCOUNT_KEY_V2_COLUMNS)
        keys.forEachIndexed { keyId, key ->
            builder.withRow(row(
                IS_CONTACT_INFO to 0L, KEY_ID to keyId, DEVICE_ID to key.deviceId, ACCOUNT_ID to key.accountId,
                OWNER_PACKAGE_NAME to key.ownerPackageName, TIME_UPDATED to key.timeUpdated, KEY_VALUE to key.keyValue,
                REMOTE_VERIFICATION_STATE to key.remoteVerificationState, LOCAL_VERIFICATION_STATE to key.localVerificationState,
                CONTACT_INFOS_SIZE to key.contactInfos.size,
            ))
            for (contact in key.contactInfos) {
                builder.withRow(row(
                    IS_CONTACT_INFO to 1L, KEY_ID to keyId, LOOKUP_KEY to contact.lookupKey, DISPLAY_NAME to contact.displayName,
                    PHONE_NUMBER to contact.phoneNumber, EMAIL_ADDRESS to contact.emailAddress,
                ))
            }
        }
        return builder.build(CommonStatusCodes.SUCCESS)
    }

    /** The table a client sends with updateAllE2eeAccountKeys. */
    fun accountKeyInfos(infos: List<E2eeAccountKeyInfo>): DataHolder {
        val builder = DataHolder.builder(arrayOf(ACCOUNT_KEY_INFO))
        for (info in infos) builder.withRow(row(ACCOUNT_KEY_INFO to SafeParcelableSerializer.serializeToBytes(info)))
        return builder.build(CommonStatusCodes.SUCCESS)
    }

    /** Reads updateAllE2eeAccountKeys' table; throws when a row is not a serialized E2eeAccountKeyInfo. */
    fun parseAccountKeyInfos(holder: DataHolder): List<E2eeAccountKeyInfo> = (0 until holder.count).map { row ->
        val bytes = holder.getByteArray(ACCOUNT_KEY_INFO, row, holder.getWindowIndex(row))
            ?: throw IllegalArgumentException("Row $row has no $ACCOUNT_KEY_INFO")
        SafeParcelableSerializer.deserializeFromBytes(bytes, E2eeAccountKeyInfo.CREATOR)
    }

    private fun row(vararg values: Pair<String, Any?>): HashMap<String, Any?> = hashMapOf(*values)
}
