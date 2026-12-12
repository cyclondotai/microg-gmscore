/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.passwords

import org.microg.gms.cyclon.DeviceAccount
import android.accounts.Account
import android.accounts.AccountManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.os.UserManager
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Only PasswordAgentFillProvider's authenticated Core caller can reach this native broker. */
internal class AgentSignInBroker(private val context: Context) {
    private val accounts = AccountManager.get(context)
    private val access = AgentSignInAccess(context)
    private class Choice(val account: Account?, val userId: String?, val tag: String, val incarnation: String) {
        val vaultKey get() = AgentSignInAccess.vaultKey(userId)
        override fun toString() = "SignInChoice[redacted]"
    }

    fun call(method: String, ref: String?, input: Bundle?): Bundle {
        requireStorageOpen()
        return when (method) {
            "candidates" -> {
                if (ref != null) throw SecurityException()
                candidates(PasswordAgentFillTarget.from(context, input ?: throw SecurityException()))
            }
            "set_access" -> {
                // Rolling-upgrade compatibility with older Core builds: validate the reference and return success
                // without storing Ask/Never (CYC-3345: every matching saved login is Always).
                val choice = choice(ref)
                withChoice(choice) { requireStorageOpen() }
                Bundle.EMPTY
            }
            "redeem" -> {
                val choice = choice(ref)
                val extras = input ?: throw SecurityException()
                val approval = extras.getString("approval")
                if (approval != null && approval !in setOf("once", "always")) throw SecurityException()
                val request = PasswordAgentFillRequest.from(context, extras)
                val vault = vault(choice)
                val lookup = vault.readLookupSnapshot()
                val before = lookup.entries.singleOrNull { it.first == choice.tag }?.second ?: throw SecurityException()
                if (!PasswordAffiliationMatcher(context, vault, lookup.snapshot).canFill(before, request.realm)) throw SecurityException()
                val realm = before.realm
                val username = before.username
                claimHandle(request.handle, request.deadline)
                PasswordAgentFillRequests.put(request)
                try { deliver(choice, request, realm, username) }
                finally { PasswordAgentFillRequests.cancel(request.handle) }
                Bundle.EMPTY
            }
            "status" -> {
                if (ref != null) throw SecurityException()
                status()
            }
            "save" -> {
                if (ref != null) throw SecurityException()
                save(input ?: throw SecurityException())
            }
            else -> throw SecurityException()
        }
    }

    private fun status(): Bundle {
        val synced = arrayListOf<String>()
        for (account in DeviceAccount.visible(context, accounts.getAccountsByType("com.google")).take(20)) {
            val ready = runCatching {
                val userId = stableId(account)
                val repo = vault(account, userId) as? PasswordRepository ?: return@runCatching false
                repo.isUnlockedForSave()
            }.getOrDefault(false)
            if (ready) synced.add(account.name)
        }
        return Bundle().apply {
            putBoolean("has_synced_account", synced.isNotEmpty())
            putStringArrayList("synced_accounts", synced)
            putBoolean("device_vault_available", true)
            putBoolean("save_v1", true)
        }
    }

