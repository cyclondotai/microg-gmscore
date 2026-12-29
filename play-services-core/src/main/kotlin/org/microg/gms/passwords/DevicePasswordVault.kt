/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.passwords

import android.content.Context
import java.security.SecureRandom

/** Chrome's null account denotes a separate, local-only vault; it never selects a Google account. */
class DevicePasswordVault private constructor(internal val store: AndroidVaultStore) : ManagedPasswordVault {
    constructor(context: Context) : this(AndroidVaultStore(context, "local-passwords-v1"))
    internal constructor(context: Context, fixtureIdentity: String) : this(AndroidVaultStore(context, fixtureIdentity))
    override val enabled = true
    override fun setEnabled(value: Boolean) { if (!value) throw UnsupportedOperationException() }
    override fun refresh() = SyncReceipt(list().size, 0, 0, 0)
    override fun initializeEmptyVault() = store.locked { session ->
        val state = session.load()
        initialize(state)
        session.save(state)
    }
    override fun list(ensureInitialSync: Boolean): List<PasswordView> = store.locked { session ->
        val state = session.load()
        val metadata = state.metadata ?: return@locked emptyList()
        val keys = VaultKeys.unlock(metadata, customKey = state.customKey ?: throw VaultLockedException())
        try { state.records.map { raw ->
            val entity = Proto.decode(raw)
            val tag = entity.string(2)
            val data = PasswordResourceCodec.read(raw, keys)
            PasswordView(tag, data, Proto.field(1, data.encode()) +
                (state.chromeLocalData[tag]?.let { Proto.field(3, it) } ?: byteArrayOf()))
        } } finally { keys.destroy() }
    }
    internal fun readLookupSnapshot(): VaultLookupSnapshot {
        val (snapshot, digest) = store.readCheckedSnapshot()
        val metadata = snapshot.metadata ?: return VaultLookupSnapshot(snapshot, emptyList(), digest)
        val keys = VaultKeys.unlock(metadata, customKey = snapshot.customKey ?: throw VaultLockedException())
        try {
            return VaultLookupSnapshot(snapshot, snapshot.records.map { raw ->
                val tag = Proto.decode(raw).string(2)
                tag to PasswordResourceCodec.read(raw, keys)
            }, digest)
        } finally { keys.destroy() }
    }
    internal fun <T> withAgentEntry(id: String, action: (PasswordData) -> T): T = store.locked { session ->
        val state = session.load()
        val metadata = state.metadata ?: throw VaultLockedException()
        val keys = VaultKeys.unlock(metadata, customKey = state.customKey ?: throw VaultLockedException())
        try {
            val raw = state.records.singleOrNull { Proto.decode(it).string(2) == id } ?: throw VaultLockedException()
            action(PasswordResourceCodec.read(raw, keys))
        } finally { keys.destroy() }
    }

    override fun upsert(chromePassword: ByteArray) = upsert(chromePassword, false)
    override fun upsertAutomatic(chromePassword: ByteArray) = upsert(chromePassword, true)

    override fun markFilled(tag: String, expectedUsername: String, expectedPassword: String, nowMillis: Long): Boolean = store.locked { session ->
        val state = session.load()
        val metadata = state.metadata ?: return@locked false
        val customKey = state.customKey ?: return@locked false
        val keys = VaultKeys.unlock(metadata, customKey = customKey)
        try {
            val old = state.records.singleOrNull { Proto.decode(it).string(2) == tag } ?: return@locked false
            val current = PasswordResourceCodec.read(old, keys)
            if (current.blocked || current.username != expectedUsername || current.password != expectedPassword) {
                return@locked false
            }
            val updated = current.withLastFilled(nowMillis)
            if (updated.lastFilledWindowsMicros == current.lastFilledWindowsMicros) {
                return@locked false
            }
            val entity = PasswordResourceCodec.encrypt(updated, keys, old)
            state.records.removeAll { Proto.decode(it).string(2) == tag }
            state.records.add(entity)
            session.save(state)
            true
        } finally {
            keys.destroy()
        }
    }

