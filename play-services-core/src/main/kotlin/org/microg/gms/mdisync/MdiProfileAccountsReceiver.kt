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
import android.util.Log
import org.microg.gms.auth.AuthConstants
import org.microg.gms.cyclon.DeviceAccount
import org.microg.gms.people.PeopleManager

private const val TAG = "MdiProfileReceivers"

/**
 * Cleans up cached MDI profile files when Google accounts are removed from AccountManager
 * and ensures periodic daily profile sync is scheduled when accounts exist.
 */
class MdiProfileAccountsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != AccountManager.LOGIN_ACCOUNTS_CHANGED_ACTION) return
        val pendingResult = goAsync()
        MdiProfilePeriodicSyncWorker.schedule(context)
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
        val maxAgeMillis = intent.getLongExtra(EXTRA_MAX_AGE_MILLIS, 0L)
        // Dispatch without holding goAsync() across network I/O so slow HTTP timeouts cannot trigger a broadcast ANR.
        MdiProfileSyncManager.executeBackgroundSyncInCurrentProcess(
            context = context,
            account = Account(accountName, accountType),
            refreshRemote = refreshRemote,
            maxAgeMillis = maxAgeMillis
        )
    }

    companion object {
        internal const val ACTION_INTERNAL_PROFILE_SYNC = "org.microg.gms.mdisync.INTERNAL_PROFILE_SYNC"
        internal const val EXTRA_ACCOUNT_NAME = "account_name"
        internal const val EXTRA_ACCOUNT_TYPE = "account_type"
        internal const val EXTRA_REFRESH_REMOTE = "refresh_remote"
        internal const val EXTRA_MAX_AGE_MILLIS = "max_age_millis"
    }
}

/**
 * Handles Google profile update push messages (`notification_type=sgbe_update_profile`, matching
 * stock GMS 26.11.36 `dchs`) delivered via GMS C2DM/MCS so remote avatar/name updates propagate
 * promptly without waiting for an app force-sync or daily periodic refresh.
 */
class MdiProfilePushReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        handlePushIntent(context, intent)
    }

    companion object {
        internal const val EXTRA_NOTIFICATION_TYPE = "notification_type"
        internal const val NOTIFICATION_TYPE_PROFILE_UPDATE = "sgbe_update_profile"
        internal const val EXTRA_USER_ID = "user_id"

        internal fun handlePushIntent(
            context: Context,
            intent: Intent,
            visibleAccountsProvider: (Context) -> Array<Account> = { ctx ->
                DeviceAccount.visible(
                    ctx,
                    AccountManager.get(ctx).getAccountsByType(AuthConstants.DEFAULT_ACCOUNT_TYPE)
                )
            },
            gaiaIdLookup: (Context, Account) -> String? = { ctx, account ->
                PeopleManager.getOwnerProfile(ctx, account.name)?.gaiaId?.takeIf { it.isNotBlank() }
                    ?: runCatching { AccountManager.get(ctx).getUserData(account, "GoogleUserId") }
                        .getOrNull()?.takeIf { it.isNotBlank() }
            },
            syncTrigger: (Context, Account) -> Unit = { ctx, account ->
                MdiProfileSyncManager.syncAccountAsync(ctx, account)
            }
        ): List<Account> {
            if (intent.getStringExtra(EXTRA_NOTIFICATION_TYPE) != NOTIFICATION_TYPE_PROFILE_UPDATE) {
                return emptyList()
            }
            val visibleAccounts = visibleAccountsProvider(context)
            if (visibleAccounts.isEmpty()) return emptyList()
            val targetUserId = intent.getStringExtra(EXTRA_USER_ID)?.takeIf { it.isNotBlank() }
            val matched = if (targetUserId != null) {
                visibleAccounts.filter { gaiaIdLookup(context, it) == targetUserId }
            } else {
                emptyList()
            }
            // Matches stock GMS dchs: sync the matched account if user_id resolves, else refresh all visible accounts.
            val targets = matched.ifEmpty { visibleAccounts.toList() }
            Log.d(TAG, "Received $NOTIFICATION_TYPE_PROFILE_UPDATE push; triggering profile sync for ${targets.size} account(s)")
            for (account in targets) {
                syncTrigger(context, account)
            }
            return targets
        }
    }
}
