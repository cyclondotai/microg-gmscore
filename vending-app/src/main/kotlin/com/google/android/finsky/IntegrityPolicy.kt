/* SPDX-License-Identifier: Apache-2.0 */
package com.google.android.finsky

import com.google.android.finsky.model.IntegrityErrorCode
import com.google.android.finsky.model.StandardIntegrityException
import java.io.IOException
import java.util.Locale

/** All timestamps and durations here are seconds, matching protobuf Timestamp.seconds. */
internal fun shouldRefreshDeviceIntegrity(
    nowSeconds: Long,
    createdSeconds: Long,
    lastRefreshSeconds: Long,
    hardExpirationSeconds: Long,
    softExpirationSeconds: Long,
    checkPeriodSeconds: Long,
    hasToken: Boolean,
): Boolean {
    if (!hasToken || createdSeconds <= 0 || createdSeconds > nowSeconds || lastRefreshSeconds > nowSeconds) return true
    val age = nowSeconds - createdSeconds
    return age >= hardExpirationSeconds ||
        (age >= softExpirationSeconds && nowSeconds - lastRefreshSeconds >= checkPeriodSeconds)
}

internal fun Throwable.classicIntegrityErrorCode(): Int = when (this) {
    is StandardIntegrityException -> code
    is IOException -> IntegrityErrorCode.NETWORK_ERROR
    else -> IntegrityErrorCode.INTERNAL_ERROR
}

internal fun isConsumerGoogleAccount(accountName: String): Boolean {
    val at = accountName.lastIndexOf('@')
    if (at < 0 || at == accountName.lastIndex) return false
    val domain = accountName.substring(at + 1).trim().lowercase(Locale.US)
    return domain == "gmail.com" || domain == "googlemail.com"
}

/**
 * Orders Google accounts for Play Integrity / Licensing requests:
 * 1. Accounts already known to hold a Play license for the package (consumer accounts first).
 * 2. Remaining consumer (@gmail.com / @googlemail.com) accounts (Workspace accounts are often
 *    restricted or rejected when paired with a personal sign-in).
 * 3. Remaining accounts (e.g., Google Workspace custom domains).
 */
internal fun orderPlayIntegrityAccountNames(
    accountNames: List<String>,
    licensedAccounts: Set<String> = emptySet(),
): List<String> {
    val unique = LinkedHashSet<String>(accountNames.size)
    for (name in accountNames) {
        if (name.isNotBlank()) unique.add(name)
    }
    return unique.sortedWith(
        compareBy<String>(
            { it !in licensedAccounts },
            { !isConsumerGoogleAccount(it) },
        )
    )
}

internal fun resolveLicensingFlags(
    licensingEnabled: Boolean,
    purchaseFreeApps: Boolean,
): Pair<Boolean, Boolean> = licensingEnabled to (licensingEnabled && purchaseFreeApps)

internal fun normalizeWebViewRequestMode(webViewRequestMode: Int): Int =
    webViewRequestMode.takeIf { it in 0..2 } ?: 0

internal data class WarmUpSessionKey(
    val packageName: String,
    val cloudProjectNumber: Long,
    val webViewRequestMode: Int,
    val sessionId: Long,
) {
    fun encodeKey(): String = "$packageName|$cloudProjectNumber|${normalizeWebViewRequestMode(webViewRequestMode)}|$sessionId"
}

internal class WarmUpSessionStore(private val maxEntries: Int = 256) {
    private val sessions = object : LinkedHashMap<WarmUpSessionKey, String>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<WarmUpSessionKey, String>?): Boolean =
            size > maxEntries
    }

    @Synchronized
    fun bind(key: WarmUpSessionKey, accountName: String) {
        if (key.sessionId == 0L || accountName.isBlank()) return
        sessions[key.copy(webViewRequestMode = normalizeWebViewRequestMode(key.webViewRequestMode))] = accountName
    }

    @Synchronized
    fun lookup(key: WarmUpSessionKey): String? {
        if (key.sessionId == 0L) return null
        return sessions[key.copy(webViewRequestMode = normalizeWebViewRequestMode(key.webViewRequestMode))]
    }

    @Synchronized
    fun clear() {
        sessions.clear()
    }
}

