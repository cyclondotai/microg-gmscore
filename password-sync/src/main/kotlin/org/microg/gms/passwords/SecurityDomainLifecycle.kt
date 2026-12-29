/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.passwords

import java.security.MessageDigest
import java.util.UUID

enum class DomainLifecycleKind { CREATE, ENROLL, ROTATE, RESET, ADD_MEMBER }
enum class DomainLifecyclePhase { PREPARED, LAUNCHED, INDETERMINATE, REFUSED, COMMITTED, CONFLICT }

/** Raw material and zero-epoch proposals are confined to the account's protected recovery store. */
class DomainLifecycleKey(val epoch: Int, material: ByteArray) : AutoCloseable {
    private val raw = material.copyOf()
    init { if (epoch < 0 || raw.size !in 16..4096) throw ProtocolException() }
    val material: ByteArray get() = raw.copyOf()
    fun encode(): ByteArray = (if (epoch == 0) byteArrayOf() else Proto.integer(1, epoch.toLong())) + Proto.field(2, raw)
    fun atEpoch(value: Int) = DomainLifecycleKey(value, raw)
    override fun close() { raw.fill(0) }
    override fun toString() = "DomainLifecycleKey[redacted]"
    companion object {
        fun decode(raw: ByteArray): DomainLifecycleKey {
            val value = Proto.decode(raw); val epoch = value.integer(1) ?: 0
            if (epoch !in 0..Int.MAX_VALUE) throw ProtocolException()
            val material = value.one(2)
            return try { DomainLifecycleKey(epoch.toInt(), material) } finally { material.fill(0) }
        }
    }
}

class DomainLifecycleSnapshot(val domain: ByteArray?, val members: List<ByteArray>, val recipients: List<ByteArray>) {
    fun encode() = (domain?.let { Proto.field(1, it) } ?: byteArrayOf()) +
        members.sortedBy { Proto.decode(it).string(1) }.fold(byteArrayOf()) { out, value -> out + Proto.field(2, value) } +
        recipients.sortedBy { Proto.decode(it).string(1) }.fold(byteArrayOf()) { out, value -> out + Proto.field(3, value) }
    fun digest(): ByteArray = MessageDigest.getInstance("SHA-256").digest(encode())
    override fun toString() = "DomainLifecycleSnapshot[redacted]"
    companion object {
        fun decode(raw: ByteArray): DomainLifecycleSnapshot {
            val p = Proto.decode(raw)
            return DomainLifecycleSnapshot(p.optional(1), p.bytes(2), p.bytes(3))
        }
    }
}

class DomainLifecycleAttempt(val id: String, val accountId: String, val domain: String, val kind: DomainLifecycleKind,
    val baseline: ByteArray, val request: ByteArray, val knownKeys: List<ByteArray>, val proposedKey: ByteArray?,
    val phase: DomainLifecyclePhase, val resultEpoch: Int = 0, val authorityCleared: Boolean = false,
    val baselineDigest: ByteArray? = null) {
    fun phase(value: DomainLifecyclePhase, epoch: Int = resultEpoch) = DomainLifecycleAttempt(id, accountId, domain,
        kind, baseline, request, knownKeys, proposedKey, value, epoch, authorityCleared, baselineDigest)
    fun cleared() = DomainLifecycleAttempt(id, accountId, domain, kind, baseline, request, knownKeys, proposedKey,
        phase, resultEpoch, true, baselineDigest)
    fun confirmedReset() = DomainLifecycleAttempt(id, accountId, domain, kind, byteArrayOf(), request, emptyList(), null,
        DomainLifecyclePhase.COMMITTED, 0, false, MessageDigest.getInstance("SHA-256").digest(baseline))
    fun encode() = Proto.integer(1, 1) + Proto.field(2, id) + Proto.field(3, accountId) + Proto.field(4, domain) +
        Proto.integer(5, kind.ordinal.toLong()) + Proto.field(6, baseline) + Proto.field(7, request) +
        knownKeys.fold(byteArrayOf()) { out, key -> out + Proto.field(8, key) } +
        (proposedKey?.let { Proto.field(9, it) } ?: byteArrayOf()) + Proto.integer(10, phase.ordinal.toLong()) +
        Proto.integer(11, resultEpoch.toLong()) + Proto.integer(12, if (authorityCleared) 1 else 0) +
        (baselineDigest?.let { Proto.field(13, it) } ?: byteArrayOf())
    fun destroy() { knownKeys.forEach { it.fill(0) }; proposedKey?.fill(0) }
    override fun toString() = "DomainLifecycleAttempt[redacted]"
    companion object {
        fun decode(raw: ByteArray): DomainLifecycleAttempt {
            val p = Proto.decode(raw)
            if (p.integer(1) != 1L) throw ProtocolException()
            val kind = p.integer(5)?.takeIf { it in 0 until DomainLifecycleKind.entries.size.toLong() }
                ?.let { DomainLifecycleKind.entries[it.toInt()] } ?: throw ProtocolException()
            val phase = p.integer(10)?.takeIf { it in 0 until DomainLifecyclePhase.entries.size.toLong() }
                ?.let { DomainLifecyclePhase.entries[it.toInt()] } ?: throw ProtocolException()
            val result = p.integer(11) ?: 0
            val keys = p.bytes(8)
            if (p.string(2).length !in 1..128 || p.string(3).length !in 1..256 || keys.size > 100 || result !in 0..Int.MAX_VALUE)
                throw ProtocolException()
            return DomainLifecycleAttempt(p.string(2), p.string(3), DomainLifecycleWire.checkedDomain(p.string(4)), kind,
                p.one(6), p.one(7), keys, p.optional(9), phase, result.toInt(), p.integer(12) == 1L, p.optional(13)).also {
                val field = if (kind == DomainLifecycleKind.RESET) 3 else 6
                if (Proto.decode(it.request).string(field) != it.id) throw ProtocolException()
            }
        }
    }
}

