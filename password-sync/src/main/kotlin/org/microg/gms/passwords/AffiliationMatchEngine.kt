/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.passwords

/**
 * Lazy monotonic network budget shared across vaults within a single lookup (CYC-4290).
 * Local crypto, SQLite reads, and APK metadata parsing do not start or consume this budget.
 */
class NetworkBudget(
    private val durationMillis: Long = DEFAULT_MILLIS,
    private val elapsedRealtime: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    private var deadline: Long? = null

    fun remainingMillis(): Long {
        val current = deadline ?: return durationMillis
        return (current - elapsedRealtime()).coerceAtLeast(0L)
    }

    fun startIfNeeded(): Long {
        val now = elapsedRealtime()
        val current = deadline ?: (now + durationMillis).also { deadline = it }
        return (current - now).coerceAtLeast(0L)
    }

    companion object {
        const val DEFAULT_MILLIS = 3500L
    }
}

/** Platform bridge for installed-APK certificate and Digital Asset Links verification. */
interface DirectAssetLinkVerifier {
    /** Live installed-package and signing-certificate check. */
    fun isInstalled(app: AffiliationFacet): Boolean

    /**
     * Returns true iff the installed [app]'s signed `asset_statements` explicitly declares [site]
     * for credential delegation. Implementations memoize parsed APK statements per [app].
     */
    fun declaresSite(app: AffiliationFacet, site: AffiliationFacet, budget: NetworkBudget): Boolean

    /** Verifies reciprocal `/.well-known/assetlinks.json` for a ([site], [app]) pair already declared by [app]. */
    fun verifyWebsite(site: AffiliationFacet, app: AffiliationFacet, budget: NetworkBudget): Boolean
}

/**
 * Pure-JVM target-first affiliation matcher backed by a single lock-free vault snapshot (CYC-4290).
 *
 * For an Android app target matched against N saved HTTPS logins:
 * - Reads the vault at most once (or zero times when a [VaultSnapshot] is supplied).
 * - Decodes cached Google sharing metadata and direct proofs at most once.
 * - Checks the installed app's declared `asset_statements` locally before taking the vault lock
 *   or persisting any direct proof, eliminating O(N) decrypts and fsync writes for unrelated sites.
 * - Skips persisting a negative proof when the shared network budget is already exhausted.
 */
class AffiliationMatchEngine(
    private val store: VaultStore?,
    private val verifier: DirectAssetLinkVerifier,
    private val enabled: () -> Boolean,
    private val useGoogleCache: Boolean,
    initialSnapshot: VaultSnapshot? = null,
    private val budget: NetworkBudget = NetworkBudget(),
    private val now: () -> Long = System::currentTimeMillis
) {
    private var snapshotLoaded = initialSnapshot != null
    private var cachedSnapshot: VaultSnapshot? = initialSnapshot
    private val installedCache = HashMap<AffiliationFacet, Boolean>()
    private val googleSharingCache = HashMap<AffiliationFacet, Set<AffiliationFacet>>()
    private var cachedProofs: DirectAffiliationProofs.Snapshot? = null

    private fun snapshot(): VaultSnapshot? {
        if (!snapshotLoaded) {
            cachedSnapshot = store?.readSnapshot()
            snapshotLoaded = true
        }
        return cachedSnapshot
    }

    private fun isInstalledMemoized(app: AffiliationFacet): Boolean =
        installedCache.getOrPut(app) { verifier.isInstalled(app) }

    private fun googleSharingFacets(requested: AffiliationFacet): Set<AffiliationFacet> =
        googleSharingCache.getOrPut(requested) {
            val raw = snapshot()?.affiliationCache
            AffiliationRefresh.cached(raw, listOf(requested), now)?.credentialSharingFacets(requested) ?: emptySet()
        }

    private fun proofSnapshot(): DirectAffiliationProofs.Snapshot =
        cachedProofs ?: DirectAffiliationProofs.decode(snapshot()?.directAffiliationProofs).also { cachedProofs = it }

    fun canFillRealm(storedRealm: String, requestedRealm: String): Boolean {
        if (!enabled()) return false
        val stored = runCatching { AffiliationFacet.parse(storedRealm) }.getOrNull() ?: return false
        val requested = runCatching { AffiliationFacet.parse(requestedRealm) }.getOrNull() ?: return false
        if (stored == requested) return true
        if (stored.kind == AffiliationFacet.Kind.HTTP || requested.kind == AffiliationFacet.Kind.HTTP) return false
        val app = when {
            stored.kind == AffiliationFacet.Kind.ANDROID && requested.kind == AffiliationFacet.Kind.HTTPS -> stored
            requested.kind == AffiliationFacet.Kind.ANDROID && stored.kind == AffiliationFacet.Kind.HTTPS -> requested
            else -> null
        }
        if (app != null && !isInstalledMemoized(app)) return false
        if (useGoogleCache && stored in googleSharingFacets(requested)) return true
        val site = if (stored.kind == AffiliationFacet.Kind.HTTPS) stored else requested
        if (app == null || site.kind != AffiliationFacet.Kind.HTTPS) return false
        val accountStore = store ?: return false

        // 1. Check fresh cached direct proof in memory before touching APK statements or locks.
        val cached = proofSnapshot().allowed(site, app, now())
        if (cached != null) return enabled() && cached

        // 2. Local-first gate: if the installed app does not declare this site, never lock, write, or fetch.
        if (!verifier.declaresSite(app, site, budget)) return false

        // 3. Do not persist a 10-minute negative proof when the shared network budget is already spent.
        if (budget.remainingMillis() <= 0L) return false

        return accountStore.locked { session ->
            if (!enabled()) return@locked false
            val state = session.load()
            val fresh = DirectAffiliationProofs.decode(state.directAffiliationProofs)
            cachedProofs = fresh
            fresh.allowed(site, app, now())?.let { return@locked enabled() && it && verifier.isInstalled(app) }
            if (budget.remainingMillis() <= 0L) return@locked false
            val cache = DirectAffiliationProofs(object : AffiliationCacheStore {
                override fun read() = state.directAffiliationProofs
                override fun write(value: ByteArray) {
                    if (!enabled()) throw VaultLockedException()
                    state.directAffiliationProofs = value
                    session.save(state)
                }
            }, now)
            val allowed = cache.allows(site, app) { verifier.verifyWebsite(site, app, budget) }
            cachedProofs = DirectAffiliationProofs.decode(state.directAffiliationProofs)
            session.load() // Account identity must still be current after a direct proof request.
            enabled() && allowed && verifier.isInstalled(app)
        }
    }
}