internal fun parsePersistedWarmUpSessions(serialized: String?): LinkedHashMap<String, String> {
    val map = LinkedHashMap<String, String>()
    if (serialized.isNullOrBlank()) return map
    for (line in serialized.lineSequence()) {
        val sep = line.indexOf('=')
        if (sep <= 0 || sep == line.lastIndex) continue
        val key = line.substring(0, sep)
        val value = line.substring(sep + 1)
        if (key.isNotBlank() && value.isNotBlank()) {
            map.remove(key)
            map[key] = value
        }
    }
    return map
}

internal fun serializePersistedWarmUpSessions(
    entries: LinkedHashMap<String, String>,
    maxEntries: Int = 64,
): String {
    while (entries.size > maxEntries) {
        val oldest = entries.entries.iterator().next().key
        entries.remove(oldest)
    }
    return entries.entries.joinToString("\n") { (k, v) -> "$k=$v" }
}

internal fun isCacheEntryFresh(cachedAtMs: Long, nowMs: Long, ttlMs: Long): Boolean =
    cachedAtMs > 0L && nowMs >= cachedAtMs && nowMs - cachedAtMs < ttlMs

internal fun <T> selectIntegrityRequestWrapper(
    candidates: List<T>,
    preferredAccountNames: List<String>,
    accountNameOf: (T) -> String?,
    isExpired: (T) -> Boolean,
    boundAccountName: String? = null,
): T? {
    if (boundAccountName != null) {
        return candidates.firstOrNull { accountNameOf(it) == boundAccountName && !isExpired(it) }
            ?: candidates.firstOrNull { accountNameOf(it) == boundAccountName }
    }
    for (accountName in preferredAccountNames) {
        val hit = candidates.firstOrNull { accountNameOf(it) == accountName && !isExpired(it) }
        if (hit != null) return hit
    }
    for (accountName in preferredAccountNames) {
        val hit = candidates.firstOrNull { accountNameOf(it) == accountName }
        if (hit != null) return hit
    }
    return null
}

internal const val RESULT_AURORA_ANON = "<AURORA_ANON>"

internal data class PlayIntegrityAccountResolution(
    val accountName: String,
    val authToken: String,
    val licensed: Boolean,
)

internal enum class AnonymousLicenseCheckOutcome {
    LICENSED,
    UNLICENSED,
    AUTH_EXPIRED,
    ERROR,
}

internal suspend fun resolveAnonymousFallbackLicense(
    packageName: String,
    ensureLicense: Boolean,
    getSession: suspend (forceRefresh: Boolean) -> AuroraAnonymousSession?,
    invalidateSession: suspend (AuroraAnonymousSession) -> Unit,
    isSkipCached: (cacheKey: String) -> Boolean,
    checkLicensed: suspend (authToken: String) -> AnonymousLicenseCheckOutcome,
    acquireFreeLicense: suspend (org.microg.vending.billing.core.AuthData) -> Boolean,
    onLicensed: (cacheKey: String) -> Unit,
    onAcquireFailed: (cacheKey: String) -> Unit,
): PlayIntegrityAccountResolution? {
    var session = getSession(false) ?: return null
    for (attempt in 0..1) {
        val email = session.authData.email
        val accountIdentity = anonymousIntegrityAccountName(email)
        val cacheKey = if (email.isNotBlank()) anonymousLicenseCacheKey(email, packageName) else ""
        // Always perform a live license check for anonymous sessions so tokens that expire early
        // within the local TTL window are immediately detected via 401 and refreshed once.
        when (checkLicensed(session.authData.authToken)) {
            AnonymousLicenseCheckOutcome.LICENSED -> {
                if (cacheKey.isNotEmpty()) onLicensed(cacheKey)
                return PlayIntegrityAccountResolution(
                    accountName = accountIdentity,
                    authToken = session.authData.authToken,
                    licensed = true,
                )
            }
            AnonymousLicenseCheckOutcome.AUTH_EXPIRED -> {
                if (attempt == 0) {
                    invalidateSession(session)
                    session = getSession(true) ?: return null
                    continue
                }
                return null
            }
            AnonymousLicenseCheckOutcome.UNLICENSED -> {
                if (!ensureLicense) return null
                if (cacheKey.isNotEmpty() && isSkipCached(cacheKey)) return null
                if (acquireFreeLicense(session.authData)) {
                    if (cacheKey.isNotEmpty()) onLicensed(cacheKey)
                    return PlayIntegrityAccountResolution(
                        accountName = accountIdentity,
                        authToken = session.authData.authToken,
                        licensed = true,
                    )
                }
                if (cacheKey.isNotEmpty()) onAcquireFailed(cacheKey)
                return null
            }
            AnonymousLicenseCheckOutcome.ERROR -> return null
        }
    }
    return null
}

