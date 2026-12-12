/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package com.google.android.gms.contactkeys.internal;

import com.google.android.gms.contactkeys.E2eeAccountContactKeyParcelable;

interface IOnAccountContactKeysUpdatedListener {
    oneway void onAccountContactKeysUpdated(in List<E2eeAccountContactKeyParcelable> accountContactKeys) = 0;
}
