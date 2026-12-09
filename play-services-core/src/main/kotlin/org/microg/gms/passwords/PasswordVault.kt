/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.passwords

interface PasswordVault {
    val enabled: Boolean
    fun setEnabled(value: Boolean)
    fun refresh(): SyncReceipt
    /** Syncs the account's settings, which need no password keys; a vault whose settings sync with its passwords refreshes both. */
    fun refreshPreferences(): SyncReceipt = refresh()
    fun initializeEmptyVault()
    fun list(ensureInitialSync: Boolean = false): List<PasswordView>
    fun acceptsAutomaticSave(realm: String): Boolean = enabled && list().none { it.data.blocked && it.data.realm == realm }
    fun upsert(chromePassword: ByteArray)
    fun upsertAutomatic(chromePassword: ByteArray)
    fun delete(chromePassword: ByteArray)
    fun setCustomKey(encryption: ByteArray, mac: ByteArray)
    fun unlockPassphrase(password: ByteArray)
    fun getPreference(name: String): String?
    /** The setting as last synced to this device, without contacting the server. */
    fun cachedPreference(name: String): String? = getPreference(name)
    fun setPreference(name: String, value: String)
}

class PasswordSaveBlockedException : Exception("Automatic password saving is disabled for this site")

/** Single lock-free read of decrypted entries plus the underlying [VaultSnapshot] for matching (CYC-4290). */
internal class VaultLookupSnapshot(
    val snapshot: VaultSnapshot?,
    val entries: List<Pair<String, PasswordData>>,
    val ciphertextDigest: ByteArray? = null
) {
    override fun toString() = "VaultLookupSnapshot[redacted]"
}

internal fun PasswordVault.readLookupSnapshot(): VaultLookupSnapshot = when (this) {
    is PasswordRepository -> readLookupSnapshot()
    is DevicePasswordVault -> readLookupSnapshot()
    else -> VaultLookupSnapshot(null, list().map { it.id to it.data })
}

internal fun PasswordVault.ciphertextMatches(digest: ByteArray?): Boolean = when (this) {
    is PasswordRepository -> store.ciphertextMatches(digest)
    is DevicePasswordVault -> store.ciphertextMatches(digest)
    else -> true
}