internal suspend fun resolvePlayIntegrityAccount(
    accountNames: List<String>,
    cachedLicensedAccounts: Set<String>,
    ensureLicense: Boolean,
    isSkipCached: (accountName: String) -> Boolean,
    fetchAuthToken: suspend (accountName: String) -> String?,
    checkLicensed: suspend (accountName: String, authToken: String) -> Boolean,
    acquireFreeLicense: suspend (accountName: String) -> Boolean,
    onLicensed: (accountName: String) -> Unit,
    onAcquireFailed: (accountName: String) -> Unit,
    checkExistingLicense: Boolean = ensureLicense,
    fallbackAnonymous: (suspend () -> PlayIntegrityAccountResolution?)? = null,
): PlayIntegrityAccountResolution {
    if (!checkExistingLicense && !ensureLicense) {
        val preserved = LinkedHashSet<String>(accountNames.size)
        for (name in accountNames) {
            if (name.isNotBlank()) preserved.add(name)
        }
        for (accountName in preserved) {
            val authToken = fetchAuthToken(accountName)?.takeIf { it.isNotEmpty() } ?: continue
            return PlayIntegrityAccountResolution(
                accountName = accountName,
                authToken = authToken,
                licensed = accountName in cachedLicensedAccounts,
            )
        }
        return PlayIntegrityAccountResolution(RESULT_UN_AUTH, "", licensed = false)
    }

    val ordered = orderPlayIntegrityAccountNames(accountNames, cachedLicensedAccounts)
    val authenticated = mutableListOf<Pair<String, String>>()

    // Pass 1: prefer cached or live-verified entitlements across all eligible accounts
    // before attempting any free-app purchase. Purchase backoff never suppresses entitlement checks.
    for (accountName in ordered) {
        val authToken = fetchAuthToken(accountName)?.takeIf { it.isNotEmpty() } ?: continue
        authenticated += accountName to authToken
        if (accountName in cachedLicensedAccounts) {
            return PlayIntegrityAccountResolution(accountName, authToken, licensed = true)
        }
        if (checkLicensed(accountName, authToken)) {
            onLicensed(accountName)
            return PlayIntegrityAccountResolution(accountName, authToken, licensed = true)
        }
    }

    // Pass 2: if auto-purchase is enabled and no account is licensed yet, try acquiring a free license
    // on accounts not currently in purchase backoff.
    if (ensureLicense) {
        for ((accountName, authToken) in authenticated) {
            if (isSkipCached(accountName)) {
                continue
            }
            if (acquireFreeLicense(accountName)) {
                onLicensed(accountName)
                return PlayIntegrityAccountResolution(accountName, authToken, licensed = true)
            }
            onAcquireFailed(accountName)
        }
    }

    // Pass 3 (last resort): when licensing is enabled and zero user accounts exist or every user account
    // failed to produce a Play license (e.g., Play-blocked Workspace), try an anonymous Play session.
    val anonymousResolution = fallbackAnonymous?.invoke()
    if (anonymousResolution != null && anonymousResolution.authToken.isNotEmpty() && anonymousResolution.licensed) {
        return anonymousResolution
    }

    val fallback = authenticated.firstOrNull()
    return if (fallback != null) {
        PlayIntegrityAccountResolution(fallback.first, fallback.second, licensed = false)
    } else {
        PlayIntegrityAccountResolution(RESULT_UN_AUTH, "", licensed = false)
    }
}
