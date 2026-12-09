/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.passwords

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-JVM tests for programmatic password save destination priority, multi-vault updates, and blocked-tag unblocking (CYC-4329). */
class AgentPasswordSaveTest {
    private val appRealm = "android://abc123def456@com.dukeenergy.customerapp/"
    private val webRealm = "https://login.duke-energy.com/"

    private class FakeVault(
        val accountName: String?,
        initial: List<PasswordData> = emptyList(),
        var failWith: (() -> Exception)? = null,
    ) {
        val entries = initial.toMutableList()
        var commitCount = 0

        fun target(realm: String, username: String, password: CharArray, nowMillis: Long = 2_000L): AgentPasswordSave.VaultTarget =
            AgentPasswordSave.VaultTarget(accountName) { createIfMissing ->
                val plan = AgentPasswordSave.planVaultWrites(
                    entries = entries.toList(),
                    realm = realm,
                    username = username,
                    secret = String(password),
                    nowMillis = nowMillis,
                    createIfMissing = createIfMissing,
                )
                if (plan.writes.isNotEmpty()) {
                    failWith?.invoke()?.let { throw it }
                    for (entry in plan.writes) {
                        val tag = entry.tag()
                        val old = entries.singleOrNull { it.tag() == tag }
                        val merged = old?.mergeFrom(entry) ?: entry
                        entries.removeAll { it.tag() == tag }
                        entries.add(merged)
                    }
                    commitCount++
                }
                AgentPasswordSave.VaultSaveOutcome(
                    hadMatch = plan.hadMatch,
                    updatedCount = plan.updatedCount,
                    created = plan.created,
                )
            }
    }

    @Test fun updatesMatchingEntriesAcrossSyncedAndDeviceVaults() {
        val synced = FakeVault(
            "owner@gmail.com",
            listOf(
                PasswordData.create(webRealm, "https://login.duke-energy.com/login", "alice@example.com", "old-1", 1_000L),
                PasswordData.create(webRealm, "https://login.duke-energy.com/signin", "alice@example.com", "old-2", 1_000L),
            ),
        )
        val device = FakeVault(
            null,
            listOf(PasswordData.create(webRealm, webRealm, "alice@example.com", "stale-local", 1_000L)),
        )
        val pw = "new-pw-42".toCharArray()
        val result = AgentPasswordSave.save(
            realm = webRealm,
            username = "alice@example.com",
            password = pw,
            preferredAccount = null,
            syncedVaults = listOf(synced.target(webRealm, "alice@example.com", pw)),
            deviceVault = device.target(webRealm, "alice@example.com", pw),
        )
        assertEquals("google", result.destination)
        assertEquals("owner@gmail.com", result.account)
        assertTrue(result.updatedExisting)
        assertEquals(3, result.updatedCount)
        assertTrue("all synced copies updated", synced.entries.all { it.password == "new-pw-42" })
        assertTrue("stale device copy also updated", device.entries.all { it.password == "new-pw-42" })
    }

    @Test fun creatingInSyncedVaultAlsoUpdatesStaleDeviceVaultCopy() {
        val synced = FakeVault("owner@gmail.com")
        val device = FakeVault(
            null,
            listOf(PasswordData.create(appRealm, appRealm, "bob@example.com", "stale-device-pw", 1_000L)),
        )
        val pw = "fresh-pw".toCharArray()
        val result = AgentPasswordSave.save(
            realm = appRealm,
            username = "bob@example.com",
            password = pw,
            preferredAccount = "OWNER@GMAIL.COM", // case-insensitive preferred match
            syncedVaults = listOf(synced.target(appRealm, "bob@example.com", pw)),
            deviceVault = device.target(appRealm, "bob@example.com", pw),
        )
        assertEquals("google", result.destination)
        assertEquals("owner@gmail.com", result.account)
        assertTrue(result.updatedExisting)
        assertEquals("fresh-pw", synced.entries.single().password)
        assertEquals("fresh-pw", device.entries.single().password)
    }

