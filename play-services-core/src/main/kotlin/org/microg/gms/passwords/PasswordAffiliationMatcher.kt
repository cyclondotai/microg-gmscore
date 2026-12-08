/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.passwords

import android.content.Context

/** Requested realms must already come from the authenticated caller/target, never from grouping or model text. */
class PasswordAffiliationMatcher internal constructor(
    context: Context,
    private val vault: PasswordVault,
    snapshot: VaultSnapshot?,
    budget: NetworkBudget = NetworkBudget(elapsedRealtime = android.os.SystemClock::elapsedRealtime),
    links: PasswordAssetLinks = PasswordAssetLinks(context.applicationContext)
) {
    constructor(context: Context, vault: PasswordVault) : this(context, vault, null)

    private val engine = AffiliationMatchEngine(
        store = when (vault) {
            is PasswordRepository -> vault.store
            is DevicePasswordVault -> vault.store
            else -> null
        },
        verifier = links,
        enabled = { vault.enabled },
        useGoogleCache = vault is PasswordRepository,
        initialSnapshot = snapshot,
        budget = budget
    )

    fun canFill(data: PasswordData, requestedRealm: String): Boolean = vault.enabled &&
        (PasswordPublicSuffix.canFill(data, requestedRealm) || canShare(data, requestedRealm))

    /** Chrome field3 means verified credential-sharing affiliation, never the separate PSL relation. */
    fun canShare(data: PasswordData, requestedRealm: String): Boolean = vault.enabled && data.canFillRealm(data.realm) &&
        (data.canFillRealm(requestedRealm) || canFillRealm(data.realm, requestedRealm))

    fun canFillRealm(storedRealm: String, requestedRealm: String): Boolean = engine.canFillRealm(storedRealm, requestedRealm)
}
