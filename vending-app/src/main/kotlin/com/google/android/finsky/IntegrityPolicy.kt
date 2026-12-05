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

internal fun isCacheEntryFresh(cachedAtMs: Long, nowMs: Long, ttlMs: Long): Boolean =
    cachedAtMs > 0L && nowMs >= cachedAtMs && nowMs - cachedAtMs < ttlMs

internal fun <T> selectIntegrityRequestWrapper(
    candidates: List<T>,
    preferredAccountNames: List<String>,
    accountNameOf: (T) -> String?,
    isExpired: (T) -> Boolean,
): T? {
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

internal data class PlayIntegrityAccountResolution(
    val accountName: String,
    val authToken: String,
    val licensed: Boolean,
)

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
): PlayIntegrityAccountResolution {
    val ordered = orderPlayIntegrityAccountNames(accountNames, cachedLicensedAccounts)
    var fallback: PlayIntegrityAccountResolution? = null

    for (accountName in ordered) {
        val authToken = fetchAuthToken(accountName)?.takeIf { it.isNotEmpty() } ?: continue
        if (fallback == null) {
            fallback = PlayIntegrityAccountResolution(accountName, authToken, licensed = false)
        }
        if (!ensureLicense) {
            return PlayIntegrityAccountResolution(
                accountName = accountName,
                authToken = authToken,
                licensed = accountName in cachedLicensedAccounts,
            )
        }
        if (accountName in cachedLicensedAccounts) {
            return PlayIntegrityAccountResolution(accountName, authToken, licensed = true)
        }
        if (isSkipCached(accountName)) {
            continue
        }
        if (checkLicensed(accountName, authToken)) {
            onLicensed(accountName)
            return PlayIntegrityAccountResolution(accountName, authToken, licensed = true)
        }
        if (acquireFreeLicense(accountName)) {
            onLicensed(accountName)
            return PlayIntegrityAccountResolution(accountName, authToken, licensed = true)
        }
        onAcquireFailed(accountName)
    }

    return fallback ?: PlayIntegrityAccountResolution(RESULT_UN_AUTH, "", licensed = false)
}
