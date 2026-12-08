/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.passwords

import org.junit.Assert.*
import org.junit.Test

/** Host regression tests for O(1) snapshot matching, target-first gating, and budget behavior (CYC-4290). */
class AffiliationMatchEngineTest {
    private val app = AffiliationFacet.parse("android://AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8@com.example.fixture")

    private class CountingVaultStore(initial: VaultState = VaultState()) : VaultStore {
        private var encoded = initial.encode()
        var reads = 0
        var locks = 0
        var loads = 0
        var saves = 0

        override fun readSnapshot(): VaultSnapshot {
            reads++
            return VaultSnapshot(VaultState.decode(encoded))
        }

        override fun <T> locked(action: (VaultSession) -> T): T {
            locks++
            return action(object : VaultSession {
                override fun load(): VaultState {
                    loads++
                    return VaultState.decode(encoded)
                }

                override fun save(state: VaultState) {
                    saves++
                    encoded = state.encode()
                }
            })
        }
    }

    private class FakeVerifier(
        var installed: Boolean = true,
        private val declared: Set<AffiliationFacet> = emptySet(),
        private val onVerify: (AffiliationFacet, AffiliationFacet, NetworkBudget) -> Boolean = { _, _, _ -> false }
    ) : DirectAssetLinkVerifier {
        var installChecks = 0
        var declareChecks = 0
        var verifyCalls = 0

        override fun isInstalled(app: AffiliationFacet): Boolean {
            installChecks++
            return installed
        }

        override fun declaresSite(app: AffiliationFacet, site: AffiliationFacet, budget: NetworkBudget): Boolean {
            declareChecks++
            return site in declared
        }

        override fun verifyWebsite(site: AffiliationFacet, app: AffiliationFacet, budget: NetworkBudget): Boolean {
            verifyCalls++
            return onVerify(site, app, budget)
        }
    }

    @Test fun matchingUnrelatedAppAgainstLargeVaultDoesAtMostOneReadAndZeroWrites() {
        val store = CountingVaultStore()
        val verifier = FakeVerifier(installed = true, declared = emptySet())
        val matcher = AffiliationMatchEngine(store, verifier, enabled = { true }, useGoogleCache = true)

        for (i in 1..250) {
            assertFalse(matcher.canFillRealm("https://site-$i.example.invalid/", app.id + "/"))
        }

        assertEquals(1, store.reads)
        assertEquals(0, store.locks)
        assertEquals(0, store.loads)
        assertEquals(0, store.saves)
        assertEquals(1, verifier.installChecks)
        assertEquals(0, verifier.verifyCalls)
    }

    @Test fun preSuppliedSnapshotAvoidsExtraReadsAndOnlyVerifiesDeclaredSitesOnce() {
        val declaredSite = AffiliationFacet.parse("https://target.example.invalid")
        val store = CountingVaultStore()
        val verifier = FakeVerifier(installed = true, declared = setOf(declaredSite)) { site, _, _ ->
            site == declaredSite
        }
        var now = 10_000L
        val snapshot = store.readSnapshot()
        assertEquals(1, store.reads)

        val matcher = AffiliationMatchEngine(store, verifier, enabled = { true }, useGoogleCache = true,
            initialSnapshot = snapshot, now = { now })

        for (i in 1..250) {
            val realm = if (i == 120) declaredSite.id + "/" else "https://unrelated-$i.example.invalid/"
            assertEquals(i == 120, matcher.canFillRealm(realm, app.id + "/"))
        }
        // Matching the declared site again in the same lookup hits the refreshed in-memory proof cache.
        assertTrue(matcher.canFillRealm(declaredSite.id + "/", app.id + "/"))

        assertEquals(1, store.reads) // Zero additional reads beyond the initial snapshot.
        assertEquals(1, store.locks) // Only the single declared site acquired the write lock.
        assertEquals(1, verifier.verifyCalls)
        assertEquals(2, store.saves) // Negative fence + positive proof for the single declared site.
        assertEquals(2, verifier.installChecks) // Initial memoized check + live post-network recheck.

        // A subsequent lookup reuses the persisted positive proof from snapshot with zero locks/writes/network.
        val nextSnapshot = store.readSnapshot()
        val nextVerifier = FakeVerifier(installed = true, declared = emptySet()) { _, _, _ ->
            error("Fresh proof must not trigger website verification")
        }
        val nextMatcher = AffiliationMatchEngine(store, nextVerifier, enabled = { true }, useGoogleCache = true,
            initialSnapshot = nextSnapshot, now = { now + 5_000L })
        assertTrue(nextMatcher.canFillRealm(declaredSite.id + "/", app.id + "/"))
        assertEquals(1, store.locks)
        assertEquals(2, store.saves)
        assertEquals(0, nextVerifier.declareChecks)
    }