    private fun save(extras: Bundle): Bundle {
        val password = extras.getCharArray("password")
        extras.remove("password")
        try {
            if (password == null || password.isEmpty() || password.size > AgentPasswordSave.MAX_PASSWORD_LENGTH) {
                throw SecurityException()
            }
            val target = PasswordAgentFillTarget.from(context, extras)
            if (target.packageName in AgentPasswordSave.EXCLUDED_PACKAGES) throw SecurityException()
            if (!target.web && isBrowserPackage(target.packageName)) throw SecurityException()
            val username = extras.getString("username") ?: throw SecurityException()
            if (username.length > AgentPasswordSave.MAX_USERNAME_LENGTH) throw SecurityException()
            val preferredAccount = extras.getString("account")?.trim()?.takeIf { it.isNotEmpty() }
            val requestedDestination = extras.getString("destination")?.trim()?.takeIf { it.isNotEmpty() }
            if (requestedDestination != null && requestedDestination !in setOf("google", "device")) {
                throw SecurityException()
            }
            val deviceOnly = requestedDestination == "device"
            val nowMillis = System.currentTimeMillis()

            val syncedCandidates = mutableListOf<AgentPasswordSave.VaultTarget>()
            if (!deviceOnly) {
                for (account in DeviceAccount.visible(context, accounts.getAccountsByType("com.google")).take(20)) {
                    val candidate = runCatching {
                        val userId = stableId(account)
                        val repo = vault(account, userId) as? PasswordRepository ?: return@runCatching null
                        if (!repo.isUnlockedForSave()) return@runCatching null
                        AgentPasswordSave.VaultTarget(
                            accountName = account.name,
                            save = { createIfMissing ->
                                repo.saveAgentPassword(
                                    realm = target.realm,
                                    username = username,
                                    password = password,
                                    nowMillis = nowMillis,
                                    createIfMissing = createIfMissing,
                                ) {
                                    requireStorageOpen()
                                    if (stableId(account) != userId || !repo.enabled || !target.valid(context)) {
                                        throw SecurityException()
                                    }
                                }
                            },
                        )
                    }.getOrNull()
                    if (candidate != null) syncedCandidates.add(candidate)
                }
            }

            val deviceVault = DevicePasswordVault(context)
            val deviceCandidate = AgentPasswordSave.VaultTarget(
                accountName = null,
                save = { createIfMissing ->
                    deviceVault.saveAgentPassword(
                        realm = target.realm,
                        username = username,
                        password = password,
                        nowMillis = nowMillis,
                        createIfMissing = createIfMissing,
                    ) {
                        requireStorageOpen()
                        if (!target.valid(context)) throw SecurityException()
                    }
                },
            )

            val saved = AgentPasswordSave.save(
                realm = target.realm,
                username = username,
                password = password,
                preferredAccount = preferredAccount,
                syncedVaults = syncedCandidates,
                deviceVault = deviceCandidate,
                deviceOnly = deviceOnly,
            )
            return Bundle().apply {
                putBoolean("saved", true)
                putString("destination", saved.destination)
                saved.account?.let { putString("account", it) }
                putBoolean("updated", saved.updatedExisting)
                putInt("updated_count", saved.updatedCount)
            }
        } finally {
            password?.fill('\u0000')
        }
    }

