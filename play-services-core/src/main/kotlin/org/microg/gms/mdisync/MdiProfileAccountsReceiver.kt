/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.mdisync

import android.accounts.Account
import android.accounts.AccountManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.microg.gms.auth.AuthConstants

/**
 * Cleans up cached MDI profile files when Google accounts are removed from AccountManager.
 */
class MdiProfileAccountsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != AccountManager.LOGIN_ACCOUNTS_CHANGED_ACTION) return
        val pendingResult = goAsync()
        MdiProfileSyncManager.cleanupRemovedAccountsAsync(context) {
            pendingResult?.finish()
        }
    }
}

/**
 * Non-exported receiver in the main GMS process so profile syncs triggered from `:ui`
 * (e.g. LoginActivity, PeopleManager.updateOwnerAvatar) run under the same per-account lock
 * and process lifecycle as MdiSyncService.
 */
class MdiProfileInternalSyncReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_INTERNAL_PROFILE_SYNC) return
        val accountName = intent.getStringExtra(EXTRA_ACCOUNT_NAME)
        if (accountName.isNullOrBlank()) return
        val accountType = intent.getStringExtra(EXTRA_ACCOUNT_TYPE) ?: AuthConstants.DEFAULT_ACCOUNT_TYPE
        val refreshRemote = intent.getBooleanExtra(EXTRA_REFRESH_REMOTE, true)
        // Dispatch without holding goAsync() across network I/O so slow HTTP timeouts cannot trigger a broadcast ANR.
        MdiProfileSyncManager.executeBackgroundSyncInCurrentProcess(
            context = context,
            account = Account(accountName, accountType),
            refreshRemote = refreshRemote
        )
    }

    companion object {
        internal const val ACTION_INTERNAL_PROFILE_SYNC = "org.microg.gms.mdisync.INTERNAL_PROFILE_SYNC"
        internal const val EXTRA_ACCOUNT_NAME = "account_name"
        internal const val EXTRA_ACCOUNT_TYPE = "account_type"
        internal const val EXTRA_REFRESH_REMOTE = "refresh_remote"
    }
}