    @Test fun failureUpdatingVaultThatHoldsMatchDoesNotDuplicateIntoAnotherVault() {
        val primary = FakeVault(
            "primary@gmail.com",
            listOf(PasswordData.create(appRealm, appRealm, "alice", "old", 1_000L)),
            failWith = { PendingMutationException() },
        )
        val secondary = FakeVault("secondary@gmail.com")
        val device = FakeVault(null)
        val pw = "new-secret".toCharArray()
        assertThrows(PendingMutationException::class.java) {
            AgentPasswordSave.save(
                realm = appRealm,
                username = "alice",
                password = pw,
                preferredAccount = null,
                syncedVaults = listOf(
                    primary.target(appRealm, "alice", pw),
                    secondary.target(appRealm, "alice", pw),
                ),
                deviceVault = device.target(appRealm, "alice", pw),
            )
        }
        assertTrue("no duplicate created in secondary vault", secondary.entries.isEmpty())
        assertTrue("no duplicate created in device vault", device.entries.isEmpty())
    }

    @Test fun unblocksNeverSaveEntryWhenOwnerExplicitlySavesEmptyUsernameLogin() {
        val blocked = PasswordData.blockedSite("https://login.duke-energy.com", 1_000L)
        assertTrue(blocked.blocked)
        val device = FakeVault(null, listOf(blocked))
        val pw = "pin-only-9999".toCharArray()
        val result = AgentPasswordSave.save(
            realm = webRealm,
            username = "",
            password = pw,
            preferredAccount = null,
            syncedVaults = emptyList(),
            deviceVault = device.target(webRealm, "", pw),
        )
        assertEquals("device", result.destination)
        assertNull(result.account)
        val stored = device.entries.single()
        assertFalse("explicit owner save unblocks colliding Never-save tag", stored.blocked)
        assertEquals("pin-only-9999", stored.password)
    }

    @Test fun skipsNoOpWriteWhenPasswordIsUnchanged() {
        val synced = FakeVault(
            "owner@gmail.com",
            listOf(PasswordData.create(appRealm, appRealm, "alice", "same-pw", 1_000L)),
        )
        val device = FakeVault(null)
        val pw = "same-pw".toCharArray()
        val result = AgentPasswordSave.save(
            realm = appRealm,
            username = "alice",
            password = pw,
            preferredAccount = null,
            syncedVaults = listOf(synced.target(appRealm, "alice", pw)),
            deviceVault = device.target(appRealm, "alice", pw),
        )
        assertEquals("google", result.destination)
        assertTrue(result.updatedExisting)
        assertEquals(0, synced.commitCount)
        assertEquals(0, device.commitCount)
    }

    @Test fun prefersCaseInsensitiveRequestedAccountAndFallsBackToDeviceWhenNoneSynced() {
        val first = FakeVault("first@gmail.com")
        val second = FakeVault("Work@Company.com")
        val device = FakeVault(null)
        val pw = "secret".toCharArray()
        val chosen = AgentPasswordSave.save(
            realm = appRealm,
            username = "u",
            password = pw,
            preferredAccount = "work@company.com",
            syncedVaults = listOf(first.target(appRealm, "u", pw), second.target(appRealm, "u", pw)),
            deviceVault = device.target(appRealm, "u", pw),
        )
        assertEquals("google", chosen.destination)
        assertEquals("Work@Company.com", chosen.account)
        assertFalse(chosen.updatedExisting)
        assertTrue(first.entries.isEmpty())
        assertEquals("secret", second.entries.single().password)

        val localOnly = FakeVault(null)
        val devResult = AgentPasswordSave.save(
            realm = appRealm,
            username = "u",
            password = pw,
            preferredAccount = null,
            syncedVaults = emptyList(),
            deviceVault = localOnly.target(appRealm, "u", pw),
        )
        assertEquals("device", devResult.destination)
        assertNull(devResult.account)
        assertEquals("secret", localOnly.entries.single().password)
    }