    /** Transactional agent password save inside `store.locked` (CYC-4329). */
    internal fun saveAgentPassword(
        realm: String,
        username: String,
        password: CharArray,
        nowMillis: Long,
        createIfMissing: Boolean,
        verifyBeforeCommit: () -> Unit,
    ): AgentPasswordSave.VaultSaveOutcome = store.locked { session ->
        val state = session.load()
        if (state.metadata == null && !createIfMissing) {
            return@locked AgentPasswordSave.VaultSaveOutcome(hadMatch = false, updatedCount = 0, created = false)
        }
        initialize(state)
        val keys = VaultKeys.unlock(state.metadata!!, customKey = state.customKey)
        try {
            val decoded = state.records.mapNotNull { raw ->
                runCatching { PasswordResourceCodec.read(raw, keys) }.getOrNull()
            }
            val plan = AgentPasswordSave.planVaultWrites(
                entries = decoded,
                realm = realm,
                username = username,
                secret = String(password),
                nowMillis = nowMillis,
                createIfMissing = createIfMissing,
            )
            if (plan.writes.isNotEmpty()) {
                verifyBeforeCommit()
                for (entry in plan.writes) {
                    val tag = entry.tag()
                    val old = state.records.singleOrNull { Proto.decode(it).string(2) == tag }
                    val merged = old?.let { PasswordResourceCodec.read(it, keys).mergeFrom(entry) } ?: entry
                    val entity = PasswordResourceCodec.encrypt(
                        merged,
                        keys,
                        old ?: (Proto.field(1, "local/$tag") + Proto.field(2, tag)),
                    )
                    state.records.removeAll { Proto.decode(it).string(2) == tag }
                    state.records.add(entity)
                }
                session.save(state)
            }
            AgentPasswordSave.VaultSaveOutcome(
                hadMatch = plan.hadMatch,
                updatedCount = plan.updatedCount,
                created = plan.created,
            )
        } finally {
            keys.destroy()
        }
    }
    private fun upsert(chromePassword: ByteArray, automatic: Boolean) = store.locked { session ->
        val wrapper = Proto.decode(chromePassword)
        val data = PasswordData.decode(wrapper.one(1))
        val tag = data.tag()
        val state = session.load()
        initialize(state)
        val keys = VaultKeys.unlock(state.metadata!!, customKey = state.customKey)
        try {
            if (automatic) for (raw in state.records) {
                val existing = PasswordResourceCodec.read(raw, keys)
                if (existing.blocked && existing.realm == data.realm) throw PasswordSaveBlockedException()
            }
            val old = state.records.singleOrNull { Proto.decode(it).string(2) == tag }
            val merged = old?.let { PasswordResourceCodec.read(it, keys).mergeFrom(data) } ?: data
            val entity = PasswordResourceCodec.encrypt(merged, keys, old ?: (Proto.field(1, "local/$tag") + Proto.field(2, tag)))
            state.records.removeAll { Proto.decode(it).string(2) == tag }; state.records.add(entity)
            wrapper.optional(3)?.let { state.chromeLocalData[tag] = it }
            session.save(state)
        } finally { keys.destroy() }
    }
    override fun delete(chromePassword: ByteArray) = store.locked { session ->
        val tag = PasswordData.decode(Proto.decode(chromePassword).one(1)).tag()
        val state = session.load()
        state.records.removeAll { Proto.decode(it).string(2) == tag }; state.chromeLocalData.remove(tag)
        session.save(state)
    }
    override fun committed(tag: String): ByteArray? = list().singleOrNull { it.id == tag }?.chromeBytes
    override fun pending(tag: String) = false
    override fun insertIfAbsent(chrome: ByteArray) = ownerChange(null, chrome, insert = true)
    override fun editIfUnchanged(original: ByteArray, replacement: ByteArray) = ownerChange(original, replacement)
    override fun deleteIfUnchanged(chrome: ByteArray) = ownerChange(chrome, null)
    private fun ownerChange(original: ByteArray?, replacement: ByteArray?, insert: Boolean = false) = store.locked { session ->
        val before = original?.let { PasswordData.decode(Proto.decode(it).one(1)) }
        val after = replacement?.let { PasswordData.decode(Proto.decode(it).one(1)) }
        val tag = (before ?: after ?: throw ProtocolException()).tag()
        if (before != null && after != null && before.tag() != after.tag()) throw ConflictException()
        val state = session.load(); initialize(state)
        val keys = VaultKeys.unlock(state.metadata!!, customKey = state.customKey)
        try {
            val current = state.records.singleOrNull { Proto.decode(it).string(2) == tag }
            val currentChrome = current?.let { Proto.field(1, PasswordResourceCodec.read(it, keys).encode()) }
            if (insert && currentChrome != null) {
                if (PasswordTransferEngine.samePassword(currentChrome, replacement!!)) return@locked
                throw ConflictException()
            }
            if (!insert && (currentChrome == null || !PasswordTransferEngine.samePassword(currentChrome, original!!))) throw ConflictException()
            state.records.removeAll { Proto.decode(it).string(2) == tag }
            if (after == null) state.chromeLocalData.remove(tag)
            else {
                state.records.add(PasswordResourceCodec.encrypt(after, keys, current ?: (Proto.field(1, "local/$tag") + Proto.field(2, tag))))
                replacement?.let(Proto::decode)?.optional(3)?.let { state.chromeLocalData[tag] = it }
            }
            session.save(state)
        } finally { keys.destroy() }
    }
    override fun setCustomKey(encryption: ByteArray, mac: ByteArray) { throw UnsupportedOperationException() }
    override fun unlockPassphrase(password: ByteArray) { throw UnsupportedOperationException() }
    override fun getPreference(name: String): String? = store.locked { session ->
        session.load().preferences.map(PriorityPreference::decode).singleOrNull { it.name == name }?.value
    }
    override fun setPreference(name: String, value: String) = store.locked { session ->
        val state = session.load()
        val preference = state.preferences.map(PriorityPreference::decode).singleOrNull { it.name == name }
            ?.withValue(value) ?: PriorityPreference.create(name, value)
        state.preferences.removeAll { PriorityPreference.decode(it).name == name }
        state.preferences.add(preference.encode())
        session.save(state)
    }
    private fun initialize(state: VaultState) {
        if (state.metadata != null) return
        val random = SecureRandom()
        val encryption = ByteArray(16).also(random::nextBytes)
        val mac = ByteArray(16).also(random::nextBytes)
        val key = NigoriKey(encryption, mac)
        encryption.fill(0); mac.fill(0)
        try {
            state.customKey = key.export()
            state.metadata = Proto.field(1, "local-device-vault") + Proto.field(3,
                Proto.field(1, key.encrypt(Proto.field(2, key.export()))) + Proto.integer(2, 4))
        } finally { key.destroy() }
    }
}
