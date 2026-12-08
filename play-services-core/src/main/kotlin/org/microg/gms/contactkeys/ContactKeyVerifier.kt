/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.contactkeys

import android.util.Log
import com.google.android.gms.contactkeys.E2eeAccountContactKeyParcelable
import com.google.android.gms.contactkeys.E2eeContactKeyParcelable.VERIFICATION_STATE_VERIFICATION_FAILED
import com.google.android.gms.contactkeys.E2eeContactKeyParcelable.VERIFICATION_STATE_VERIFIED

private const val TAG = "GmsContactKeys"

/** Whose keys a scan may verify: the contact or account the screen was opened for, or one found from the scan. */
internal sealed class VerificationTarget {
    data class Contact(val lookupKey: String) : VerificationTarget()
    data class Account(val packageName: String, val accountId: String) : VerificationTarget()
    object Unknown : VerificationTarget() {
        override fun toString() = "Unknown"
    }

    companion object {
        fun of(lookupKey: String?, packageName: String?, accountId: String?): VerificationTarget = when {
            !lookupKey.isNullOrEmpty() -> Contact(lookupKey)
            !packageName.isNullOrEmpty() && !accountId.isNullOrEmpty() -> Account(packageName, accountId)
            else -> Unknown
        }
    }
}

/** What a scan did to the stored keys of one account. */
internal data class AccountVerification(val ownerPackageName: String, val accountId: String, val verified: Int, val failed: Int)

/** What a scan did; [ignored] counts scanned keys of accounts outside the target. */
internal class VerificationResult(val target: VerificationTarget?, val accounts: List<AccountVerification>, val ignored: Int) {
    val verified: Int get() = accounts.sumOf { it.verified }
    val failed: Int get() = accounts.sumOf { it.failed }

    val outcome: Outcome
        get() = when {
            verified > 0 && failed == 0 -> Outcome.VERIFIED
            verified > 0 -> Outcome.PARTIAL
            failed > 0 -> Outcome.FAILED
            else -> Outcome.NO_MATCHING_KEYS
        }

    enum class Outcome { VERIFIED, PARTIAL, FAILED, NO_MATCHING_KEYS }
}

/** One comparison code: the owner's own keys of [ownAccountId] against the contact's keys of [accountId]. */
internal class KeyComparison(
    val ownerPackageName: String,
    val ownAccountId: String?,
    val accountId: String,
    val code: String?,
    val contactKeys: List<E2eeAccountContactKeyParcelable>,
)

/**
 * Sets local verification states from what the user scanned or compared, as Android Key Verifier does: every stored
 * key of a scanned account becomes VERIFIED when the scan lists its device and key, and VERIFICATION_FAILED when it
 * does not. Only accounts of the target count; remote states and self keys stay as they are.
 *
 * Only microG's own screens call this, after the user scanned a code or confirmed a comparison.
 */
internal class ContactKeyVerifier(private val store: ContactKeyStore, private val listeners: AccountKeyListeners) {

    fun verify(scans: List<ScannedAccount>, target: VerificationTarget, failUnlisted: Boolean = true): VerificationResult {
        val merged = ScannedAccount.merge(scans)
        val resolved = if (target == VerificationTarget.Unknown) guess(merged) else target
        val candidates = resolved?.let(::keysOf).orEmpty().groupBy { Digest.of(it.ownerPackageName) to Digest.of(it.accountId) }
        var ignored = 0
        val accounts = mutableListOf<AccountVerification>()
        val changed = linkedMapOf<String, MutableSet<String>>()
        for (scan in merged) {
            val stored = candidates[scan.packageName to scan.accountId]
            if (stored == null) {
                ignored += scan.keys.size
                continue
            }
            var verified = 0
            var failed = 0
            val verifiedDeviceKeys = linkedMapOf<String, ByteArray>()
            for (key in stored) {
                val listed = ScannedKey(Digest.of(key.deviceId), Digest.of(key.keyValue)) in scan.keys
                if (!listed && !failUnlisted) continue
                val state = if (listed) VERIFICATION_STATE_VERIFIED else VERIFICATION_STATE_VERIFICATION_FAILED
                when (store.setContactKeyLocalStateIfKeyMatches(key.ownerPackageName, key.deviceId, key.accountId, key.keyValue, state)) {
                    ContactKeyStore.LocalStateUpdate.UPDATED -> {
                        if (listed) {
                            verified++
                            verifiedDeviceKeys[key.deviceId] = key.keyValue
                        } else {
                            failed++
                        }
                        changed.getOrPut(key.ownerPackageName) { linkedSetOf() } += key.accountId
                    }
                    ContactKeyStore.LocalStateUpdate.UNCHANGED -> {
                        if (listed) {
                            verified++
                            verifiedDeviceKeys[key.deviceId] = key.keyValue
                        } else {
                            failed++
                        }
                    }
                    ContactKeyStore.LocalStateUpdate.KEY_MISMATCH -> {
                        // The stored key rotated or was removed between snapshot and write; never treat it as verified.
                        failed++
                    }
                }
            }
            if (verified > 0 || failed > 0) {
                val owner = stored.first().ownerPackageName
                val accountId = stored.first().accountId
                if (failUnlisted) {
                    store.recordVerification(owner, accountId, verifiedDeviceKeys)
                }
                accounts += AccountVerification(owner, accountId, verified, failed)
            }
        }
        changed.forEach { (owner, accountIds) -> listeners.onChanged(owner, accountIds) }
        Log.d(TAG, "Scan of ${merged.size} accounts for ${resolved?.javaClass?.simpleName}: ${accounts.sumOf { it.verified }} verified, ${accounts.sumOf { it.failed }} failed, $ignored ignored")
        return VerificationResult(resolved, accounts, ignored)
    }

