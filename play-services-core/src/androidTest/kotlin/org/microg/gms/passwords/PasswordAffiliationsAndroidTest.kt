/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.passwords

import android.content.pm.PackageManager
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Synthetic cached-evidence boundary checks only; no claim of live DAL or Google server acceptance. */
@RunWith(AndroidJUnit4::class)
class PasswordAffiliationsAndroidTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun fixtureApp(): AffiliationFacet {
        val fixture = InstrumentationRegistry.getInstrumentation().context
        val signer = fixture.packageManager.getPackageInfo(fixture.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            .signingInfo!!.apkContentsSigners.single()
        val hash = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(signer.toByteArray()))
        return AffiliationFacet.parse("android://$hash@${fixture.packageName}")
    }
    private fun seed(vault: DevicePasswordVault, site: AffiliationFacet, app: AffiliationFacet, timestamp: Long) {
        vault.store.locked { session ->
            val state = session.load()
            DirectAffiliationProofs(object : AffiliationCacheStore {
                override fun read() = state.directAffiliationProofs
                override fun write(value: ByteArray) { state.directAffiliationProofs = value; session.save(state) }
            }) { timestamp }.allows(site, app) { true }
        }
    }

    @Test fun encryptedDirectProofReopensForOnlyTheExactInstalledCertificateAndVault() {
        assumeTrue(Build.VERSION.SDK_INT >= 28)
        val identity = "password-affiliation-fixture/" + UUID.randomUUID()
        val otherIdentity = identity + "/other"
        val vault = DevicePasswordVault(context, identity)
        val other = DevicePasswordVault(context, otherIdentity)
        val site = AffiliationFacet.parse("https://" + UUID.randomUUID() + ".invalid")
        val app = fixtureApp()
        val data = PasswordData.create(site.id + "/", site.id + "/login", "synthetic", "fixture-value", 1234)
        try {
            seed(vault, site, app, System.currentTimeMillis())
            val reopened = DevicePasswordVault(context, identity)
            assertTrue(PasswordAffiliationMatcher(context, reopened).canFill(data, app.id + "/"))
            val wrongCert = AffiliationFacet.parse("android://AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=@" + app.id.substringAfter('@'))
            assertFalse(PasswordAffiliationMatcher(context, reopened).canFill(data, wrongCert.id + "/"))
            assertFalse(PasswordAffiliationMatcher(context, other).canFill(data, app.id + "/"))
            for (file in context.noBackupFilesDir.listFiles().orEmpty().filter { it.name.startsWith("password-vaults.db") }) {
                assertFalse("Facet plaintext reached the vault database", file.readBytes().toString(Charsets.ISO_8859_1).contains(site.id))
            }
        } finally { vault.store.clear(); other.store.clear() }
    }

    @Test fun expiredProofCannotResurrectSharingAndGroupingMetadataCannotReplaceProof() {
        assumeTrue(Build.VERSION.SDK_INT >= 28)
        val vault = DevicePasswordVault(context, "password-affiliation-fixture/" + UUID.randomUUID())
        val site = AffiliationFacet.parse("https://example.invalid"); val app = fixtureApp()
        val data = PasswordData.create(site.id + "/", site.id + "/", "synthetic", "fixture-value", 1234)
        try {
            seed(vault, site, app, System.currentTimeMillis() - 2 * DirectAffiliationProofs.POSITIVE_AGE_MILLIS)
            assertFalse(PasswordAffiliationMatcher(context, vault).canFill(data, app.id + "/"))
            vault.store.locked { session ->
                val state = session.load()
                val group = Proto.field(1, Proto.field(1, site.id)) + Proto.field(1, Proto.field(1, app.id))
                state.affiliationCache = AffiliationSnapshot.create(Proto.field(2, group), listOf(site, app),
                    System.currentTimeMillis(), System.currentTimeMillis() + 60_000).encode()
                session.save(state)
            }
            assertFalse(PasswordAffiliationMatcher(context, vault).canFill(data, app.id + "/"))
        } finally { vault.store.clear() }
    }

    @Test fun anAffiliationGrantCannotOverrideBlockedEmptyOrInconsistentStoredPasswords() {
        assumeTrue(Build.VERSION.SDK_INT >= 28)
        val vault = DevicePasswordVault(context, "password-affiliation-fixture/" + UUID.randomUUID())
        val site = AffiliationFacet.parse("https://example.invalid"); val app = fixtureApp()
        try {
            seed(vault, site, app, System.currentTimeMillis())
            val matcher = PasswordAffiliationMatcher(context, vault)
            assertFalse(matcher.canFill(PasswordData.blockedSite(site.id, 1234), app.id + "/"))
            assertFalse(matcher.canFill(PasswordData.create(site.id + "/", site.id + "/", "fixture", "", 1234), app.id + "/"))
            assertFalse(matcher.canFill(PasswordData.create(site.id + "/", "https://other.invalid/", "fixture", "value", 1234), app.id + "/"))
        } finally { vault.store.clear() }
    }

    @Test fun lockFreeReadCompletesWhileWriterHoldsVaultLockAndMatchingLeavesVaultUnmodified() {
        assumeTrue(Build.VERSION.SDK_INT >= 28)
        val identity = "password-affiliation-lockfree/" + UUID.randomUUID()
        val vault = DevicePasswordVault(context, identity)
        val app = fixtureApp()
        try {
            vault.initializeEmptyVault()
            vault.store.registerAccount()
            val seedSite = "https://seed.example.invalid/"
            vault.upsert(Proto.field(1, PasswordData.create(seedSite, seedSite, "u", "p", 1234).encode()))

            // 1. Lock-free read() and registerAccount() must not block behind a writer holding store.locked.
            val lockHeld = CountDownLatch(1)
            val releaseLock = CountDownLatch(1)
            val writerError = AtomicReference<Throwable?>()
            val writer = Thread {
                try {
                    vault.store.locked {
                        lockHeld.countDown()
                        assertTrue(releaseLock.await(5, TimeUnit.SECONDS))
                    }
                } catch (t: Throwable) { writerError.set(t) }
            }
            writer.start()
            try {
                assertTrue(lockHeld.await(5, TimeUnit.SECONDS))
                vault.store.registerAccount()
                val snapshot = vault.readLookupSnapshot()
                assertEquals(1, snapshot.entries.size)
            } finally {
                releaseLock.countDown()
                writer.join(5_000)
            }
            assertNull(writerError.get())

            // 2. Matching 500 unrelated HTTPS logins against fixtureApp (no asset_statements) must perform 0 vault writes.
            val dbBefore = java.io.File(context.noBackupFilesDir, "password-vaults.db").readBytes()
            val lookup = vault.readLookupSnapshot()
            val matcher = PasswordAffiliationMatcher(context, vault, lookup.snapshot)
            for (i in 1..500) {
                val entry = PasswordData.create("https://site-$i.invalid/", "https://site-$i.invalid/login", "u$i", "p$i", 1234)
                assertFalse(matcher.canFill(entry, app.id + "/"))
            }
            val dbAfter = java.io.File(context.noBackupFilesDir, "password-vaults.db").readBytes()
            assertArrayEquals("Unrelated app matching must not rewrite the vault database", dbBefore, dbAfter)
        } finally { vault.store.clear() }
    }
}