    @Test fun budgetExhaustionSkipsDirectProofPersistenceInsteadOfWritingFalseDenials() {
        val siteA = AffiliationFacet.parse("https://a.example.invalid")
        val siteB = AffiliationFacet.parse("https://b.example.invalid")
        val store = CountingVaultStore()
        var monotonic = 1_000L
        var wall = 50_000L
        val budget = NetworkBudget(durationMillis = 3_500L, elapsedRealtime = { monotonic })

        val verifier = FakeVerifier(installed = true, declared = setOf(siteA, siteB)) { site, _, b ->
            assertTrue(b.startIfNeeded() > 0L)
            if (site == siteA) {
                monotonic += 4_000L // Site A consumes the entire 3.5s budget and fails.
                false
            } else {
                error("Site B must not be verified after budget exhaustion")
            }
        }
        val matcher = AffiliationMatchEngine(store, verifier, enabled = { true }, useGoogleCache = false,
            budget = budget, now = { wall })

        // Local work before the first network call must not start or drain the budget.
        monotonic += 10_000L
        assertEquals(3_500L, budget.remainingMillis())

        assertFalse(matcher.canFillRealm(siteA.id + "/", app.id + "/"))
        assertEquals(0L, budget.remainingMillis())
        val locksAfterA = store.locks
        val savesAfterA = store.saves

        // Site B is declared by the app, but budget is spent: return false with ZERO locks and ZERO writes.
        assertFalse(matcher.canFillRealm(siteB.id + "/", app.id + "/"))
        assertEquals(locksAfterA, store.locks)
        assertEquals(savesAfterA, store.saves)

        // Next lookup with a fresh budget must still be able to verify and allow Site B (no poisoned negative proof!).
        val freshBudget = NetworkBudget(durationMillis = 3_500L, elapsedRealtime = { monotonic })
        val freshVerifier = FakeVerifier(installed = true, declared = setOf(siteA, siteB)) { site, _, _ ->
            site == siteB
        }
        val freshMatcher = AffiliationMatchEngine(store, freshVerifier, enabled = { true }, useGoogleCache = false,
            budget = freshBudget, now = { wall + 1_000L })
        assertTrue(freshMatcher.canFillRealm(siteB.id + "/", app.id + "/"))
        assertEquals(1, freshVerifier.verifyCalls)
    }

    @Test fun browserTargetDecodesGoogleSharingCacheOnceAcrossAllHttpsEntries() {
        val requested = AffiliationFacet.parse("https://login.example.invalid")
        val shared = AffiliationFacet.parse("https://accounts.example.invalid")
        val sharingGroup = Proto.field(1, Proto.field(1, requested.id)) + Proto.field(1, Proto.field(1, shared.id))
        val rawResponse = Proto.field(1, sharingGroup)
        val now = 100_000L
        val state = VaultState().apply {
            val cache = AffiliationSnapshot.create(rawResponse, listOf(requested, shared), now, now + 60_000L)
            affiliationCache = Proto.integer(1, 1) + Proto.field(2, cache.encode()) +
                Proto.integer(3, now) + Proto.integer(4, now + 60_000L) + Proto.integer(5, 0)
        }
        val store = CountingVaultStore(state)
        val verifier = FakeVerifier(installed = true)
        val matcher = AffiliationMatchEngine(store, verifier, enabled = { true }, useGoogleCache = true, now = { now + 1000L })

        assertTrue(matcher.canFillRealm(shared.id + "/", requested.id + "/"))
        for (i in 1..200) {
            assertFalse(matcher.canFillRealm("https://other-$i.example.invalid/", requested.id + "/"))
        }
        assertEquals(1, store.reads)
        assertEquals(0, store.locks)
        assertEquals(0, store.saves)
        assertEquals(0, verifier.installChecks)
        assertEquals(0, verifier.declareChecks)
    }
}