    /** The comparison codes for [target], one per own account of each app the contact has keys in. */
    fun comparisons(target: VerificationTarget): List<KeyComparison> {
        if (target == VerificationTarget.Unknown) return emptyList()
        return keysOf(target).groupBy { it.ownerPackageName to it.accountId }.flatMap { (ids, contactKeys) ->
            val (owner, accountId) = ids
            val self = store.selfKeys(owner)
            if (self.isEmpty()) return@flatMap listOf(KeyComparison(owner, null, accountId, null, contactKeys))
            self.groupBy { it.accountId }.map { (ownAccountId, ownKeys) ->
                val selected = ContactKeyNumbers.selectSelfKeys(owner, ownKeys, contactKeys)
                KeyComparison(owner, ownAccountId, accountId, ContactKeyNumbers.compute(selected.map(::ComparedKey), contactKeys.map(::ComparedKey)), contactKeys)
            }
        }
    }

    /** The user confirmed that the comparison code matched: the keys it was computed from become VERIFIED. */
    fun markVerified(comparison: KeyComparison): VerificationResult {
        val scan = ScannedAccount(
            Digest.of(comparison.ownerPackageName), Digest.of(comparison.accountId),
            comparison.contactKeys.mapTo(LinkedHashSet()) { ScannedKey(Digest.of(it.deviceId), Digest.of(it.keyValue)) },
        )
        return verify(listOf(scan), VerificationTarget.Account(comparison.ownerPackageName, comparison.accountId))
    }

    /** Stored keys of the target's accounts, of every device and whichever contacts they are attached to. */
    private fun keysOf(target: VerificationTarget): List<E2eeAccountContactKeyParcelable> = when (target) {
        is VerificationTarget.Contact -> store.contactKeys(null, target.lookupKey)
            .map { it.ownerPackageName to it.accountId }.distinct()
            .flatMap { (owner, accountId) -> store.accountKeys(owner, listOf(accountId)) }
        is VerificationTarget.Account -> store.accountKeys(target.packageName, listOf(target.accountId))
        VerificationTarget.Unknown -> emptyList()
    }

    /**
     * A scan from a screen opened for nobody in particular: the contact every matching account is attached to, else
     * the one matching account. Several unrelated accounts verify nothing.
     */
    private fun guess(scans: List<ScannedAccount>): VerificationTarget? {
        val stored = store.accountKeys(null).groupBy { Digest.of(it.ownerPackageName) to Digest.of(it.accountId) }
        val matching = scans.mapNotNull { stored[it.packageName to it.accountId] }
        if (matching.isEmpty()) return null
        val contacts = matching.map { keys -> keys.flatMapTo(HashSet()) { key -> key.contactInfos.map { it.lookupKey } } }
            .reduce { common, next -> common.apply { retainAll(next) } }
        contacts.minOrNull()?.let { return VerificationTarget.Contact(it) }
        val accounts = matching.map { it.first().ownerPackageName to it.first().accountId }.distinct()
        return accounts.singleOrNull()?.let { VerificationTarget.Account(it.first, it.second) }
    }
}
