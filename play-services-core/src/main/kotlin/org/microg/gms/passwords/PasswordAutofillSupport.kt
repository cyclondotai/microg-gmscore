/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.passwords

import android.accounts.Account
import android.accounts.AccountManager
import android.content.Context
import androidx.annotation.RequiresApi
import org.microg.gms.cyclon.DeviceAccount
import java.net.URI
import java.util.Locale
import java.util.regex.Matcher
import java.util.regex.Pattern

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

/** What one saved login shows in the keyboard's fill chip and in the dropdown under the field. */
internal data class AutofillFillText(val title: String, val subtitle: String?)

/**
 * The words on one saved login's fill chip (keyboard strip) and dropdown row. The title is the login's username, or the
 * app/site name when it has none. The subtitle names the vault the login comes from, and only when two or more vaults
 * offer logins here; with one vault (the common case) it is null, as the app's name would only repeat what is on screen.
 */
internal fun formatAutofillFillText(
    username: String,
    targetLabel: String,
    fallbackLabel: String,
    accountName: String?,
    onDeviceLabel: String,
    multipleVaults: Boolean,
): AutofillFillText {
    val title = username.trim().ifEmpty { targetLabel.trim() }.ifEmpty { fallbackLabel }
    val subtitle = if (multipleVaults) accountName?.trim()?.takeIf { it.isNotEmpty() } ?: onDeviceLabel else null
    return AutofillFillText(title, subtitle)
}

/** Usernames longer than this only match on their first [AUTOFILL_PREFIX_FILTER_MAX_CHARS] characters. */
internal const val AUTOFILL_PREFIX_FILTER_MAX_CHARS = 64

/**
 * A dataset filter that keeps a saved login visible while the owner types the start of its [username].
 *
 * Authenticated datasets carry no value, so without a filter Android's dropdown (FillUi) and keyboard strip
 * (InlineFillUi) hide every saved login on the first keystroke. Both lowercase the typed text and call
 * `filter.matcher(typed).matches()`, so the pattern must match the whole typed text when it is any prefix of the
 * username: nested optional groups, one quoted code point each, `(?:a(?:l(?:e(?:x)?)?)?)?`. Null for a blank username
 * (no filter: Android's default hides it on typing, as before).
 */
internal fun buildUsernamePrefixFilter(username: String, locale: Locale = Locale.getDefault()): Pattern? {
    val name = username.trim().lowercase(locale)
    if (name.isEmpty()) return null
    val codePoints = name.codePoints().limit(AUTOFILL_PREFIX_FILTER_MAX_CHARS.toLong()).toArray()
    val regex = StringBuilder()
    for (codePoint in codePoints) regex.append("(?:").append(Pattern.quote(String(Character.toChars(codePoint))))
    repeat(codePoints.size) { regex.append(")?") }
    return Pattern.compile(regex.toString(), Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE)
}

/**
 * Android uses inline keyboard UI for the whole FillResponse once any dataset carries an inline presentation and
 * skips datasets that lack one. Only use inline chips when every dataset fits within the keyboard's limit; otherwise
 * fall back to the scrollable dropdown so later logins remain reachable.
 */
internal fun shouldUseAutofillInlineSuggestions(datasetCount: Int, inlineLimit: Int): Boolean =
    inlineLimit > 0 && datasetCount in 1..inlineLimit

/** How a saved login ranks for this field: logins saved for exactly this app or site first, then the newest. */
internal data class AutofillChoiceRank(val exactRealm: Boolean, val recencyMicros: Long)

/** Orders [choices] most relevant first (see [AutofillChoiceRank]); equal ranks keep their vault order. */
internal fun <T> prioritizeAutofillChoices(choices: List<T>, rank: (T) -> AutofillChoiceRank): List<T> =
    choices.map { it to rank(it) }
        .sortedWith(compareByDescending<Pair<T, AutofillChoiceRank>> { it.second.exactRealm }.thenByDescending { it.second.recencyMicros })
        .map { it.first }

/**
 * Where the save card says a new password goes: "On this device", "Synced to Google" for the only Google account (or
 * the account's name when there are several), and [chooseLabel] when the owner picks on the next step.
 */
internal fun formatAutofillSaveDestination(
    decision: AutofillSaveDecision,
    googleAccountCount: Int,
    onDeviceLabel: String,
    syncedLabel: String,
    chooseLabel: String,
): String? = when (decision) {
    is AutofillSaveDecision.Direct -> when {
        decision.accountName == null -> onDeviceLabel
        googleAccountCount > 1 -> decision.accountName
        else -> syncedLabel
    }
    is AutofillSaveDecision.Choose -> chooseLabel
    AutofillSaveDecision.None -> null
}

/**
 * The save card's second line is built by Android at save time from the username the owner typed, with a
 * CharSequenceTransformation: [AUTOFILL_SAVE_USERNAME_PATTERN] on the username field, replaced by
 * [autofillSaveCardReplacement]. A blank or missing username does not match, so the template's own text (the
 * destination alone) stays, without a stray middot.
 */
