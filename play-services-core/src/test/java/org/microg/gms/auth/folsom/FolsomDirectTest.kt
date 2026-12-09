/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.auth.folsom

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.passwords.PasswordSyncDisabledException
import org.microg.gms.passwords.ProtocolException
import org.microg.gms.passwords.VaultLockedException
import org.microg.gms.passwords.VaultNotSyncedException
import org.microg.gms.passwords.VaultResetException
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.security.InvalidKeyException

/** The Folsom operations shared by KeyRetrievalService and the recovery page's bridge. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class FolsomDirectTest {
    private val parent = "users/me/nigori/parent-1"

    @Test fun aVaultWithoutTrustedVaultMetadataAdoptsRecoveredKeysLater() {
        // A new phone whose vault hasn't synced yet, or sync is off: generic Chrome recovery still succeeds.
        for (failure in listOf(VaultNotSyncedException(), PasswordSyncDisabledException(), VaultLockedException()))
            assertNull(failure::class.simpleName, FolsomDirect.passwordVaultParent(null) { throw failure })
    }

    @Test fun aRecoveryOpenedForAKnownVaultRequiresThatVault() {
        assertEquals(parent, FolsomDirect.passwordVaultParent(parent) { parent })
        assertThrows(VaultResetException::class.java) { FolsomDirect.passwordVaultParent(parent) { "users/me/nigori/parent-2" } }
        assertThrows(VaultNotSyncedException::class.java) { FolsomDirect.passwordVaultParent(parent) { throw VaultNotSyncedException() } }
    }

    @Test fun realVaultMismatchesAreNeverReportedAsSuccess() {
        assertThrows(VaultResetException::class.java) { FolsomDirect.passwordVaultParent(null) { throw VaultResetException() } }
        assertThrows(ProtocolException::class.java) { FolsomDirect.passwordVaultParent(null) { throw ProtocolException() } }
        assertEquals(parent, FolsomDirect.passwordVaultParent(null) { parent })
    }

    /** GMS JoinSecurityDomainOperation answers a screen-lock (type 3) member of hw_protected without joining. */
    @Test fun screenLockMemberOfHwProtectedJoinsNothing() {
        val context = RuntimeEnvironment.getApplication()
        val fence = FolsomAccountFence("owner@example.com", "1234") { "1234" }
        // Not a valid SecureBox key, and no account to sign in with: only the no-op returns.
        FolsomDirect.joinSecurityDomain(context, fence, "hw_protected", byteArrayOf(1), 3)
        assertThrows(InvalidKeyException::class.java) { FolsomDirect.joinSecurityDomain(context, fence, "hw_protected", byteArrayOf(1), 6) }
        assertThrows(InvalidKeyException::class.java) { FolsomDirect.joinSecurityDomain(context, fence, "chromesync", byteArrayOf(1), 3) }
        val gone = FolsomAccountFence("owner@example.com", "1234") { null }
        assertThrows(SecurityException::class.java) { FolsomDirect.joinSecurityDomain(context, gone, "hw_protected", byteArrayOf(1), 3) }
    }
}