    private fun isBrowserPackage(packageName: String): Boolean {
        if (packageName in AgentPasswordSave.BROWSER_PACKAGES) return true
        val browserIntent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_APP_BROWSER)
            .setPackage(packageName)
        return runCatching {
            context.packageManager.queryIntentActivities(browserIntent, PackageManager.MATCH_ALL).isNotEmpty()
        }.getOrDefault(false)
    }

    private fun deliver(choice: Choice, request: PasswordAgentFillRequest, realm: String, username: String) {
        withChoice(choice) { current ->
            // The earlier affiliation proof covers exactly this entry's current realm.
            if (current.realm != realm || current.username != username || current.blocked || current.password.isEmpty()) throw SecurityException()
            access.redeem(choice.vaultKey, choice.tag, choice.incarnation) {
                requireStorageOpen()
                if (!request.valid(context)) throw SecurityException()
                request.deliver(context, current.password.toCharArray())
            }
        }
    }

    private fun candidates(target: PasswordAgentFillTarget): Bundle {
        val rows = arrayListOf<Bundle>()
        val owners: List<Account?> = listOf(null) + DeviceAccount.visible(context, accounts.getAccountsByType("com.google")).take(20)
        val budget = NetworkBudget(elapsedRealtime = SystemClock::elapsedRealtime)
        val links = PasswordAssetLinks(context.applicationContext)
        for (account in owners) {
            // A locked/disabled account must not prevent using a separate available vault.
            try {
                val userId = stableId(account)
                val vault = vault(account, userId)
                if (!vault.enabled) continue
                val vaultKey = AgentSignInAccess.vaultKey(userId)
                for (attempt in 0..1) {
                    val lookup = vault.readLookupSnapshot()
                    val matcher = PasswordAffiliationMatcher(context, vault, lookup.snapshot, budget, links)
                    val vaultRows = arrayListOf<Bundle>()
                    var stale = false
                    for ((tag, data) in lookup.entries) {
                        if (rows.size + vaultRows.size >= 200) break
                        if (data.username.length > 1000 || data.blocked || data.password.isEmpty() ||
                            !matcher.canFill(data, target.realm)) continue
                        requireStorageOpen()
                        if (stableId(account) != userId || !vault.enabled || !target.valid(context)) throw SecurityException()
                        val state = access.getIfCurrent(vaultKey, tag) { vault.ciphertextMatches(lookup.ciphertextDigest) }
                        if (state == null) {
                            stale = true
                            break
                        }
                        val choice = Choice(account, userId, tag, state.incarnation)
                        val ref = remember(choice)
                        vaultRows.add(Bundle().apply {
                            putString("ref", ref); putString("username", data.username)
                            putString("account", account?.name ?: context.getString(com.google.android.gms.R.string.passwords_on_device))
                            // Wire compatibility: every saved login is Always with no device-auth prompt (CYC-3345).
                            putString("access", "always")
                            putBoolean("require_authentication", false)
                            state.lastUsed?.let { putLong("last_used", it) }
                        })
                    }
                    if (!stale) {
                        rows.addAll(vaultRows)
                        break
                    }
                }
            } catch (_: Exception) { /* Account disabled, removed or locked while enumerating. */ }
        }
        if (!target.valid(context)) throw SecurityException()
        requireStorageOpen()
        return Bundle().apply { putParcelableArrayList("accounts", rows); putBoolean("background_signin_v1", true) }
    }

    /**
     * CYC-2677: the lock state decides nothing here; a locked phone signs in as the unlocked one does. Before the first
     * unlock after a restart the vault's credential-encrypted storage is closed, which is the one thing that waits.
     */
    private fun requireStorageOpen() {
        val users = context.getSystemService(Context.USER_SERVICE) as? UserManager ?: throw SecurityException()
        if (!AgentSignInLockPolicy.storageOpen(users.isUserUnlocked)) throw SecurityException()
    }
    private fun stableId(account: Account?): String? {
        if (account == null) return null
        if (account !in accounts.getAccountsByType("com.google")) throw SecurityException()
        return accounts.getUserData(account, "GoogleUserId")?.takeIf { it.isNotBlank() } ?: throw SecurityException()
    }
    private fun vault(choice: Choice) = vault(choice.account, choice.userId)
    private fun vault(account: Account?, userId: String?): PasswordVault {
        if (stableId(account) != userId) throw SecurityException()
        return account?.let { PasswordRepository(context, it) } ?: DevicePasswordVault(context)
    }
    private fun <T> withChoice(choice: Choice, vault: PasswordVault = vault(choice), checkIncarnation: Boolean = true,
        action: (PasswordData) -> T): T {
        fun apply(data: PasswordData): T {
            if (stableId(choice.account) != choice.userId || !vault.enabled) throw SecurityException()
            if (checkIncarnation && access.get(choice.vaultKey, choice.tag).incarnation != choice.incarnation) throw SecurityException()
            return action(data)
        }
        return when (vault) {
            is PasswordRepository -> vault.withAgentEntry(choice.tag, ::apply)
            is DevicePasswordVault -> vault.withAgentEntry(choice.tag, ::apply)
            else -> throw SecurityException()
        }
    }

    companion object {
        private val key = ByteArray(32).also(SecureRandom()::nextBytes)
        private val choices = LinkedHashMap<String, Choice>()
        private val handles = LinkedHashMap<String, Long>()
        @Synchronized private fun remember(choice: Choice): String {
            val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
            val raw = Proto.field(1, choice.vaultKey) + Proto.field(2, choice.tag) + Proto.field(3, choice.incarnation)
            val ref = mac.doFinal(raw).joinToString("") { "%02x".format(it) }
            choices[ref] = choice
            while (choices.size > 1024) choices.remove(choices.keys.first())
            return ref
        }
        @Synchronized private fun choice(ref: String?): Choice = choices[ref] ?: throw SecurityException()
        @Synchronized private fun claimHandle(handle: String, deadline: Long) {
            val now = SystemClock.elapsedRealtime()
            handles.entries.removeAll { it.value <= now }
            if (handles.containsKey(handle) || handles.size >= 1024) throw SecurityException()
            handles[handle] = deadline
        }
    }
}