    @Test fun rejectsInvalidInputs() {
        val device = FakeVault(null)
        val okPw = "pw".toCharArray()
        assertThrows(SecurityException::class.java) {
            AgentPasswordSave.save("", "u", okPw, null, emptyList(), device.target("", "u", okPw))
        }
        val emptyPw = CharArray(0)
        assertThrows(SecurityException::class.java) {
            AgentPasswordSave.save(appRealm, "u", emptyPw, null, emptyList(), device.target(appRealm, "u", emptyPw))
        }
    }

    @Test fun propagatesDeviceVaultSyncFailureAfterGoogleSave() {
        val synced = FakeVault(
            "owner@gmail.com",
            listOf(PasswordData.create(appRealm, appRealm, "alice", "old-pw", 1_000L)),
        )
        val brokenDevice = AgentPasswordSave.VaultTarget(null) { throw IllegalStateException("device vault locked") }
        val pw = "new-pw".toCharArray()
        assertThrows(IllegalStateException::class.java) {
            AgentPasswordSave.save(
                realm = appRealm,
                username = "alice",
                password = pw,
                preferredAccount = null,
                syncedVaults = listOf(synced.target(appRealm, "alice", pw)),
                deviceVault = brokenDevice,
            )
        }

        val freshSynced = FakeVault("owner@gmail.com")
        assertThrows(IllegalStateException::class.java) {
            AgentPasswordSave.save(
                realm = appRealm,
                username = "bob",
                password = pw,
                preferredAccount = null,
                syncedVaults = listOf(freshSynced.target(appRealm, "bob", pw)),
                deviceVault = brokenDevice,
            )
        }
    }

    @Test fun deviceOnlyEnforcesDeviceVaultEvenWhenSyncedAccountsAreUnlocked() {
        val synced = FakeVault("owner@gmail.com")
        val device = FakeVault(null)
        val pw = "local-only-pw".toCharArray()
        val result = AgentPasswordSave.save(
            realm = appRealm,
            username = "alice",
            password = pw,
            preferredAccount = "owner@gmail.com",
            syncedVaults = listOf(synced.target(appRealm, "alice", pw)),
            deviceVault = device.target(appRealm, "alice", pw),
            deviceOnly = true,
        )
        assertEquals("device", result.destination)
        assertNull(result.account)
        assertTrue("synced vault must stay untouched when sheet chose device vault", synced.entries.isEmpty())
        assertEquals("local-only-pw", device.entries.single().password)
    }

    @Test fun createPassPropagatesPendingMutationInsteadOfDuplicatingWhileSkippingLockedVault() {
        val locked = AgentPasswordSave.VaultTarget("locked@gmail.com") { throw VaultLockedException() }
        val appearingRace = AgentPasswordSave.VaultTarget("race@gmail.com") { createIfMissing ->
            if (!createIfMissing) {
                AgentPasswordSave.VaultSaveOutcome(hadMatch = false, updatedCount = 0, created = false)
            } else {
                // Entry appeared between lookup pass and create pass with a pending sync mutation.
                throw PendingMutationException()
            }
        }
        val secondary = FakeVault("secondary@gmail.com")
        val device = FakeVault(null)
        val pw = "new-pw".toCharArray()
        assertThrows(PendingMutationException::class.java) {
            AgentPasswordSave.save(
                realm = appRealm,
                username = "alice",
                password = pw,
                preferredAccount = null,
                syncedVaults = listOf(locked, appearingRace, secondary.target(appRealm, "alice", pw)),
                deviceVault = device.target(appRealm, "alice", pw),
            )
        }
        assertTrue("no duplicate created in secondary synced vault", secondary.entries.isEmpty())
        assertTrue("no duplicate created in device vault", device.entries.isEmpty())

        // When a synced vault is simply locked (VaultLockedException), create pass falls through cleanly to secondary.
        val fallback = AgentPasswordSave.save(
            realm = appRealm,
            username = "alice",
            password = pw,
            preferredAccount = null,
            syncedVaults = listOf(locked, secondary.target(appRealm, "alice", pw)),
            deviceVault = device.target(appRealm, "alice", pw),
        )
        assertEquals("google", fallback.destination)
        assertEquals("secondary@gmail.com", fallback.account)
        assertEquals("new-pw", secondary.entries.single().password)
    }
}
