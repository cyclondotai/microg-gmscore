/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.passwords

import android.accounts.Account
import android.accounts.AccountManager
import android.content.Context
import androidx.annotation.RequiresApi
import org.microg.gms.cyclon.DeviceAccount
import java.net.URI

/** Cyclon's own launcher/core/GMS packages never have user logins for microG autofill to fill or save. */
internal val AUTOFILL_EXCLUDED_PACKAGES = setOf(
    "com.cyclon.app",
    "ai.cyclon.core",
    "com.google.android.gms",
)

internal fun isAutofillExcludedPackage(packageName: String?): Boolean =
    packageName != null && packageName in AUTOFILL_EXCLUDED_PACKAGES

internal fun autofillPackageFromRealm(realm: String, packageName: String? = null): String? {
    val explicit = packageName?.trim()?.takeIf { it.isNotEmpty() }
    if (!realm.startsWith("android://")) return null
    val fromRealm = realm.substringAfter('@', missingDelimiterValue = "").trimEnd('/').trim().takeIf { it.isNotEmpty() }
    return explicit ?: fromRealm
}

/**
 * Turns a stored password realm into a human-readable app name or website host.
 * Never returns the raw `android://<cert-hash>@<package>/` facet URI.
 */
internal fun formatAutofillTarget(
    realm: String,
    packageName: String? = null,
    resolveAppLabel: (String) -> String? = { null },
): String {
    if (realm.startsWith("android://")) {
        val pkg = autofillPackageFromRealm(realm, packageName)
        if (pkg != null) {
            val label = runCatching { resolveAppLabel(pkg) }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            return label ?: pkg
        }
        return realm.removePrefix("android://").substringAfter('@').trimEnd('/').ifBlank { realm }
    }
    return runCatching { URI(realm).host?.trim()?.takeIf { it.isNotEmpty() } }.getOrNull() ?: realm
}

internal fun formatAutofillTarget(context: Context, realm: String, packageName: String? = null): String =
    formatAutofillTarget(realm, packageName) { pkg ->
        val pm = context.packageManager
        val info = pm.getApplicationInfo(pkg, 0)
        pm.getApplicationLabel(info)?.toString()
    }

internal fun formatAutofillSaveDescription(targetLabel: String, destinationLabel: String?): String {
    val target = targetLabel.trim()
    val destination = destinationLabel?.trim()?.takeIf { it.isNotEmpty() }
    return when {
        target.isNotEmpty() && destination != null -> "$target · $destination"
        target.isNotEmpty() -> target
        destination != null -> destination
        else -> ""
    }
}

internal fun formatAutofillFillPresentation(
    username: String,
    targetLabel: String,
    fallbackLabel: String,
    accountName: String?,
    onDeviceLabel: String,
    multipleVaults: Boolean,
): Pair<String, String?> {
    val user = username.trim()
    val target = targetLabel.trim()
    val primary = user.ifEmpty { target }.ifEmpty { fallbackLabel }
    val secondary = when {
        multipleVaults -> accountName?.trim()?.takeIf { it.isNotEmpty() } ?: onDeviceLabel
        user.isNotEmpty() && target.isNotEmpty() -> target
        else -> null
    }
    return primary to secondary
}

internal data class SaveVaultCandidate(
    val accountName: String?,
    val hasExistingMatch: Boolean,
)

internal sealed class AutofillSaveDecision {
    /** Save immediately into [accountName] (null means "On this device"). */
    data class Direct(val accountName: String?) : AutofillSaveDecision()
    /** Ask the owner to choose among [accountNames] (Google accounts first, null for "On this device" last). */
    data class Choose(val accountNames: List<String?>) : AutofillSaveDecision()
    /** No vault accepts automatic saving for this realm. */
    data object None : AutofillSaveDecision()
}

private fun orderVaultAccounts(accountNames: List<String?>): List<String?> {
    val distinct = accountNames.distinct()
    val google = distinct.filterNotNull()
    val local = distinct.filter { it == null }
    return google + local
}