class DomainLifecycleState(val pair: ByteArray? = null, val attempt: DomainLifecycleAttempt? = null,
    val history: List<ByteArray> = emptyList()) {
    fun encode() = Proto.integer(1, 1) + (pair?.let { Proto.field(2, it) } ?: byteArrayOf()) +
        (attempt?.let { Proto.field(3, it.encode()) } ?: byteArrayOf()) +
        history.fold(byteArrayOf()) { out, item -> out + Proto.field(4, item) }
    fun destroy() { pair?.fill(0); attempt?.destroy(); history.forEach { it.fill(0) } }
    override fun toString() = "DomainLifecycleState[redacted]"
    companion object {
        fun decode(raw: ByteArray): DomainLifecycleState {
            if (raw.isEmpty()) return DomainLifecycleState()
            val p = Proto.decode(raw)
            if (p.integer(1) != 1L || p.bytes(4).size > 1000) throw ProtocolException()
            return DomainLifecycleState(p.optional(2)?.also(EnrollmentWire::checkPair),
                p.optional(3)?.let(DomainLifecycleAttempt::decode), p.bytes(4))
        }
    }
}

interface DomainLifecycleCrypto : EnrollmentCrypto {
    fun generateSharedKey(): ByteArray
    /** anwc.A: SecureBox shared-secret mode, new serialized key as AAD, plaintext single zero byte. */
    fun rotationProof(previous: ByteArray, next: ByteArray): ByteArray
}
interface DomainLifecycleRemote {
    /** Complete domain and member snapshots; recipients uses pinned rotation selection2. */
    fun snapshot(domain: String, requestId: String): DomainLifecycleSnapshot
    /** Optional exact-member readback when a multi-epoch reconciliation needs epochs omitted by list views. */
    fun member(name: String, requestId: String): ByteArray? = null
    fun invoke(kind: DomainLifecycleKind, request: ByteArray): ByteArray
}

/** Pinned anwc.J/H/L/P/U and anqx. No recovery-vault/PIN or hardware-attestation proof is synthesized. */
object DomainLifecycleWire {
    fun checkedDomain(domain: String): String {
        if (domain !in setOf("chromesync", "hw_protected")) throw ProtocolException()
        return domain
    }
    fun name(domain: String) = "users/me/securitydomains/${checkedDomain(domain)}"
    fun epoch(snapshot: DomainLifecycleSnapshot, domain: String): Int {
        val raw = snapshot.domain ?: return 0
        val p = Proto.decode(raw); val epoch = p.integer(2) ?: 0
        if (p.string(1) != name(domain) || epoch !in 0..Int.MAX_VALUE) throw ProtocolException()
        return epoch.toInt()
    }
    private fun isCompleteKey(key: Proto): Boolean =
        key.optional(2)?.isNotEmpty() == true && key.optional(3)?.isNotEmpty() == true

    fun validateMemberKeys(memberRaw: ByteArray, domain: String): List<Proto> {
        val domainName = name(domain)
        val p = Proto.decode(memberRaw)
        val public = p.one(2)
        if (public.size != 65 || public[0] != 4.toByte() || p.string(1) != EnrollmentWire.memberName(public)) {
            throw ProtocolException()
        }
        val matches = p.bytes(3).map(Proto::decode).filter { it.string(1) == domainName }
        if (matches.size != 1) throw ProtocolException()
        val membership = matches.single()
        val keys = membership.bytes(3).map(Proto::decode)
        if (keys.size > 100) throw ProtocolException()
        val seenEpochs = HashSet<Long>(keys.size)
        for (key in keys) {
            val epoch = key.integer(1) ?: 0L
            if (epoch !in 0..Int.MAX_VALUE || !seenEpochs.add(epoch)) throw ProtocolException()
        }
        val proofs = membership.bytes(4).map(Proto::decode)
        if (proofs.size > 100) throw ProtocolException()
        val seenProofEpochs = HashSet<Long>(proofs.size)
        for (proof in proofs) {
            val epoch = proof.integer(1) ?: 0L
            if (epoch !in 0..Int.MAX_VALUE || !seenProofEpochs.add(epoch)) throw ProtocolException()
        }
        return keys
    }

    fun memberHasEpochAbove(memberRaw: ByteArray, domain: String, maxEpoch: Long): Boolean {
        val domainName = name(domain)
        val membership = Proto.decode(memberRaw).bytes(3).map(Proto::decode).singleOrNull { it.string(1) == domainName }
            ?: throw ProtocolException()
        validateMemberKeys(memberRaw, domain)
        return membership.bytes(3).any { (Proto.decode(it).integer(1) ?: 0L) > maxEpoch } ||
            membership.bytes(4).any { (Proto.decode(it).integer(1) ?: 0L) > maxEpoch }
    }

