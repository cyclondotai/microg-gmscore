/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.passwords

/**
 * Pure-JVM destination selection and transactional upsert planner for programmatic agent password saves (CYC-4329).
 *
 * Keeps destination priority, multi-entry updates, blocked-entry unblocking, and cross-vault consistency
 * unit-testable without Keystore/SQLite:
 * 1. Update every matching non-blocked entry in every unlocked synced Google account vault. If a vault holding a
 *    match fails to commit (e.g. pending sync mutation), propagate the error instead of creating a duplicate elsewhere.
 * 2. If no synced vault held a match, create in the preferred unlocked synced Google account vault (case-insensitive)
 *    or the first unlocked synced vault.
 * 3. Whenever a synced Google vault saved/updated, also update any matching non-blocked entry in DevicePasswordVault
 *    so a stale on-device copy (from when Google sync was off) is never offered ahead of the synced password.
 * 4. If no unlocked synced Google vault is available, save (updating matches or creating) in DevicePasswordVault.
 */
internal object AgentPasswordSave {
    const val MAX_USERNAME_LENGTH = 1000
    const val MAX_PASSWORD_LENGTH = 4096

    /** Packages that never hold owner app logins in Cyclon Services (matches CYC-4274). */
    val EXCLUDED_PACKAGES = setOf(
        "com.cyclon.app",
        "ai.cyclon.core",
        "com.google.android.gms",
    )

    val BROWSER_PACKAGES = setOf(
        "com.android.chrome",
        "org.lineageos.jelly",
    )

    data class PlannedWrites(
        val hadMatch: Boolean,
        /** Entries to encrypt and persist; empty when all existing matches already hold the new password. */
        val writes: List<PasswordData>,
        val updatedCount: Int,
        val created: Boolean,
    )

    data class VaultSaveOutcome(
        val hadMatch: Boolean,
        val updatedCount: Int,
        val created: Boolean,
    )

    data class VaultTarget(
        val accountName: String?, // null = DevicePasswordVault ("device"), non-null = Google account ("google")
        val save: (createIfMissing: Boolean) -> VaultSaveOutcome,
    )

    data class SaveResult(
        val destination: String, // "google" or "device"
        val account: String?,
        val updatedExisting: Boolean,
        val updatedCount: Int = 0,
    )

    /**
     * Pure-JVM planner executed inside a vault's `store.locked` transaction.
     * - Updates all matching non-blocked entries (skipping no-op writes when password is unchanged).
     * - When creating a new entry whose tag collides with a "Never save" (`blocked`) record (such as an empty
     *   username login on a blocked site), explicitly clears `blocked` (`field 12 = 0`) because the owner asked to save.
     */
    fun planVaultWrites(
        entries: List<PasswordData>,
        realm: String,
        username: String,
        secret: String,
        nowMillis: Long,
        createIfMissing: Boolean,
    ): PlannedWrites {
        val matches = entries.filter { !it.blocked && it.matchesRealmAuthority(realm) && it.username == username }
        if (matches.isNotEmpty()) {
            val updates = matches.filter { it.password != secret }.map { it.withPassword(secret, nowMillis) }
            return PlannedWrites(hadMatch = true, writes = updates, updatedCount = matches.size, created = false)
        }
        if (!createIfMissing) {
            return PlannedWrites(hadMatch = false, writes = emptyList(), updatedCount = 0, created = false)
        }
        val fresh = PasswordData.create(realm, realm, username, secret, nowMillis)
        val blockedTwin = entries.firstOrNull { it.blocked && it.tag() == fresh.tag() }
        val entry = blockedTwin?.withBlocked(false)?.withPassword(secret, nowMillis) ?: fresh
        return PlannedWrites(hadMatch = false, writes = listOf(entry), updatedCount = 0, created = true)
    }

    fun save(
        realm: String,
        username: String,
        password: CharArray,
        preferredAccount: String?,
        syncedVaults: List<VaultTarget>,
        deviceVault: VaultTarget,
        deviceOnly: Boolean = false,
    ): SaveResult {
        if (realm.isBlank() || username.length > MAX_USERNAME_LENGTH ||
            password.isEmpty() || password.size > MAX_PASSWORD_LENGTH) {
            throw SecurityException("Invalid password save input")
        }

        if (deviceOnly) {
            val deviceOutcome = deviceVault.save(true)
            return SaveResult(
                destination = "device",
                account = null,
                updatedExisting = deviceOutcome.hadMatch,
                updatedCount = deviceOutcome.updatedCount,
            )
        }

        // 1. Update every matching non-blocked entry across all unlocked synced vaults.
        // Skip only vaults that became unavailable/locked; propagate mutation or storage failures so a vault holding
        // an existing match never silently duplicates into another vault.
        val updatedSyncedAccounts = mutableListOf<String>()
        var totalUpdated = 0
        for (candidate in syncedVaults) {
            val outcome = try {
                candidate.save(false)
            } catch (_: VaultLockedException) {
                continue
            }
            if (outcome.hadMatch) {
                candidate.accountName?.let { updatedSyncedAccounts.add(it) }
                totalUpdated += outcome.updatedCount
            }
        }
        if (updatedSyncedAccounts.isNotEmpty()) {
            // Keep any stale on-device copy in sync so candidates() never offers an outdated local password first.
            // Propagate device-vault failures instead of silently leaving a stale higher-priority local entry behind.
            val deviceSync = deviceVault.save(false)
            val primaryAccount = preferredAccount?.let { pref ->
                updatedSyncedAccounts.firstOrNull { it.equals(pref, ignoreCase = true) }
            } ?: updatedSyncedAccounts.first()
            return SaveResult(
                destination = "google",
                account = primaryAccount,
                updatedExisting = true,
                updatedCount = totalUpdated + deviceSync.updatedCount,
            )
        }

        // 2. No synced vault held an existing match: create in preferred synced account, else first available synced vault.
        // Fall back only when a synced vault became locked/unavailable (VaultLockedException), never on a concurrent
        // PendingMutationException or commit error that would otherwise duplicate the login elsewhere.
        val orderedSynced = if (!preferredAccount.isNullOrBlank()) {
            val preferred = syncedVaults.filter { it.accountName.equals(preferredAccount, ignoreCase = true) }
            val rest = syncedVaults.filterNot { it.accountName.equals(preferredAccount, ignoreCase = true) }
            preferred + rest
        } else {
            syncedVaults
        }
        for (candidate in orderedSynced) {
            val outcome = try {
                candidate.save(true)
            } catch (_: VaultLockedException) {
                continue
            }
            if (outcome.created || outcome.hadMatch) {
                val deviceSync = deviceVault.save(false)
                return SaveResult(
                    destination = "google",
                    account = candidate.accountName,
                    updatedExisting = outcome.hadMatch || deviceSync.hadMatch,
                    updatedCount = outcome.updatedCount + deviceSync.updatedCount,
                )
            }
        }

        // 3. No unlocked synced Google vault available: save into the on-device vault.
        val deviceOutcome = deviceVault.save(true)
        return SaveResult(
            destination = "device",
            account = null,
            updatedExisting = deviceOutcome.hadMatch,
            updatedCount = deviceOutcome.updatedCount,
        )
    }
}