/**
 * Decides whether Android Autofill's save request should write directly to one vault or ask the owner to choose:
 * 1. If exactly one eligible vault already stores `(realm, username)`, update it in place.
 * 2. If multiple eligible vaults already store `(realm, username)`, let the owner pick among them.
 * 3. Otherwise, if exactly one eligible Google account has password sync ready, save directly to it.
 * 4. If no Google account is eligible and "On this device" is eligible, save directly to "On this device".
 * 5. Only open the chooser when two or more eligible Google accounts exist and none already holds the login.
 */
internal fun chooseAutofillSaveVault(candidates: List<SaveVaultCandidate>): AutofillSaveDecision {
    if (candidates.isEmpty()) return AutofillSaveDecision.None
    val merged = linkedMapOf<String?, Boolean>()
    for (candidate in candidates) {
        merged[candidate.accountName] = (merged[candidate.accountName] == true) || candidate.hasExistingMatch
    }
    val unique = merged.entries.map { SaveVaultCandidate(it.key, it.value) }
    val matched = unique.filter { it.hasExistingMatch }
    if (matched.size == 1) return AutofillSaveDecision.Direct(matched.single().accountName)
    if (matched.size > 1) return AutofillSaveDecision.Choose(orderVaultAccounts(matched.map { it.accountName }))
    val google = unique.filter { it.accountName != null }
    val local = unique.firstOrNull { it.accountName == null }
    return when {
        google.size == 1 -> AutofillSaveDecision.Direct(google.single().accountName)
        google.isEmpty() && local != null -> AutofillSaveDecision.Direct(null)
        google.size >= 2 -> AutofillSaveDecision.Choose(orderVaultAccounts(unique.map { it.accountName }))
        else -> AutofillSaveDecision.None
    }
}

@RequiresApi(28)
internal fun eligibleAutofillSaveVaults(context: Context, realm: String, username: String? = null): List<SaveVaultCandidate> {
    val result = mutableListOf<SaveVaultCandidate>()
    runCatching {
        val local = DevicePasswordVault(context)
        if (local.enabled) {
            val entries = local.list()
            if (entries.none { it.data.blocked && it.data.realm == realm }) {
                val matched = username != null && entries.any {
                    !it.data.blocked && it.data.matchesRealmAuthority(realm) && it.data.username == username
                }
                result += SaveVaultCandidate(accountName = null, hasExistingMatch = matched)
            }
        }
    }
    val accounts = DeviceAccount.visible(context, AccountManager.get(context).getAccountsByType("com.google"))
    for (account in accounts) {
        runCatching {
            val repo = PasswordRepository(context, account)
            if (repo.enabled && repo.store.locked { it.load().metadata != null }) {
                val entries = repo.list()
                if (entries.none { it.data.blocked && it.data.realm == realm }) {
                    val matched = username != null && entries.any {
                        !it.data.blocked && it.data.matchesRealmAuthority(realm) && it.data.username == username
                    }
                    result += SaveVaultCandidate(accountName = account.name, hasExistingMatch = matched)
                }
            }
        }
    }
    return result
}

@RequiresApi(28)
internal fun saveAutofillCredential(
    context: Context,
    account: Account?,
    realm: String,
    username: String,
    password: String,
    nowMillis: Long = System.currentTimeMillis(),
) {
    val repo: PasswordVault = account?.let { PasswordRepository(context, it) }
        ?: DevicePasswordVault(context)
    if (!repo.acceptsAutomaticSave(realm)) throw PasswordSaveBlockedException()
    val old = repo.list().singleOrNull {
        !it.data.blocked && it.data.matchesRealmAuthority(realm) && it.data.username == username
    }
    val data = old?.data?.withPassword(password, nowMillis) ?: PasswordData.create(
        realm, realm, username, password, nowMillis
    )
    repo.upsertAutomatic(Proto.field(1, data.encode()))
}