    fun hasFutureMemberEpoch(snapshot: DomainLifecycleSnapshot, domain: String): Boolean {
        val snapshotEpoch = epoch(snapshot, domain).toLong()
        return listOf(snapshot.members, snapshot.recipients).any { list ->
            list.any { raw -> memberHasEpochAbove(raw, domain, snapshotEpoch) }
        }
    }

    fun validate(snapshot: DomainLifecycleSnapshot, domain: String) {
        val snapshotEpoch = epoch(snapshot, domain).toLong()
        for (list in listOf(snapshot.members, snapshot.recipients)) {
            if (list.size > 4096 || list.map { Proto.decode(it).string(1) }.toSet().size != list.size) throw ProtocolException()
            list.forEach { raw ->
                validateMemberKeys(raw, domain)
                // A positive domain epoch cannot consistently coexist with member keys or rotation proofs from
                // a newer epoch (while an absent domain during a partial RESET may still observe lingering old members).
                if (snapshotEpoch > 0L && memberHasEpochAbove(raw, domain, snapshotEpoch)) throw ConflictException()
            }
        }
        val byName = snapshot.members.associateBy { Proto.decode(it).string(1) }
        for (raw in snapshot.recipients) {
            val recipient = Proto.decode(raw)
            val memberBytes = byName[recipient.string(1)] ?: throw ConflictException()
            val member = Proto.decode(memberBytes)
            // Recipients may come from a different SecurityDomainMemberView (e.g. view=2 vs view=3 metadata),
            // so compare member identity, public key, and member type when populated rather than raw view bytes.
            if (!MessageDigest.isEqual(member.one(2), recipient.one(2))) throw ConflictException()
            val memberType = member.integer(4)
            val recipientType = recipient.integer(4)
            if (memberType != null && recipientType != null && memberType != recipientType) throw ConflictException()
        }
    }
    fun hasCompleteMemberKeys(memberRaw: ByteArray, domain: String, requiredEpoch: Int): Boolean =
        hasCompleteMemberKeys(memberRaw, domain, if (requiredEpoch > 0) setOf(requiredEpoch) else emptySet())