internal val AUTOFILL_SAVE_USERNAME_PATTERN: Pattern = Pattern.compile("^\\s*(\\S(?:.*\\S)?)\\s*$")

internal fun autofillSaveCardReplacement(destination: String): String =
    "\$1 · " + Matcher.quoteReplacement(destination.trim())

/** The save card's second line as Android renders it: "username · destination", or the destination alone. */
internal fun formatAutofillSaveCardLine(username: String?, destination: String): String {
    val matcher = AUTOFILL_SAVE_USERNAME_PATTERN.matcher(username ?: return destination.trim())
    return if (matcher.find()) matcher.replaceAll(autofillSaveCardReplacement(destination)) else destination.trim()
}

/** The letter a website's monogram shows: its host's first letter or digit, past a leading "www.". */
internal fun autofillMonogramLetter(label: String): String {
    val text = label.trim().removePrefix("www.").removePrefix("WWW.")
    val index = text.indexOfFirst { it.isLetterOrDigit() }
    if (index < 0) return "?"
    val codePoint = text.codePointAt(index)
    return String(Character.toChars(codePoint)).uppercase(Locale.ROOT)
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

internal const val AUTOFILL_CLIENT_STATE_PROMISED_DIRECT = "cyclon.promised_save_direct"
internal const val AUTOFILL_CLIENT_STATE_PROMISED_CHOOSE = "cyclon.promised_save_choose"
internal const val AUTOFILL_CLIENT_STATE_PROMISED_ACCOUNT = "cyclon.promised_save_account"
internal const val AUTOFILL_PAYLOAD_FORCE_CHOOSE = "forceChoose"

internal fun orderAutofillVaultAccounts(accountNames: List<String?>): List<String?> {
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
    if (matched.size > 1) return AutofillSaveDecision.Choose(orderAutofillVaultAccounts(matched.map { it.accountName }))
    val google = unique.filter { it.accountName != null }
    val local = unique.firstOrNull { it.accountName == null }
    return when {
        google.size == 1 -> AutofillSaveDecision.Direct(google.single().accountName)
        google.isEmpty() && local != null -> AutofillSaveDecision.Direct(null)
        google.size >= 2 -> AutofillSaveDecision.Choose(orderAutofillVaultAccounts(unique.map { it.accountName }))
        else -> AutofillSaveDecision.None
    }
}

/**
 * Reconciles the save-time vault [decision] against the destination Android's native Save sheet promised during
 * `onFillRequest`. If the sheet named a specific vault (for example a Google account) and save-time matching instead
 * resolves to another vault (for example an existing on-device match for the typed username), open the chooser so the
 * owner decides instead of silently saving to a different vault.
 */
internal fun reconcileAutofillSaveDecision(
    decision: AutofillSaveDecision,
    candidates: List<SaveVaultCandidate>,
    hasPromisedDirect: Boolean,
    promisedAccount: String?,
    hasPromisedChoose: Boolean = false,
): AutofillSaveDecision {
    if (decision is AutofillSaveDecision.Direct) {
        if (hasPromisedChoose || (hasPromisedDirect && decision.accountName != promisedAccount)) {
            val all = orderAutofillVaultAccounts(candidates.map { it.accountName })
            return if (all.isNotEmpty()) AutofillSaveDecision.Choose(all) else AutofillSaveDecision.None
        }
    }
    return decision
}

@RequiresApi(28)
internal fun eligibleAutofillSaveVaults(context: Context, realm: String, username: String? = null): List<SaveVaultCandidate> {
    val result = mutableListOf<SaveVaultCandidate>()
    runCatching {
        val local = DevicePasswordVault(context)
        if (local.enabled) {
            val entries = local.readLookupSnapshot().entries
            if (entries.none { it.second.blocked && it.second.realm == realm }) {
                val matched = username != null && entries.any {
                    !it.second.blocked && it.second.matchesRealmAuthority(realm) && it.second.username == username
                }
                result += SaveVaultCandidate(accountName = null, hasExistingMatch = matched)
            }
        }
    }
    val accounts = DeviceAccount.visible(context, AccountManager.get(context).getAccountsByType("com.google"))
    for (account in accounts) {
        runCatching {
            val repo = PasswordRepository(context, account)
            if (repo.enabled) {
                val entries = repo.readLookupSnapshot().entries
                if (entries.none { it.second.blocked && it.second.realm == realm }) {
                    val matched = username != null && entries.any {
                        !it.second.blocked && it.second.matchesRealmAuthority(realm) && it.second.username == username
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
    val data = (old?.data?.withPassword(password, nowMillis) ?: PasswordData.create(
        realm, realm, username, password, nowMillis
    )).withLastUsed(nowMillis)
    repo.upsertAutomatic(Proto.field(1, data.encode()))
    if (account != null) {
        runCatching { AccountCreationHistory.recordCreation(context, account.name, nowMillis) }
    }
}
