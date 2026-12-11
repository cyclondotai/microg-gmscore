/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.mdisync

import android.accounts.AccountManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Cleans up cached MDI profile files when Google accounts are removed from AccountManager.
 */
class MdiProfileAccountsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != AccountManager.LOGIN_ACCOUNTS_CHANGED_ACTION) return
        MdiProfileSyncManager.cleanupRemovedAccountsAsync(context)
    }
}