    fun hasCompleteMemberKeys(memberRaw: ByteArray, domain: String, requiredEpochs: Set<Int>): Boolean {
        val domainName = name(domain)
        val matches = Proto.decode(memberRaw).bytes(3).map(Proto::decode).filter { it.string(1) == domainName }
        if (matches.size > 1) throw ProtocolException()
        if (matches.isEmpty()) return false
        val keys = validateMemberKeys(memberRaw, domain)
        return if (requiredEpochs.isNotEmpty()) {
            requiredEpochs.all { requiredEpoch ->
                val found = keys.singleOrNull { (it.integer(1) ?: 0L) == requiredEpoch.toLong() } ?: return false
                isCompleteKey(found)
            }
        } else {
            keys.isNotEmpty() && keys.all(::isCompleteKey)
        }
    }
    fun mergeMemberKeyView(metadataRaw: ByteArray, keyRaw: ByteArray, domain: String): ByteArray {
        val domainName = name(domain)
        val rawProto = Proto.decode(metadataRaw)
        val keyProto = Proto.decode(keyRaw)
        if (rawProto.string(1) != keyProto.string(1)) throw ConflictException()
        if (!MessageDigest.isEqual(rawProto.one(2), keyProto.one(2))) throw ConflictException()
        val rawType = rawProto.integer(4)
        val keyType = keyProto.integer(4)
        if (rawType != null && keyType != null && rawType != keyType) throw ConflictException()
        val rawMemberships = rawProto.bytes(3)
        val rawMatches = rawMemberships.filter { Proto.decode(it).string(1) == domainName }
        if (rawMatches.size != 1) throw ProtocolException()
        val keyMatches = keyProto.bytes(3).filter { Proto.decode(it).string(1) == domainName }
        if (keyMatches.size > 1) throw ProtocolException()
        val keyMembershipRaw = keyMatches.singleOrNull() ?: throw ConflictException()
        validateMemberKeys(metadataRaw, domain)
        validateMemberKeys(keyRaw, domain)
        val rawMembership = Proto.decode(rawMatches.single())
        val keyMembership = Proto.decode(keyMembershipRaw)
        var mergedMembership = rawMembership
        var keysChanged = false
        val mergedKeysByEpoch = LinkedHashMap<Long, ByteArray>()
        for (rawKey in rawMembership.bytes(3)) {
            val epochKey = Proto.decode(rawKey).integer(1) ?: 0L
            mergedKeysByEpoch[epochKey] = rawKey
        }
        for (incomingKey in keyMembership.bytes(3)) {
            val decoded = Proto.decode(incomingKey)
            val epochKey = decoded.integer(1) ?: 0L
            val existingRaw = mergedKeysByEpoch[epochKey]
            val existing = existingRaw?.let(Proto::decode)
            if (existing == null || ((isCompleteKey(decoded) || !isCompleteKey(existing)) && !incomingKey.contentEquals(existingRaw))) {
                mergedKeysByEpoch[epochKey] = incomingKey
                keysChanged = true
            }
        }
        if (mergedKeysByEpoch.size > 100) throw ProtocolException()
        if (keysChanged) {
            val mergedKeyEntries = mergedKeysByEpoch.entries.sortedBy { it.key }.map { it.value }
            mergedMembership = mergedMembership.replaceRepeated(3, mergedKeyEntries)
        }
        var proofsChanged = false
        val keyProofs = keyMembership.bytes(4)
        if (keyProofs.isNotEmpty()) {
            val mergedProofs = LinkedHashMap<Long, ByteArray>()
            for (proof in rawMembership.bytes(4)) {
                mergedProofs[Proto.decode(proof).integer(1) ?: 0L] = proof
            }
            for (proof in keyProofs) {
                val epochKey = Proto.decode(proof).integer(1) ?: 0L
                val existing = mergedProofs[epochKey]
                if (existing == null || !proof.contentEquals(existing)) {
                    mergedProofs[epochKey] = proof
                    proofsChanged = true
                }
            }
            if (mergedProofs.size > 100) throw ProtocolException()
            if (proofsChanged) {
                mergedMembership = mergedMembership.replaceRepeated(4, mergedProofs.entries.sortedBy { it.key }.map { it.value })
            }
        }
        val membershipChanged = keysChanged || proofsChanged
        val typeChanged = rawType == null && keyType != null
        if (!membershipChanged && !typeChanged) {
            return metadataRaw.copyOf()
        }
        var merged = rawProto
        if (membershipChanged) {
            val mergedMembershipBytes = mergedMembership.encode()
            val updatedMemberships = rawMemberships.map { existing ->
                if (Proto.decode(existing).string(1) == domainName) mergedMembershipBytes else existing
            }
            merged = merged.replaceRepeated(3, updatedMemberships)
        }
        if (typeChanged) {
            merged = merged.replaceInteger(4, keyType!!)
        }
        return merged.encode()
    }
    /**
     * Narrowly scoped compatibility check for upgrading an existing pre-enrichment `origin/main` RESET
     * baseline whose member records came from an incomplete list view that `enrichMembers()` now fills
     * via direct Get. Returns true iff domain, recipients, member identities, all metadata/other-domain
     * fields, and all previously present complete keys/proofs are identical, and enriching each incomplete
     * baseline member with the current member's key view reproduces the current member byte-for-byte.
     */
    fun isEnrichedUpgradeBaseline(
        baseline: DomainLifecycleSnapshot,
        current: DomainLifecycleSnapshot,
        domain: String,
    ): Boolean {
        if ((baseline.domain == null) != (current.domain == null)) return false
        if (baseline.domain != null && !MessageDigest.isEqual(baseline.domain, current.domain)) return false
        if (hasFutureMemberEpoch(baseline, domain) || hasFutureMemberEpoch(current, domain)) return false
        val currentEpoch = epoch(current, domain)
        val baseRecipients = baseline.recipients.sortedBy { Proto.decode(it).string(1) }
        val currRecipients = current.recipients.sortedBy { Proto.decode(it).string(1) }
        if (baseRecipients.size != currRecipients.size) return false
        for (i in baseRecipients.indices) {
            if (!MessageDigest.isEqual(baseRecipients[i], currRecipients[i])) return false
        }
        if (baseline.members.size != current.members.size) return false
        val domainName = name(domain)
        val currByName = current.members.associateBy { Proto.decode(it).string(1) }
        for (oldMember in baseline.members) {
            val memberName = Proto.decode(oldMember).string(1)
            val currMember = currByName[memberName] ?: return false
            if (MessageDigest.isEqual(oldMember, currMember)) continue
            if (hasCompleteMemberKeys(oldMember, domain, currentEpoch)) return false
            val oldMembership = Proto.decode(oldMember).bytes(3).map(Proto::decode)
                .singleOrNull { it.string(1) == domainName } ?: return false
            val currMembership = Proto.decode(currMember).bytes(3).map(Proto::decode)
                .singleOrNull { it.string(1) == domainName } ?: return false
            val currKeysByEpoch = currMembership.bytes(3).associateBy { Proto.decode(it).integer(1) ?: 0L }
            for (oldKey in oldMembership.bytes(3)) {
                val decoded = Proto.decode(oldKey)
                if (isCompleteKey(decoded)) {
                    val epochKey = decoded.integer(1) ?: 0L
                    val currKey = currKeysByEpoch[epochKey] ?: return false
                    if (!MessageDigest.isEqual(oldKey, currKey)) return false
                }
            }
            val currProofsByEpoch = currMembership.bytes(4).associateBy { Proto.decode(it).integer(1) ?: 0L }
            for (oldProof in oldMembership.bytes(4)) {
                val epochKey = Proto.decode(oldProof).integer(1) ?: 0L
                val currProof = currProofsByEpoch[epochKey] ?: return false
                if (!MessageDigest.isEqual(oldProof, currProof)) return false
            }
            val reEnriched = runCatching { mergeMemberKeyView(oldMember, currMember, domain) }.getOrNull() ?: return false
            if (!MessageDigest.isEqual(reEnriched, currMember)) return false
        }
        return true
    }

    fun collectSnapshotWithRetry(
        domain: String,
        maxAttempts: Int = 2,
        readAttempt: () -> DomainLifecycleSnapshot,
    ): DomainLifecycleSnapshot {
        if (maxAttempts < 1) throw ProtocolException()
        for (attempt in 0 until maxAttempts) {
            try {
                return readAttempt().also { validate(it, domain) }
            } catch (conflict: ConflictException) {
                if (attempt == maxAttempts - 1) throw conflict
            }
        }
        throw ConflictException()
    }
    fun enrichMembers(
        all: List<ByteArray>,
        recipients: List<ByteArray>,
        domain: String,
        currentEpoch: Int,
        fetchMemberByName: (String) -> ByteArray?
    ): List<ByteArray> {
        val domainName = name(domain)
        if (all.size > 4096 || recipients.size > 4096) throw ProtocolException()
        val allNames = HashSet<String>(all.size)
        for (raw in all) {
            if (!allNames.add(Proto.decode(raw).string(1))) throw ProtocolException()
        }
        val recipientByName = HashMap<String, ByteArray>(recipients.size)
        for (raw in recipients) {
            val name = Proto.decode(raw).string(1)
            if (recipientByName.put(name, raw) != null) throw ProtocolException()
        }
        val result = ArrayList<ByteArray>(all.size)
        for (raw in all) {
            val rawProto = Proto.decode(raw)
            if (rawProto.bytes(3).map(Proto::decode).count { it.string(1) == domainName } != 1) throw ProtocolException()
            val name = rawProto.string(1)
            val fromRecipient = recipientByName[name]
            val mergedBase = if (fromRecipient != null) mergeMemberKeyView(raw, fromRecipient, domain) else raw
            if (hasCompleteMemberKeys(mergedBase, domain, currentEpoch)) {
                result.add(mergedBase)
                continue
            }
            val direct = fetchMemberByName(name) ?: throw ConflictException()
            result.add(mergeMemberKeyView(mergedBase, direct, domain))
        }
        return result
    }
    fun join(domain: String, pair: ByteArray, keys: List<DomainLifecycleKey>, id: String, crypto: DomainLifecycleCrypto): ByteArray =
        joinPublic(domain, EnrollmentWire.publicKey(pair), keys, id, crypto, true, 0)
    fun joinPublic(domain: String, public: ByteArray, keys: List<DomainLifecycleKey>, id: String,
        crypto: DomainLifecycleCrypto, physical: Boolean, options: Int): ByteArray {
        if (public.size != 65 || public[0] != 4.toByte() || options !in 0..6) throw ProtocolException()
        val member = Proto.field(1, EnrollmentWire.memberName(public)) + Proto.field(2, public) +
            if (physical) Proto.integer(4, 1) + Proto.field(6, Proto.field(3, Proto.integer(1, 1))) else byteArrayOf()
        if (keys.isEmpty() || keys.size > 100 || keys.map { it.epoch }.toSet().size != keys.size) throw ProtocolException()
        val wrapped = keys.sortedBy { it.epoch }.fold(byteArrayOf()) { out, key ->
            val raw = key.material
            try { out + Proto.field(3, (if (key.epoch == 0) byteArrayOf() else Proto.integer(1, key.epoch.toLong())) +
                Proto.field(2, crypto.wrap(public, raw)) + Proto.field(3, EnrollmentWire.proof(raw, public))) }
            finally { raw.fill(0) }
        }
        return Proto.field(1, Proto.field(1, name(domain))) + Proto.field(2, member) + wrapped +
            (if (options == 0) byteArrayOf() else Proto.integer(4, options.toLong())) + Proto.field(6, id)
    }
    fun reset(domain: String, id: String) = Proto.field(1, name(domain)) + Proto.field(3, id)
    fun rotate(domain: String, snapshot: DomainLifecycleSnapshot, old: DomainLifecycleKey, next: DomainLifecycleKey,
        id: String, crypto: DomainLifecycleCrypto): ByteArray {
        if (old.epoch <= 0 || old.epoch != epoch(snapshot, domain) || next.epoch != 0 || snapshot.recipients.isEmpty()) throw ConflictException()
        val raw = next.material
        val previous = old.encode(); val proposed = next.encode()
        return try {
            val recipients = snapshot.recipients.sortedBy { Proto.decode(it).string(1) }.fold(byteArrayOf()) { out, bytes ->
                val member = Proto.decode(bytes); val public = member.one(2)
                out + Proto.field(3, Proto.field(1, member.string(1)) + Proto.field(2, crypto.wrap(public, raw)) +
                    Proto.field(3, EnrollmentWire.proof(raw, public)))
            }
            Proto.field(1, name(domain)) + Proto.integer(2, old.epoch.toLong()) + recipients +
                Proto.field(4, crypto.rotationProof(previous, proposed)) + Proto.field(6, id)
        } finally { raw.fill(0); previous.fill(0); proposed.fill(0) }
    }
    fun memberHas(member: ByteArray, domain: String, pair: ByteArray, keys: List<DomainLifecycleKey>, crypto: DomainLifecycleCrypto): Boolean {
        val p = Proto.decode(member); val public = EnrollmentWire.publicKey(pair)
        if (p.string(1) != EnrollmentWire.memberName(public) || !MessageDigest.isEqual(p.one(2), public) || p.integer(4) != 1L)
            throw ProtocolException()
        val shared = p.bytes(3).map(Proto::decode).singleOrNull { it.string(1) == name(domain) }?.bytes(3)?.map(Proto::decode)
            ?: throw ProtocolException()
        if (shared.size > 100 || shared.map { it.integer(1) }.toSet().size != shared.size) throw ProtocolException()
        for (key in keys) {
            val found = shared.singleOrNull { it.integer(1) == key.epoch.toLong() } ?: return false
            val raw = key.material
            var opened: ByteArray? = null
            try {
                opened = crypto.unwrap(pair, found.one(2))
                if (!MessageDigest.isEqual(opened, raw) || !MessageDigest.isEqual(found.one(3), EnrollmentWire.proof(raw, public))) throw ProtocolException()
            } finally { raw.fill(0); opened?.fill(0) }
        }
        return true
    }
}

/** One account/domain operation under a native OS lock. Network uncertainty is never permission to replay. */
class DomainLifecycleManager(private val accountId: String, private val domain: String, private val crypto: DomainLifecycleCrypto,
    private val remote: DomainLifecycleRemote, private val load: () -> DomainLifecycleState, private val save: (DomainLifecycleState) -> Unit,
    private val keys: () -> List<DomainLifecycleKey>, private val verifyOwner: () -> Unit, private val existingPair: () -> ByteArray?) {
    init { DomainLifecycleWire.checkedDomain(domain) }
    fun review(): DomainLifecycleSnapshot {
        verifyOwner()
        return remote.snapshot(domain, UUID.randomUUID().toString()).also { DomainLifecycleWire.validate(it, domain); verifyOwner() }
    }
    private fun checked(attempt: DomainLifecycleAttempt) {
        if (attempt.accountId != accountId || attempt.domain != domain) throw VaultLockedException()
        val p = Proto.decode(attempt.request)
        if (p.string(if (attempt.kind == DomainLifecycleKind.RESET) 3 else 6) != attempt.id) throw ProtocolException()
    }
    fun prepare(kind: DomainLifecycleKind, reviewedDigest: ByteArray, externalPublic: ByteArray? = null, joinOptions: Int = 0) {
        verifyOwner()
        val state = load()
        val previous = state.attempt
        if (previous != null && (previous.phase != DomainLifecyclePhase.COMMITTED ||
                previous.kind == DomainLifecycleKind.RESET && !previous.authorityCleared)) throw PendingMutationException()
        if (state.history.size >= 999) throw ProtocolException()
        val snapshot = review()
        if (!MessageDigest.isEqual(snapshot.digest(), reviewedDigest)) throw ConflictException()
        val epoch = DomainLifecycleWire.epoch(snapshot, domain)
        val id = UUID.randomUUID().toString()
        val pair = state.pair ?: existingPair() ?: if (kind in setOf(DomainLifecycleKind.CREATE, DomainLifecycleKind.ENROLL)) crypto.generatePair() else null
        pair?.let(EnrollmentWire::checkPair)
        // GMS aubw.u: joining an external member to an empty domain creates it with a new key, as CREATE does.
        val creating = kind == DomainLifecycleKind.ADD_MEMBER && epoch == 0
        val known = if (kind in setOf(DomainLifecycleKind.ENROLL, DomainLifecycleKind.ROTATE) ||
            kind == DomainLifecycleKind.ADD_MEMBER && !creating) keys() else emptyList()
        var proposed: DomainLifecycleKey? = null
        try {
            if (kind !in setOf(DomainLifecycleKind.RESET, DomainLifecycleKind.ADD_MEMBER) && pair == null) throw VaultLockedException()
            val body = when (kind) {
                DomainLifecycleKind.CREATE -> {
                    if (epoch != 0 || snapshot.members.isNotEmpty()) throw ConflictException()
                    val raw = crypto.generateSharedKey()
                    proposed = try { DomainLifecycleKey(0, raw) } finally { raw.fill(0) }
                    DomainLifecycleWire.join(domain, pair!!, listOf(proposed!!), id, crypto)
                }
                DomainLifecycleKind.ENROLL -> {
                    if (epoch <= 0 || known.none { it.epoch == epoch }) throw VaultLockedException()
                    DomainLifecycleWire.join(domain, pair!!, known, id, crypto)
                }
                DomainLifecycleKind.ROTATE -> {
                    val old = known.singleOrNull { it.epoch == epoch } ?: throw VaultLockedException()
                    val ownName = EnrollmentWire.memberName(EnrollmentWire.publicKey(pair!!))
                    if (snapshot.recipients.none { Proto.decode(it).string(1) == ownName }) throw VaultLockedException()
                    val own = snapshot.members.singleOrNull { Proto.decode(it).string(1) == ownName }
                        ?: throw VaultLockedException()
                    if (!DomainLifecycleWire.memberHas(own, domain, pair!!, listOf(old), crypto)) throw VaultLockedException()
                    val raw = crypto.generateSharedKey()
                    proposed = try { DomainLifecycleKey(0, raw) } finally { raw.fill(0) }
                    DomainLifecycleWire.rotate(domain, snapshot, old, proposed!!, id, crypto)
                }
                DomainLifecycleKind.RESET -> DomainLifecycleWire.reset(domain, id)
                DomainLifecycleKind.ADD_MEMBER -> {
                    if (externalPublic == null) throw VaultLockedException()
                    if (creating) {
                        // The epoch-0 key is sent without an epoch; the server assigns the domain's first one.
                        if (snapshot.members.isNotEmpty()) throw ConflictException()
                        val raw = crypto.generateSharedKey()
                        proposed = try { DomainLifecycleKey(0, raw) } finally { raw.fill(0) }
                        DomainLifecycleWire.joinPublic(domain, externalPublic, listOf(proposed!!), id, crypto, false, joinOptions)
                    } else {
                        if (known.none { it.epoch == epoch }) throw VaultLockedException()
                        DomainLifecycleWire.joinPublic(domain, externalPublic, known, id, crypto, false, joinOptions)
                    }
                }
            }
            val attempt = DomainLifecycleAttempt(id, accountId, domain, kind, snapshot.encode(), body, known.map { it.encode() },
                proposed?.encode(), DomainLifecyclePhase.PREPARED)
            val prepared = DomainLifecycleState(pair, attempt, state.history + listOfNotNull(state.attempt?.encode()))
            verifyOwner(); save(prepared)
            dispatch(prepared)
        } finally { known.forEach { it.close() }; proposed?.close() }
    }
    /** Only authenticated readback can commit; it may finish a launched attempt after process death. */
    fun reconcile(): DomainLifecycleState {
        verifyOwner(); val state = load(); val attempt = state.attempt ?: return state
        checked(attempt)
        if (attempt.phase == DomainLifecyclePhase.COMMITTED) return state
        val current = review()
        val currentEpoch = DomainLifecycleWire.epoch(current, domain)
        val previousEpoch = DomainLifecycleWire.epoch(DomainLifecycleSnapshot.decode(attempt.baseline), domain)
        var achieved = attempt.kind == DomainLifecycleKind.RESET && currentEpoch == 0 && current.members.isEmpty()
        val epochReached = when (attempt.kind) {
            DomainLifecycleKind.RESET -> false
            DomainLifecycleKind.CREATE -> true
            DomainLifecycleKind.ENROLL -> currentEpoch == previousEpoch
            // A join that created the empty domain commits at the epoch the server assigned to its new key.
            DomainLifecycleKind.ADD_MEMBER -> if (attempt.proposedKey != null) previousEpoch == 0 else currentEpoch == previousEpoch
            DomainLifecycleKind.ROTATE -> currentEpoch > previousEpoch
        }
        if (currentEpoch > 0 && epochReached) {
            val external = if (attempt.kind == DomainLifecycleKind.ADD_MEMBER) Proto.decode(Proto.decode(attempt.request).one(2)).one(2) else null
            val pair = state.pair
            val public = external ?: EnrollmentWire.publicKey(pair ?: throw ProtocolException())
            val memberName = EnrollmentWire.memberName(public)
            var own = current.members.singleOrNull { Proto.decode(it).string(1) == memberName }
            if (own != null) {
                val expected = if (attempt.proposedKey != null) listOf(DomainLifecycleKey.decode(attempt.proposedKey).use { it.atEpoch(currentEpoch) })
                    else attempt.knownKeys.map(DomainLifecycleKey::decode)
                try {
                    val expectedEpochs = expected.map { it.epoch }.toSet()
                    var epochStable = !DomainLifecycleWire.hasFutureMemberEpoch(current, domain)
                    if (epochStable && !DomainLifecycleWire.hasCompleteMemberKeys(own, domain, expectedEpochs)) {
                        val direct = remote.member(memberName, UUID.randomUUID().toString())
                        if (direct != null) {
                            own = DomainLifecycleWire.mergeMemberKeyView(own, direct, domain)
                            if (DomainLifecycleWire.memberHasEpochAbove(own, domain, currentEpoch.toLong())) {
                                epochStable = false
                            } else {
                                val after = review()
                                val afterOwn = after.members.singleOrNull { Proto.decode(it).string(1) == memberName }
                                if (after.domain == null ||
                                    DomainLifecycleWire.epoch(after, domain) != currentEpoch ||
                                    afterOwn == null ||
                                    !MessageDigest.isEqual(Proto.decode(afterOwn).one(2), public) ||
                                    DomainLifecycleWire.hasFutureMemberEpoch(after, domain)
                                ) {
                                    epochStable = false
                                }
                            }
                        }
                    }
                    if (DomainLifecycleWire.memberHasEpochAbove(own, domain, currentEpoch.toLong())) {
                        epochStable = false
                    }
                    achieved = if (!epochStable) false else if (external == null) DomainLifecycleWire.memberHas(own, domain, pair!!, expected, crypto) else {
                        val actual = Proto.decode(own)
                        if (!MessageDigest.isEqual(actual.one(2), external)) throw ProtocolException()
                        val shared = actual.bytes(3).map(Proto::decode).single { it.string(1) == DomainLifecycleWire.name(domain) }.bytes(3).map(Proto::decode)
                        val sent = Proto.decode(attempt.request).bytes(3).map(Proto::decode)
                        expected.all { key ->
                            val raw = key.material
                            try {
                                val record = shared.singleOrNull { it.integer(1) == key.epoch.toLong() }
                                // A new domain's key was sent at epoch 0 (no epoch field) and stored at the assigned one.
                                val sentEpoch = if (attempt.proposedKey != null) 0L else key.epoch.toLong()
                                val requested = sent.single { (it.integer(1) ?: 0L) == sentEpoch }
                                record != null && MessageDigest.isEqual(record.one(3), EnrollmentWire.proof(raw, external)) &&
                                    MessageDigest.isEqual(record.one(2), requested.one(2))
                            } finally { raw.fill(0) }
                        }
                    }
                }
                finally { expected.forEach { it.close() } }
            }
        }
        val next = when {
            achieved && attempt.kind == DomainLifecycleKind.RESET -> attempt.confirmedReset()
            achieved -> attempt.phase(DomainLifecyclePhase.COMMITTED, currentEpoch)
            attempt.phase == DomainLifecyclePhase.LAUNCHED -> attempt.phase(DomainLifecyclePhase.INDETERMINATE)
            else -> attempt
        }
        // The reset's verified absence makes old private/wrapped recovery bytes unnecessary.
        // Keep only receipt hashes; retaining the phone pair plus old wrapped keys would retain old authority.
        val history = if (achieved && attempt.kind == DomainLifecycleKind.RESET) state.history.map {
            Proto.field(1, MessageDigest.getInstance("SHA-256").digest(it))
        } else state.history
        return DomainLifecycleState(state.pair, next, history).also { verifyOwner(); save(it) }
    }
    private fun dispatch(state: DomainLifecycleState) {
        val attempt = state.attempt ?: throw ProtocolException(); checked(attempt)
        val current = review()
        if (!MessageDigest.isEqual(current.digest(), DomainLifecycleSnapshot.decode(attempt.baseline).digest())) throw ConflictException()
        verifyOwner(); save(DomainLifecycleState(state.pair, attempt.phase(DomainLifecyclePhase.LAUNCHED), state.history))
        var dispatched = false
        try {
            verifyOwner(); dispatched = true
            remote.invoke(attempt.kind, attempt.request)
            verifyOwner()
            if (reconcile().attempt?.phase != DomainLifecyclePhase.COMMITTED) throw ProtocolException()
        } catch (failure: Exception) {
            val phase = if (!dispatched) DomainLifecyclePhase.PREPARED else DomainLifecyclePhase.INDETERMINATE
            // Keep the durable launch when authorization has expired; never resurrect a removed account's data.
            verifyOwner()
            // An atomic save can commit before its final acknowledgement fails. Its confirmed
            // receipt (and reset redaction) takes precedence over this older in-memory attempt.
            val durable = load()
            val latest = durable.attempt
            if (latest?.id == attempt.id && latest.phase != DomainLifecyclePhase.COMMITTED)
                save(DomainLifecycleState(durable.pair, latest.phase(phase), durable.history))
            throw failure
        }
    }
    fun retry(id: String, reviewedDigest: ByteArray) {
        val state = reconcile(); val old = state.attempt ?: return
        checked(old)
        if (old.id != id) throw ConflictException()
        if (old.phase == DomainLifecyclePhase.COMMITTED) return
        val current = review()
        val oldBaseline = DomainLifecycleSnapshot.decode(old.baseline)
        val exactBaselineMatch = MessageDigest.isEqual(current.digest(), oldBaseline.digest())
        val compatibleResetUpgrade = !exactBaselineMatch &&
            old.kind == DomainLifecycleKind.RESET &&
            DomainLifecycleWire.isEnrichedUpgradeBaseline(oldBaseline, current, domain)
        if (!MessageDigest.isEqual(current.digest(), reviewedDigest) ||
            (!exactBaselineMatch && !compatibleResetUpgrade)
        ) throw ConflictException()
        if (state.history.size >= 999) throw ProtocolException()
        val nextId = UUID.randomUUID().toString()
        val body = Proto.decode(old.request).replace(if (old.kind == DomainLifecycleKind.RESET) 3 else 6,
            nextId.toByteArray(Charsets.UTF_8)).encode()
        val nextBaseline = if (exactBaselineMatch) old.baseline else current.encode()
        val next = DomainLifecycleAttempt(nextId, accountId, domain, old.kind, nextBaseline, body, old.knownKeys,
            old.proposedKey, DomainLifecyclePhase.PREPARED)
        val prepared = DomainLifecycleState(state.pair, next, state.history + listOf(old.encode()))
        verifyOwner(); save(prepared); dispatch(prepared)
    }
    fun close(id: String) {
        verifyOwner(); val state = load(); val old = state.attempt ?: return
        checked(old)
        if (old.id != id || state.history.size >= 1000 || old.kind == DomainLifecycleKind.RESET &&
            !old.authorityCleared && old.phase != DomainLifecyclePhase.PREPARED) throw ConflictException()
        save(DomainLifecycleState(state.pair, null, state.history + listOf(old.encode())))
    }
    /** Native caller invokes this only after its account-bound password recovery-cache clear succeeds. */
    fun acknowledgeResetAuthorityCleared(id: String) {
        verifyOwner(); val state = load(); val old = state.attempt ?: throw ProtocolException()
        checked(old)
        if (old.id != id || old.kind != DomainLifecycleKind.RESET || old.phase != DomainLifecyclePhase.COMMITTED) throw ConflictException()
        save(DomainLifecycleState(state.pair, old.cleared(), state.history))
    }
}
