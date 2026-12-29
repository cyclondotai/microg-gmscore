/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.passwords

import org.junit.Assert.*
import org.junit.Test
import org.microg.gms.auth.folsom.JoinSecurityDomainRequest
import org.microg.gms.auth.folsom.RotateSharedKeyRequest
import org.microg.gms.auth.folsom.ResetSecurityDomainRequest
import org.microg.gms.auth.folsom.utils.SecureBox
import java.io.IOException
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Actual production journal and SecureBox, with independent wire/AEAD oracles and a serialized fake server. */
class DomainLifecycleTest {
    private val owner = "synthetic-lifecycle-owner"
    private val domain = "chromesync"
    private val domainName = DomainLifecycleWire.name(domain)
    private fun hex(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private val public = byteArrayOf(4) + hex("6b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296") +
        hex("4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5")
    private val pair = ByteArray(32).also { it[31] = 1 } + public
    private val old = ByteArray(32) { (it + 1).toByte() }
    private val fresh = ByteArray(32) { (it + 65).toByte() }
    private fun hmac(key: ByteArray, value: ByteArray) = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256")); doFinal(value)
    }
    private fun independentShared(secret: ByteArray, aad: ByteArray, wire: ByteArray): ByteArray {
        assertArrayEquals(byteArrayOf(2, 0), wire.copyOfRange(0, 2))
        val prk = hmac("SECUREBOX".toByteArray() + byteArrayOf(2, 0), secret)
        val aes = hmac(prk, "SHARED HKDF-SHA-256 AES-128-GCM".toByteArray() + byteArrayOf(1)).copyOf(16)
        return try { Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(aes, "AES"), GCMParameterSpec(128, wire.copyOfRange(2, 14)))
            updateAAD(aad); doFinal(wire.copyOfRange(14, wire.size))
        } } finally { prk.fill(0); aes.fill(0) }
    }
    /** For the public scalar-one fixture, ECDH equals the actual ephemeral point's x-coordinate. */
    private fun independentUnwrap(wire: ByteArray): ByteArray {
        assertArrayEquals(byteArrayOf(2, 0, 4), wire.copyOfRange(0, 3))
        val shared = wire.copyOfRange(3, 35)
        val prk = hmac("SECUREBOX".toByteArray() + byteArrayOf(2, 0), shared)
        val aes = hmac(prk, "P256 HKDF-SHA-256 AES-128-GCM".toByteArray() + byteArrayOf(1)).copyOf(16)
        return try { Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(aes, "AES"), GCMParameterSpec(128, wire.copyOfRange(67, 79)))
            updateAAD("V1 shared_key".toByteArray()); doFinal(wire.copyOfRange(79, wire.size))
        } } finally { shared.fill(0); prk.fill(0); aes.fill(0) }
    }
    private fun initialMember() = Proto.field(1, EnrollmentWire.memberName(public)) + Proto.field(2, public) +
        Proto.field(3, Proto.field(1, domainName) + Proto.field(3, Proto.integer(1, 7) +
            Proto.field(2, SecureBox.wrapKey(public, old)) + Proto.field(3, hmac(old, public)))) + Proto.integer(4, 1)
    private inner class Fixture(existingDomain: Boolean = true) {
        var disk = DomainLifecycleState(pair.copyOf()).encode()
        var actualOwner = owner
        var allowed = true
        var epoch = if (existingDomain) 7 else 0
        var remoteDomain = domainName
        var members = if (existingDomain) listOf(initialMember()) else emptyList()
        var recipients = members.map { it.copyOf() }
        var generatedPairs = 0
        var generatedKeys = 0
        var keyReads = 0
        var existing: ByteArray? = pair.copyOf()
        var saveHook: (DomainLifecycleState) -> Unit = {}
        var readHook: () -> Unit = {}
        var invokeHook: (DomainLifecycleKind, ByteArray) -> Unit = { kind, request -> apply(kind, request) }
        val requests = ArrayList<Pair<DomainLifecycleKind, ByteArray>>()
        val crypto = object : DomainLifecycleCrypto {
            override fun generatePair(): ByteArray { generatedPairs++; return pair.copyOf() }
            override fun generateSharedKey(): ByteArray { generatedKeys++; return fresh.copyOf() }
            override fun wrap(publicKey: ByteArray, material: ByteArray) = SecureBox.wrapKey(publicKey, material)
            override fun unwrap(pair: ByteArray, wrapped: ByteArray) = SecureBox.unwrapKey(pair, wrapped, "V1 shared_key".toByteArray())
            override fun rotationProof(previous: ByteArray, next: ByteArray) = SecureBox.wrapShared(previous, next, byteArrayOf(0))
        }
        fun state() = DomainLifecycleState.decode(disk)
        fun verify() { if (!allowed || actualOwner != owner) throw VaultLockedException() }
        fun snapshot() = DomainLifecycleSnapshot(if (epoch == 0) null else Proto.field(1, remoteDomain) + Proto.integer(2, epoch.toLong()),
            members.map { it.copyOf() }, recipients.map { it.copyOf() })
        fun manager(boundOwner: String = owner, boundDomain: String = domain) = DomainLifecycleManager(boundOwner, boundDomain, crypto,
            object : DomainLifecycleRemote {
                override fun snapshot(domain: String, requestId: String): DomainLifecycleSnapshot {
                    assertEquals(boundDomain, domain); assertTrue(requestId.isNotBlank()); readHook(); return this@Fixture.snapshot()
                }
                override fun invoke(kind: DomainLifecycleKind, request: ByteArray): ByteArray {
                    assertEquals(DomainLifecyclePhase.LAUNCHED, state().attempt!!.phase)
                    assertArrayEquals(request, state().attempt!!.request)
                    requests.add(kind to request.copyOf()); invokeHook(kind, request)
                    return if (kind == DomainLifecycleKind.ROTATE) Proto.integer(1, epoch.toLong()) else byteArrayOf()
                }
            }, ::state, { value -> verify(); disk = value.encode(); saveHook(value) },
            { verify(); keyReads++; listOf(DomainLifecycleKey(7, old)) }, ::verify, { existing?.copyOf() })
        fun prepare(kind: DomainLifecycleKind) { val manager = manager(); manager.prepare(kind, manager.review().digest()) }
        fun apply(kind: DomainLifecycleKind, request: ByteArray) {
            val p = Proto.decode(request)
            when (kind) {
                DomainLifecycleKind.CREATE, DomainLifecycleKind.ENROLL, DomainLifecycleKind.ADD_MEMBER -> {
                    // Joining an empty domain creates it; the server assigns the first epoch.
                    if (kind == DomainLifecycleKind.CREATE || epoch == 0) epoch = 9
                    val keys = p.bytes(3).map { raw ->
                        val key = Proto.decode(raw)
                        if ((key.integer(1) ?: 0) == 0L) key.replaceInteger(1, epoch.toLong()).encode() else raw
                    }
                    val entry = Proto.field(1, domainName) + keys.fold(byteArrayOf()) { out, key -> out + Proto.field(3, key) }
                    val member = Proto.decode(p.one(2)).replaceRepeated(3, listOf(entry)).encode()
                    members = members.filter { Proto.decode(it).string(1) != Proto.decode(member).string(1) } + listOf(member)
                    recipients = members.map { it.copyOf() }
                }
                DomainLifecycleKind.ROTATE -> {
                    epoch++
                    members = members.map { raw ->
                        val member = Proto.decode(raw)
                        val sent = p.bytes(3).map(Proto::decode).single { it.string(1) == member.string(1) }
                        val entry = Proto.decode(member.bytes(3).single())
                        val key = Proto.integer(1, epoch.toLong()) + Proto.field(2, sent.one(2)) + Proto.field(3, sent.one(3))
                        member.replaceRepeated(3, listOf(entry.replaceRepeated(3, entry.bytes(3) + listOf(key)).encode())).encode()
                    }
                    recipients = members.map { it.copyOf() }
                }
                DomainLifecycleKind.RESET -> { epoch = 0; members = emptyList(); recipients = emptyList() }
            }
        }
    }

    @Test fun sourceCreateWireHasZeroEpochAndOnlyPositiveAuthenticatedMemberReadbackCommits() {
        val f = Fixture(false)
        f.disk = DomainLifecycleState().encode(); f.existing = null
        f.prepare(DomainLifecycleKind.CREATE)
        val saved = f.state(); val attempt = saved.attempt!!
        val request = f.requests.single().second; val p = Proto.decode(request)
        assertArrayEquals(request, JoinSecurityDomainRequest.ADAPTER.decode(request).encode())
        assertEquals(domainName, Proto.decode(p.one(1)).string(1)); assertNull(Proto.decode(p.one(1)).integer(2))
        val key = Proto.decode(p.bytes(3).single())
        assertEquals(0L, key.integer(1) ?: 0L); assertArrayEquals(fresh, independentUnwrap(key.one(2)))
        assertArrayEquals(hmac(fresh, public), key.one(3)); assertNull(p.optional(5))
        assertEquals(DomainLifecyclePhase.COMMITTED, attempt.phase); assertEquals(9, attempt.resultEpoch)
        assertEquals(0, DomainLifecycleKey.decode(attempt.proposedKey!!).use { it.epoch })
        assertArrayEquals(pair, saved.pair); assertEquals(1, f.generatedPairs); assertEquals(1, f.generatedKeys)
        assertEquals(DomainLifecyclePhase.COMMITTED, f.manager().reconcile().attempt!!.phase)
        assertEquals(1, f.requests.size)
    }
    @Test fun rotationProofUsesSerializedOldKeyAndNewKeyAadRatherThanRawMaterials() {
        val f = Fixture(); f.prepare(DomainLifecycleKind.ROTATE)
        val request = f.requests.single().second
        assertArrayEquals(request, RotateSharedKeyRequest.ADAPTER.decode(request).encode())
        val p = Proto.decode(request); val oldEncoded = DomainLifecycleKey(7, old).use { it.encode() }
        val proposed = DomainLifecycleKey(0, fresh).use { it.encode() }
        assertEquals(domainName, p.string(1)); assertEquals(7L, p.integer(2))
        assertArrayEquals(byteArrayOf(0), independentShared(oldEncoded, proposed, p.one(4)))
        assertThrows(Exception::class.java) { independentShared(old, proposed, p.one(4)) }
        assertThrows(Exception::class.java) { independentShared(oldEncoded, fresh, p.one(4)) }
        val sent = Proto.decode(p.bytes(3).single())
        assertEquals(EnrollmentWire.memberName(public), sent.string(1))
        assertArrayEquals(fresh, independentUnwrap(sent.one(2))); assertArrayEquals(hmac(fresh, public), sent.one(3))
        assertEquals(8, f.state().attempt!!.resultEpoch); assertEquals(DomainLifecyclePhase.COMMITTED, f.state().attempt!!.phase)
    }
    @Test fun processDeathAfterDurableLaunchCannotReplayOrReplaceIdentityOnReopen() {
        val f = Fixture(false)
        f.saveHook = { if (it.attempt?.phase == DomainLifecyclePhase.LAUNCHED) throw AssertionError("Synthetic process death") }
        assertThrows(AssertionError::class.java) { f.prepare(DomainLifecycleKind.CREATE) }
        val launched = f.state().attempt!!
        assertEquals(DomainLifecyclePhase.LAUNCHED, launched.phase); assertTrue(f.requests.isEmpty())
        f.saveHook = {}
        assertEquals(DomainLifecyclePhase.INDETERMINATE, f.manager().reconcile().attempt!!.phase)
        assertTrue(f.requests.isEmpty()); assertEquals(0, f.generatedPairs); assertEquals(1, f.generatedKeys)
        assertArrayEquals(pair, f.state().pair); assertArrayEquals(launched.request, f.state().attempt!!.request)
    }
    @Test fun lostMutationResponseResolvesOnlyByReadbackWithoutSecondNetworkMutation() {
        val f = Fixture()
        f.invokeHook = { kind, request -> f.apply(kind, request); throw IOException("Synthetic lost response") }
        assertThrows(Exception::class.java) { f.prepare(DomainLifecycleKind.ROTATE) }
        assertEquals(DomainLifecyclePhase.INDETERMINATE, f.state().attempt!!.phase)
        val resolved = f.manager().reconcile()
        assertEquals(DomainLifecyclePhase.COMMITTED, resolved.attempt!!.phase); assertEquals(8, resolved.attempt!!.resultEpoch)
        assertEquals(1, f.requests.size)
    }
    @Test fun successfulInvokeThenDefiniteReadRefusalRemainsUnknownUntilIndependentReadback() {
        val f = Fixture()
        f.readHook = { if (f.requests.isNotEmpty()) throw PasswordRpcException(7, false) }
        assertThrows(Exception::class.java) { f.prepare(DomainLifecycleKind.ROTATE) }
        assertEquals(DomainLifecyclePhase.INDETERMINATE, f.state().attempt!!.phase)
        f.readHook = {}
        assertEquals(DomainLifecyclePhase.COMMITTED, f.manager().reconcile().attempt!!.phase)
        assertEquals(1, f.requests.size)
    }
    @Test fun explicitRetryArchivesOriginalUnknownAndReusesSamePairProposalAndWrappedBytesWithNewId() {
        val f = Fixture(false)
        f.invokeHook = { _, _ -> throw PasswordRpcException(503, true) }
        assertThrows(Exception::class.java) { f.prepare(DomainLifecycleKind.CREATE) }
        val oldAttempt = f.state().attempt!!
        f.invokeHook = { kind, request -> f.apply(kind, request) }
        val manager = f.manager(); manager.retry(oldAttempt.id, manager.review().digest())
        val state = f.state(); val next = state.attempt!!
        assertNotEquals(oldAttempt.id, next.id); assertEquals(DomainLifecyclePhase.COMMITTED, next.phase)
        assertArrayEquals(oldAttempt.proposedKey, next.proposedKey); assertArrayEquals(pair, state.pair)
        assertArrayEquals(Proto.decode(oldAttempt.request).replace(6, null).encode(), Proto.decode(next.request).replace(6, null).encode())
        assertArrayEquals(next.request, JoinSecurityDomainRequest.ADAPTER.decode(next.request).encode())
        val receipt = DomainLifecycleAttempt.decode(state.history.single())
        assertEquals(oldAttempt.id, receipt.id); assertEquals(DomainLifecyclePhase.INDETERMINATE, receipt.phase)
        assertEquals(2, f.requests.size); assertEquals(1, f.generatedKeys); assertEquals(0, f.generatedPairs)
    }
    @Test fun reviewDigestAndRecipientMembershipChangesCannotExpandOwnerConsent() {
        val f = Fixture(); val manager = f.manager(); val reviewed = manager.review().digest()
        f.epoch = 8
        assertThrows(ConflictException::class.java) { manager.prepare(DomainLifecycleKind.RESET, reviewed) }
        assertTrue(f.requests.isEmpty())
        f.epoch = 7; f.recipients = listOf(Proto.decode(f.members.single()).replaceInteger(4, 2).encode())
        assertThrows(ConflictException::class.java) { manager.review() }
        assertTrue(f.requests.isEmpty())
        f.recipients = f.members; f.remoteDomain = DomainLifecycleWire.name("hw_protected")
        assertThrows(ProtocolException::class.java) { manager.review() }
    }
    @Test fun differentMemberViewsWithSameIdentityAndTypeDoNotTriggerFalseConflict() {
        val f = Fixture()
        // Simulate Google's real ListSecurityDomainMembers(view=3 SECURITY_DOMAIN_MEMBER_METADATA) vs view=2:
        // view=3 includes member_metadata (field 6) while view=2 omits it, producing distinct wire bytes.
        val withMetadata = Proto.decode(f.members.single())
            .replace(6, Proto.integer(1, 1) + Proto.field(3, Proto.integer(1, 1)))
            .encode()
        val withoutMetadata = Proto.decode(f.members.single())
            .replace(6, null)
            .encode()
        assertFalse(withMetadata.contentEquals(withoutMetadata))
        f.members = listOf(withMetadata)
        f.recipients = listOf(withoutMetadata)
        val manager = f.manager()
        val reviewed = manager.review()
        assertEquals(1, reviewed.members.size)
        assertEquals(1, reviewed.recipients.size)
        // Rotating keys still succeeds when view=3 and view=2 differ only in view-specific fields.
        manager.prepare(DomainLifecycleKind.ROTATE, reviewed.digest())
        assertEquals(DomainLifecyclePhase.COMMITTED, f.state().attempt!!.phase)
        assertEquals(8, f.state().attempt!!.resultEpoch)

        // Mismatched member_type between members and recipients still triggers ConflictException.
        val wrongTypeRecipient = Proto.decode(withoutMetadata).replaceInteger(4, 2).encode()
        val fMismatch = Fixture()
        fMismatch.members = listOf(withMetadata)
        fMismatch.recipients = listOf(wrongTypeRecipient)
        assertThrows(ConflictException::class.java) { fMismatch.manager().review() }

        // mergeMemberKeyView preserves view=3 member_metadata (field 6) and member_type (field 4)
        // even when view=2 omits them, while attaching wrapped_key/member_proof so memberHas() passes
        // and metadata-only changes remain reflected in snapshot.digest().
        val metadataOnlyMember = Proto.decode(withMetadata)
            .replaceRepeated(3, listOf(Proto.field(1, domainName)))
            .encode()
        val keyViewWithoutMetadataOrType = Proto.decode(withoutMetadata)
            .replace(4, null)
            .encode()
        val mergedA = DomainLifecycleWire.mergeMemberKeyView(metadataOnlyMember, keyViewWithoutMetadataOrType, "chromesync")
        assertTrue(DomainLifecycleWire.memberHas(mergedA, "chromesync", pair, listOf(DomainLifecycleKey(7, old)), f.crypto))
        assertNotNull(Proto.decode(mergedA).optional(6))
        val changedMetadataMember = Proto.decode(metadataOnlyMember)
            .replace(6, Proto.integer(1, 1) + Proto.field(3, Proto.integer(1, 0)))
            .encode()
        val mergedB = DomainLifecycleWire.mergeMemberKeyView(changedMetadataMember, keyViewWithoutMetadataOrType, "chromesync")
        val domainProto = Proto.field(1, domainName) + Proto.integer(2, 7)
        assertFalse(
            DomainLifecycleSnapshot(domainProto, listOf(mergedA), listOf(keyViewWithoutMetadataOrType)).digest()
                .contentEquals(DomainLifecycleSnapshot(domainProto, listOf(mergedB), listOf(keyViewWithoutMetadataOrType)).digest())
        )
        assertThrows(ConflictException::class.java) {
            DomainLifecycleWire.mergeMemberKeyView(metadataOnlyMember, wrongTypeRecipient, "chromesync")
        }
    }
    @Test fun rotateUsesEnrichedMemberWhenKeyViewOmitsMemberTypeAndStillRequiresRecipientMembership() {
        val f = Fixture()
        val withMetadata = Proto.decode(f.members.single())
            .replace(6, Proto.integer(1, 1) + Proto.field(3, Proto.integer(1, 1)))
            .encode()
        val recipientWithoutType = Proto.decode(f.members.single())
            .replace(4, null)
            .encode()
        val metadataOnly = Proto.decode(withMetadata)
            .replaceRepeated(3, listOf(Proto.field(1, domainName)))
            .encode()
        val enriched = DomainLifecycleWire.enrichMembers(
            all = listOf(metadataOnly),
            recipients = listOf(recipientWithoutType),
            domain = "chromesync",
            currentEpoch = 7,
        ) { throw AssertionError("Complete recipient view=2 should not need direct Get") }
        f.members = enriched
        f.recipients = listOf(recipientWithoutType)
        val manager = f.manager()
        manager.prepare(DomainLifecycleKind.ROTATE, manager.review().digest())
        assertEquals(DomainLifecyclePhase.COMMITTED, f.state().attempt!!.phase)
        assertEquals(8, f.state().attempt!!.resultEpoch)

        // Local member still must be in recipients to authorize ROTATE.
        val externalPair = SecureBox.generateKeyPairBytes()
        try {
            val external = EnrollmentWire.publicKey(externalPair)
            val otherRecipient = Proto.field(1, EnrollmentWire.memberName(external)) + Proto.field(2, external) +
                Proto.field(3, Proto.field(1, domainName) + Proto.field(3, Proto.integer(1, 7) +
                    Proto.field(2, SecureBox.wrapKey(external, old)) + Proto.field(3, hmac(old, external)))) + Proto.integer(4, 1)
            val fNoSelfRecipient = Fixture()
            fNoSelfRecipient.members = listOf(fNoSelfRecipient.members.single(), otherRecipient)
            fNoSelfRecipient.recipients = listOf(otherRecipient)
            assertThrows(VaultLockedException::class.java) {
                fNoSelfRecipient.prepare(DomainLifecycleKind.ROTATE)
            }
        } finally { externalPair.fill(0) }
    }
    @Test fun indeterminateResetAfterCommittedExternalAddMemberRetainsStableDigestAndCanRetry() {
        val f = Fixture()
        val externalPair = SecureBox.generateKeyPairBytes()
        try {
            val external = EnrollmentWire.publicKey(externalPair)
            val externalName = EnrollmentWire.memberName(external)
            val phoneName = EnrollmentWire.memberName(public)
            val serverFull = LinkedHashMap<String, ByteArray>()
            serverFull[phoneName] = f.members.single()

            fun metadataView(raw: ByteArray): ByteArray = Proto.decode(raw)
                .replaceRepeated(3, listOf(Proto.field(1, domainName)))
                .replace(6, Proto.integer(1, 1))
                .encode()

            var failReset = false
            fun makeManager(): DomainLifecycleManager = DomainLifecycleManager(
                owner, domain, f.crypto,
                object : DomainLifecycleRemote {
                    override fun snapshot(domain: String, requestId: String): DomainLifecycleSnapshot {
                        val domainBytes = if (f.epoch == 0) null else Proto.field(1, domainName) + Proto.integer(2, f.epoch.toLong())
                        val all = serverFull.values.map(::metadataView)
                        // Simulate external member absent from list view=2 recipients so enrichment uses direct Get.
                        val recipients = listOfNotNull(serverFull[phoneName])
                        val enriched = DomainLifecycleWire.enrichMembers(all, recipients, domain, f.epoch) { name ->
                            serverFull[name]?.copyOf()
                        }
                        return DomainLifecycleSnapshot(domainBytes, enriched, recipients)
                    }
                    override fun invoke(kind: DomainLifecycleKind, request: ByteArray): ByteArray {
                        if (kind == DomainLifecycleKind.RESET && failReset) throw IOException("Synthetic lost reset response")
                        f.members = serverFull.values.toList()
                        f.recipients = listOfNotNull(serverFull[phoneName])
                        f.apply(kind, request)
                        serverFull.clear()
                        f.members.forEach { serverFull[Proto.decode(it).string(1)] = it }
                        return byteArrayOf()
                    }
                },
                f::state,
                { value -> f.verify(); f.disk = value.encode() },
                { f.verify(); listOf(DomainLifecycleKey(7, old)) },
                f::verify,
                { f.existing?.copyOf() },
            )

            // 1. Add external member and commit.
            val m1 = makeManager()
            m1.prepare(DomainLifecycleKind.ADD_MEMBER, m1.review().digest(), external, 6)
            assertEquals(DomainLifecyclePhase.COMMITTED, f.state().attempt!!.phase)
            assertTrue(serverFull.containsKey(externalName))

            // 2. Prepare RESET and fail mid-network so it becomes INDETERMINATE on disk.
            failReset = true
            val m2 = makeManager()
            val reviewedBeforeReset = m2.review()
            assertThrows(IOException::class.java) { m2.prepare(DomainLifecycleKind.RESET, reviewedBeforeReset.digest()) }
            val resetAttempt = f.state().attempt!!
            assertEquals(DomainLifecycleKind.RESET, resetAttempt.kind)
            assertEquals(DomainLifecyclePhase.INDETERMINATE, resetAttempt.phase)

            // 3. Reopen from serialized disk journal: snapshot digest must match stored baseline so retry() succeeds.
            failReset = false
            val reopened = makeManager()
            val reviewedAfterReopen = reopened.review()
            assertArrayEquals(reviewedBeforeReset.digest(), reviewedAfterReopen.digest())
            reopened.retry(resetAttempt.id, reviewedAfterReopen.digest())
            assertEquals(DomainLifecyclePhase.COMMITTED, f.state().attempt!!.phase)
            assertEquals(0, f.epoch)
            assertTrue(serverFull.isEmpty())
        } finally { externalPair.fill(0) }
    }
    @Test fun mergeMemberKeyViewPreservesNestedMembershipMetadataUnknownFieldsAndOtherDomains() {
        val otherDomainName = DomainLifecycleWire.name("hw_protected")
        val otherMembership = Proto.field(1, otherDomainName) +
            Proto.field(3, Proto.integer(1, 3) + Proto.field(2, byteArrayOf(9, 8)) + Proto.field(3, byteArrayOf(7, 6)))
        val nestedKeyMetaA = Proto.field(1, Proto.integer(1, 100))
        val nestedKeyMetaB = Proto.field(1, Proto.integer(1, 200))
        val nestedMetaA = Proto.field(1, Proto.integer(1, 1) + Proto.integer(2, 1))
        val nestedMetaB = Proto.field(1, Proto.integer(1, 1) + Proto.integer(2, 0))
        val unknownNested = Proto.field(99, byteArrayOf(0x42, 0x43))

        val rawMembershipA = Proto.field(1, domainName) + Proto.field(5, nestedKeyMetaA) + Proto.field(6, nestedMetaA) + unknownNested
        val rawMembershipB = Proto.field(1, domainName) + Proto.field(5, nestedKeyMetaB) + Proto.field(6, nestedMetaA) + unknownNested
        val rawMembershipC = Proto.field(1, domainName) + Proto.field(5, nestedKeyMetaA) + Proto.field(6, nestedMetaB) + unknownNested

        val baseMetaMember = Proto.decode(initialMember())
            .replace(6, Proto.integer(1, 1))
            .replaceRepeated(3, listOf(rawMembershipA, otherMembership))
            .encode()
        val changedKeyMetaMember = Proto.decode(baseMetaMember)
            .replaceRepeated(3, listOf(rawMembershipB, otherMembership))
            .encode()
        val changedMembershipMetaMember = Proto.decode(baseMetaMember)
            .replaceRepeated(3, listOf(rawMembershipC, otherMembership))
            .encode()

        val rotProof = Proto.integer(1, 7) + Proto.field(2, byteArrayOf(1, 2, 3, 4))
        val keyViewMembership = Proto.decode(Proto.decode(initialMember()).bytes(3).single())
            .replaceRepeated(4, listOf(rotProof))
            .encode()
        val keyViewMember = Proto.decode(initialMember())
            .replaceRepeated(3, listOf(keyViewMembership))
            .encode()

        val mergedA = DomainLifecycleWire.mergeMemberKeyView(baseMetaMember, keyViewMember, "chromesync")
        val mergedB = DomainLifecycleWire.mergeMemberKeyView(changedKeyMetaMember, keyViewMember, "chromesync")
        val mergedC = DomainLifecycleWire.mergeMemberKeyView(changedMembershipMetaMember, keyViewMember, "chromesync")

        val decodedA = Proto.decode(mergedA)
        assertEquals(2, decodedA.bytes(3).size)
        assertTrue(decodedA.bytes(3).any { Proto.decode(it).string(1) == otherDomainName && it.contentEquals(otherMembership) })
        val targetA = Proto.decode(decodedA.bytes(3).single { Proto.decode(it).string(1) == domainName })
        assertArrayEquals(nestedKeyMetaA, targetA.optional(5))
        assertArrayEquals(nestedMetaA, targetA.optional(6))
        assertArrayEquals(byteArrayOf(0x42, 0x43), targetA.optional(99))
        assertEquals(1, targetA.bytes(4).size)
        assertTrue(DomainLifecycleWire.memberHas(mergedA, "chromesync", pair, listOf(DomainLifecycleKey(7, old)), Fixture().crypto))

        val domainProto = Proto.field(1, domainName) + Proto.integer(2, 7)
        val digestA = DomainLifecycleSnapshot(domainProto, listOf(mergedA), listOf(keyViewMember)).digest()
        val digestB = DomainLifecycleSnapshot(domainProto, listOf(mergedB), listOf(keyViewMember)).digest()
        val digestC = DomainLifecycleSnapshot(domainProto, listOf(mergedC), listOf(keyViewMember)).digest()
        assertFalse("currentKeyMetadata (field 5) changes must change digest", digestA.contentEquals(digestB))
        assertFalse("membership metadata (field 6) changes must change digest", digestA.contentEquals(digestC))
    }
    @Test fun enrichMembersFallsBackToDirectGetWhenKeyViewHasOnlyHistoricalEpochOrMissingProof() {
        val fullMember = initialMember()
        val metadataOnly = Proto.decode(fullMember)
            .replaceRepeated(3, listOf(Proto.field(1, domainName)))
            .encode()
        // Historical-only key view (epoch 1 when current domain epoch is 7).
        val historicalOnly = Proto.decode(fullMember)
            .replaceRepeated(3, listOf(
                Proto.field(1, domainName) + Proto.field(3,
                    Proto.integer(1, 1) + Proto.field(2, SecureBox.wrapKey(public, old)) + Proto.field(3, hmac(old, public)))
            )).encode()
        // Missing membership_proof (field 3) on current epoch 7.
        val missingProof = Proto.decode(fullMember)
            .replaceRepeated(3, listOf(
                Proto.field(1, domainName) + Proto.field(3,
                    Proto.integer(1, 7) + Proto.field(2, SecureBox.wrapKey(public, old)))
            )).encode()

        var directGets = 0
        val enrichedFromHistorical = DomainLifecycleWire.enrichMembers(
            all = listOf(metadataOnly),
            recipients = listOf(historicalOnly),
            domain = "chromesync",
            currentEpoch = 7,
        ) { directGets++; fullMember }
        assertEquals(1, directGets)
        assertTrue(DomainLifecycleWire.memberHas(enrichedFromHistorical.single(), "chromesync", pair, listOf(DomainLifecycleKey(7, old)), Fixture().crypto))

        directGets = 0
        val enrichedFromMissingProof = DomainLifecycleWire.enrichMembers(
            all = listOf(metadataOnly),
            recipients = listOf(missingProof),
            domain = "chromesync",
            currentEpoch = 7,
        ) { directGets++; fullMember }
        assertEquals(1, directGets)
        assertTrue(DomainLifecycleWire.memberHas(enrichedFromMissingProof.single(), "chromesync", pair, listOf(DomainLifecycleKey(7, old)), Fixture().crypto))
    }
    @Test fun contradictoryDirectReadAndDuplicateTargetDomainMembershipsAreRejected() {
        val fullMember = initialMember()
        val metadataOnly = Proto.decode(fullMember)
            .replaceRepeated(3, listOf(Proto.field(1, domainName)))
            .encode()
        // Direct Get returning NOT_FOUND (null) for a listed member triggers ConflictException.
        assertThrows(ConflictException::class.java) {
            DomainLifecycleWire.enrichMembers(listOf(metadataOnly), emptyList(), "chromesync", 7) { null }
        }
        // Direct Get returning member without target domain triggers ConflictException.
        val otherDomainOnly = Proto.decode(fullMember)
            .replaceRepeated(3, listOf(Proto.field(1, DomainLifecycleWire.name("hw_protected"))))
            .encode()
        assertThrows(ConflictException::class.java) {
            DomainLifecycleWire.enrichMembers(listOf(metadataOnly), emptyList(), "chromesync", 7) { otherDomainOnly }
        }
        // Duplicate target-domain memberships are rejected by validate() and mergeMemberKeyView().
        val membership = Proto.decode(fullMember).bytes(3).single()
        val duplicated = Proto.decode(fullMember).replaceRepeated(3, listOf(membership, membership)).encode()
        val domainProto = Proto.field(1, domainName) + Proto.integer(2, 7)
        assertThrows(ProtocolException::class.java) {
            DomainLifecycleWire.validate(DomainLifecycleSnapshot(domainProto, listOf(duplicated), listOf(fullMember)), "chromesync")
        }
        assertThrows(ProtocolException::class.java) {
            DomainLifecycleWire.validate(DomainLifecycleSnapshot(domainProto, listOf(fullMember), listOf(duplicated)), "chromesync")
        }
        assertThrows(ProtocolException::class.java) {
            DomainLifecycleWire.mergeMemberKeyView(metadataOnly, duplicated, "chromesync")
        }
    }
    @Test fun multiEpochJoinPreservesComplementaryKeysAndFallsBackToExactMemberReadback() {
        val domain = "chromesync"
        val epoch6Raw = ByteArray(32) { (it + 16).toByte() }
        val epoch7Raw = old.copyOf()
        val key6Proto = Proto.integer(1, 6) + Proto.field(2, SecureBox.wrapKey(public, epoch6Raw)) + Proto.field(3, hmac(epoch6Raw, public))
        val key7Proto = Proto.integer(1, 7) + Proto.field(2, SecureBox.wrapKey(public, epoch7Raw)) + Proto.field(3, hmac(epoch7Raw, public))
        val onlyEpoch6 = Proto.decode(initialMember()).replaceRepeated(3, listOf(Proto.field(1, domainName) + Proto.field(3, key6Proto))).encode()
        val onlyEpoch7 = Proto.decode(initialMember()).replaceRepeated(3, listOf(Proto.field(1, domainName) + Proto.field(3, key7Proto))).encode()
        // 1. mergeMemberKeyView preserves complementary historical epoch 6 when key view carries only epoch 7.
        val merged = DomainLifecycleWire.mergeMemberKeyView(onlyEpoch6, onlyEpoch7, domain)
        assertTrue(
            DomainLifecycleWire.memberHas(
                merged,
                domain,
                pair,
                listOf(DomainLifecycleKey(6, epoch6Raw), DomainLifecycleKey(7, epoch7Raw)),
                Fixture().crypto,
            ),
        )

        // 1b. enrichMembers preserves historical epoch 6 from view=2 recipients when falling back to direct Get returning only epoch 7.
        val metadataOnly = Proto.decode(initialMember()).replaceRepeated(3, listOf(Proto.field(1, domainName))).encode()
        var splitDirectGets = 0
        val enrichedSplit = DomainLifecycleWire.enrichMembers(
            all = listOf(metadataOnly),
            recipients = listOf(onlyEpoch6),
            domain = domain,
            currentEpoch = 7,
        ) {
            splitDirectGets++
            onlyEpoch7
        }
        assertEquals(1, splitDirectGets)
        assertTrue(
            DomainLifecycleWire.memberHas(
                enrichedSplit.single(),
                domain,
                pair,
                listOf(DomainLifecycleKey(6, epoch6Raw), DomainLifecycleKey(7, epoch7Raw)),
                Fixture().crypto,
            ),
        )

        // 2. End-to-end two-epoch ENROLL when view=3 has metadata-only and view=2 returns only current epoch 7:
        // reconcile() fetches exact-member readback containing epochs 6 & 7 and commits instead of staying indeterminate.
        val f = Fixture().apply {
            members = emptyList()
            recipients = emptyList()
        }
        val phoneName = EnrollmentWire.memberName(public)
        val serverFull = LinkedHashMap<String, ByteArray>()
        var directMemberReads = 0
        val manager = DomainLifecycleManager(
            owner,
            domain,
            f.crypto,
            object : DomainLifecycleRemote {
                override fun snapshot(domain: String, requestId: String): DomainLifecycleSnapshot {
                    val domainBytes = Proto.field(1, domainName) + Proto.integer(2, f.epoch.toLong())
                    val all = serverFull.values.map { raw ->
                        Proto.decode(raw).replaceRepeated(3, listOf(Proto.field(1, domainName))).encode()
                    }
                    // Simulate key-view list returning ONLY current epoch 7 (omitting historical epoch 6).
                    val recipients = serverFull.values.map { raw ->
                        val membership = Proto.decode(raw).bytes(3).map(Proto::decode).single { it.string(1) == domainName }
                        val latestOnly = membership.bytes(3).filter { Proto.decode(it).integer(1) == f.epoch.toLong() }
                        Proto.decode(raw).replaceRepeated(3, listOf(Proto.field(1, domainName) + latestOnly.fold(byteArrayOf()) { acc, b -> acc + Proto.field(3, b) })).encode()
                    }
                    val enriched = DomainLifecycleWire.enrichMembers(all, recipients, domain, f.epoch) { name ->
                        serverFull[name]?.copyOf()
                    }
                    return DomainLifecycleSnapshot(domainBytes, enriched, recipients)
                }

                override fun member(name: String, requestId: String): ByteArray? {
                    directMemberReads++
                    return serverFull[name]?.copyOf()
                }

                override fun invoke(kind: DomainLifecycleKind, request: ByteArray): ByteArray {
                    f.apply(kind, request)
                    serverFull.clear()
                    f.members.forEach { serverFull[Proto.decode(it).string(1)] = it }
                    return byteArrayOf()
                }
            },
            f::state,
            { value -> f.verify(); f.disk = value.encode() },
            { f.verify(); listOf(DomainLifecycleKey(6, epoch6Raw), DomainLifecycleKey(7, epoch7Raw)) },
            f::verify,
            { pair.copyOf() },
        )
        manager.prepare(DomainLifecycleKind.ENROLL, manager.review().digest())
        assertEquals(DomainLifecyclePhase.COMMITTED, f.state().attempt!!.phase)
        assertTrue("Expected direct member readback for missing historical epoch 6", directMemberReads >= 1)
        assertTrue(serverFull.containsKey(phoneName))
    }
    @Test fun reconcileDoesNotCommitStaleEpochWhenDomainRotatesDuringExactMemberFallback() {
        val epoch6Raw = ByteArray(32) { (it + 16).toByte() }
        val epoch7Raw = old.copyOf()
        val epoch8Raw = fresh.copyOf()
        val key6Proto = Proto.integer(1, 6) + Proto.field(2, SecureBox.wrapKey(public, epoch6Raw)) + Proto.field(3, hmac(epoch6Raw, public))
        val key7Proto = Proto.integer(1, 7) + Proto.field(2, SecureBox.wrapKey(public, epoch7Raw)) + Proto.field(3, hmac(epoch7Raw, public))
        val key8Proto = Proto.integer(1, 8) + Proto.field(2, SecureBox.wrapKey(public, epoch8Raw)) + Proto.field(3, hmac(epoch8Raw, public))
        val phoneName = EnrollmentWire.memberName(public)

        fun runRotationDuringFallback(includeEpoch8InDirect: Boolean, postFallbackDomainEpoch: Int = 8) {
            val f = Fixture().apply {
                epoch = 7
                members = emptyList()
                recipients = emptyList()
            }
            val onlyEpoch7Member = Proto.decode(initialMember())
                .replaceRepeated(3, listOf(Proto.field(1, domainName) + Proto.field(3, key7Proto)))
                .encode()
            val epochs67Member = Proto.decode(initialMember())
                .replaceRepeated(3, listOf(Proto.field(1, domainName) + Proto.field(3, key6Proto) + Proto.field(3, key7Proto)))
                .encode()
            val epochs678Member = Proto.decode(initialMember())
                .replaceRepeated(3, listOf(Proto.field(1, domainName) + Proto.field(3, key6Proto) + Proto.field(3, key7Proto) + Proto.field(3, key8Proto)))
                .encode()

            val baseline = DomainLifecycleSnapshot(Proto.field(1, domainName) + Proto.integer(2, 7), emptyList(), emptyList())
            val enrollId = "enroll-race-${includeEpoch8InDirect}-${postFallbackDomainEpoch}"
            val enrollKeys = listOf(DomainLifecycleKey(6, epoch6Raw), DomainLifecycleKey(7, epoch7Raw))
            val enrollReq = DomainLifecycleWire.join(domain, pair, enrollKeys, enrollId, f.crypto)
            val launchedAttempt = DomainLifecycleAttempt(
                id = enrollId,
                accountId = owner,
                domain = domain,
                kind = DomainLifecycleKind.ENROLL,
                baseline = baseline.encode(),
                request = enrollReq,
                knownKeys = enrollKeys.map { it.encode() },
                proposedKey = null,
                phase = DomainLifecyclePhase.LAUNCHED,
            )
            f.disk = DomainLifecycleState(pair.copyOf(), launchedAttempt).encode()

            var serverEpoch = 7
            var serverMember = onlyEpoch7Member
            var directCalls = 0
            val manager = DomainLifecycleManager(
                owner,
                domain,
                f.crypto,
                object : DomainLifecycleRemote {
                    override fun snapshot(domain: String, requestId: String): DomainLifecycleSnapshot {
                        val domainBytes = Proto.field(1, domainName) + Proto.integer(2, serverEpoch.toLong())
                        return DomainLifecycleSnapshot(domainBytes, listOf(serverMember), listOf(serverMember))
                    }

                    override fun member(name: String, requestId: String): ByteArray {
                        assertEquals(phoneName, name)
                        directCalls++
                        // Simulate another device rotating the domain during the fallback read.
                        serverEpoch = postFallbackDomainEpoch
                        serverMember = epochs678Member
                        return if (includeEpoch8InDirect) epochs678Member.copyOf() else epochs67Member.copyOf()
                    }

                    override fun invoke(kind: DomainLifecycleKind, request: ByteArray): ByteArray =
                        throw AssertionError("reconcile must not invoke network mutations")
                },
                f::state,
                { value -> f.verify(); f.disk = value.encode() },
                { f.verify(); enrollKeys.map { DomainLifecycleKey(it.epoch, it.material) } },
                f::verify,
                { pair.copyOf() },
            )

            if (postFallbackDomainEpoch == 7 && !includeEpoch8InDirect) {
                assertThrows(ConflictException::class.java) { manager.reconcile() }
                assertEquals(1, directCalls)
                assertEquals(DomainLifecyclePhase.LAUNCHED, f.state().attempt!!.phase)
                assertEquals(0, f.state().attempt!!.resultEpoch)
            } else {
                val result = manager.reconcile()
                assertEquals(1, directCalls)
                assertEquals(DomainLifecyclePhase.INDETERMINATE, result.attempt!!.phase)
                assertEquals(0, result.attempt!!.resultEpoch)
            }
        }

        // Case A: direct Get itself already returns epochs 6, 7, and 8 after concurrent rotation.
        runRotationDuringFallback(includeEpoch8InDirect = true, postFallbackDomainEpoch = 8)
        // Case B: direct Get returns epochs 6 and 7 right before concurrent rotation settles at epoch 8.
        runRotationDuringFallback(includeEpoch8InDirect = false, postFallbackDomainEpoch = 8)
        // Case C: direct Get returns epochs 6 and 7 while post-fallback domain still reports epoch 7
        // but afterOwn already contains epoch 8 -> torn snapshot rejected with ConflictException, never committed at 7.
        runRotationDuringFallback(includeEpoch8InDirect = false, postFallbackDomainEpoch = 7)

        // Case D: non-fallback path where target member already has complete expected keys (6 and 7)
        // while another member in the same epoch-7 snapshot already reports epoch 8 -> must reject stale commit.
        val otherPair = SecureBox.generateKeyPairBytes()
        try {
            val otherPub = EnrollmentWire.publicKey(otherPair)
            val otherKey7 = Proto.integer(1, 7) + Proto.field(2, SecureBox.wrapKey(otherPub, epoch7Raw)) + Proto.field(3, hmac(epoch7Raw, otherPub))
            val otherKey8 = Proto.integer(1, 8) + Proto.field(2, SecureBox.wrapKey(otherPub, epoch8Raw)) + Proto.field(3, hmac(epoch8Raw, otherPub))
            val otherMemberWithEpoch8 = Proto.field(1, EnrollmentWire.memberName(otherPub)) + Proto.field(2, otherPub) +
                Proto.field(3, Proto.field(1, domainName) + Proto.field(3, otherKey7) + Proto.field(3, otherKey8)) + Proto.integer(4, 1)
            val completeTargetMember = Proto.decode(initialMember())
                .replaceRepeated(3, listOf(Proto.field(1, domainName) + Proto.field(3, key6Proto) + Proto.field(3, key7Proto)))
                .encode()
            val fOtherFuture = Fixture().apply { epoch = 7 }
            val enrollKeys = listOf(DomainLifecycleKey(6, epoch6Raw), DomainLifecycleKey(7, epoch7Raw))
            val baseline = DomainLifecycleSnapshot(Proto.field(1, domainName) + Proto.integer(2, 7), emptyList(), emptyList())
            val enrollId = "enroll-other-member-epoch8"
            val launched = DomainLifecycleAttempt(
                id = enrollId,
                accountId = owner,
                domain = domain,
                kind = DomainLifecycleKind.ENROLL,
                baseline = baseline.encode(),
                request = DomainLifecycleWire.join(domain, pair, enrollKeys, enrollId, fOtherFuture.crypto),
                knownKeys = enrollKeys.map { it.encode() },
                proposedKey = null,
                phase = DomainLifecyclePhase.LAUNCHED,
            )
            fOtherFuture.disk = DomainLifecycleState(pair.copyOf(), launched).encode()
            var fallbackCalls = 0
            val managerOtherFuture = DomainLifecycleManager(
                owner,
                domain,
                fOtherFuture.crypto,
                object : DomainLifecycleRemote {
                    override fun snapshot(domain: String, requestId: String): DomainLifecycleSnapshot =
                        DomainLifecycleSnapshot(
                            Proto.field(1, domainName) + Proto.integer(2, 7),
                            listOf(completeTargetMember, otherMemberWithEpoch8),
                            listOf(completeTargetMember),
                        )
                    override fun member(name: String, requestId: String): ByteArray? {
                        fallbackCalls++
                        return null
                    }
                    override fun invoke(kind: DomainLifecycleKind, request: ByteArray): ByteArray =
                        throw AssertionError("reconcile must not invoke network mutations")
                },
                fOtherFuture::state,
                { value -> fOtherFuture.verify(); fOtherFuture.disk = value.encode() },
                { fOtherFuture.verify(); enrollKeys.map { DomainLifecycleKey(it.epoch, it.material) } },
                fOtherFuture::verify,
                { pair.copyOf() },
            )
            assertThrows(ConflictException::class.java) { managerOtherFuture.reconcile() }
            assertEquals(0, fallbackCalls)
            assertEquals(DomainLifecyclePhase.LAUNCHED, fOtherFuture.state().attempt!!.phase)
            assertEquals(0, fOtherFuture.state().attempt!!.resultEpoch)
        } finally { otherPair.fill(0) }

        // Case E: direct Get returns epochs 6 and 7 keys plus a future epoch-8 rotation proof (field 4)
        // while domain header remains at epoch 7 -> must reject stale commit.
        val futureProof8 = Proto.integer(1, 8) + Proto.field(2, byteArrayOf(1, 2, 3, 4))
        val epochs67WithFutureProof8 = Proto.decode(initialMember())
            .replaceRepeated(3, listOf(Proto.field(1, domainName) + Proto.field(3, key6Proto) + Proto.field(3, key7Proto) + Proto.field(4, futureProof8)))
            .encode()
        val onlyEpoch7MemberForProofTest = Proto.decode(initialMember())
            .replaceRepeated(3, listOf(Proto.field(1, domainName) + Proto.field(3, key7Proto)))
            .encode()
        val fProof = Fixture().apply { epoch = 7 }
        val proofEnrollKeys = listOf(DomainLifecycleKey(6, epoch6Raw), DomainLifecycleKey(7, epoch7Raw))
        val proofBaseline = DomainLifecycleSnapshot(Proto.field(1, domainName) + Proto.integer(2, 7), emptyList(), emptyList())
        val proofEnrollId = "enroll-future-rotation-proof-8"
        fProof.disk = DomainLifecycleState(
            pair.copyOf(),
            DomainLifecycleAttempt(
                id = proofEnrollId,
                accountId = owner,
                domain = domain,
                kind = DomainLifecycleKind.ENROLL,
                baseline = proofBaseline.encode(),
                request = DomainLifecycleWire.join(domain, pair, proofEnrollKeys, proofEnrollId, fProof.crypto),
                knownKeys = proofEnrollKeys.map { it.encode() },
                proposedKey = null,
                phase = DomainLifecyclePhase.LAUNCHED,
            ),
        ).encode()
        val managerFutureProof = DomainLifecycleManager(
            owner,
            domain,
            fProof.crypto,
            object : DomainLifecycleRemote {
                override fun snapshot(domain: String, requestId: String): DomainLifecycleSnapshot =
                    DomainLifecycleSnapshot(
                        Proto.field(1, domainName) + Proto.integer(2, 7),
                        listOf(onlyEpoch7MemberForProofTest),
                        listOf(onlyEpoch7MemberForProofTest),
                    )
                override fun member(name: String, requestId: String): ByteArray = epochs67WithFutureProof8.copyOf()
                override fun invoke(kind: DomainLifecycleKind, request: ByteArray): ByteArray =
                    throw AssertionError("reconcile must not invoke network mutations")
            },
            fProof::state,
            { value -> fProof.verify(); fProof.disk = value.encode() },
            { fProof.verify(); proofEnrollKeys.map { DomainLifecycleKey(it.epoch, it.material) } },
            fProof::verify,
            { pair.copyOf() },
        )
        val proofResult = managerFutureProof.reconcile()
        assertEquals(DomainLifecyclePhase.INDETERMINATE, proofResult.attempt!!.phase)
        assertEquals(0, proofResult.attempt!!.resultEpoch)
    }
    @Test fun upgradeFromOriginMainIndeterminateResetBaselinePreservesDigestAndCanRetry() {
        // origin/main produced members in Wire's canonical tag order (1, 2, 3, 4) where view=3 and view=2 matched.
        val canonicalMember = initialMember()
        assertArrayEquals(
            "mergeMemberKeyView must preserve exact wire bytes when views are identical",
            canonicalMember,
            DomainLifecycleWire.mergeMemberKeyView(canonicalMember, canonicalMember, domain),
        )
        val enrichedIdentical = DomainLifecycleWire.enrichMembers(
            all = listOf(canonicalMember),
            recipients = listOf(canonicalMember),
            domain = domain,
            currentEpoch = 7,
        ) { throw AssertionError("Identical complete views should not need direct Get") }
        assertArrayEquals(canonicalMember, enrichedIdentical.single())

        // Simulate an existing INDETERMINATE RESET persisted on disk by origin/main (raw baseline without enrichMembers).
        val f = Fixture().apply {
            members = listOf(canonicalMember)
            recipients = listOf(canonicalMember)
        }
        val domainBytes = Proto.field(1, domainName) + Proto.integer(2, 7)
        val preUpgradeBaseline = DomainLifecycleSnapshot(domainBytes, listOf(canonicalMember), listOf(canonicalMember))
        val resetId = "pre-upgrade-indeterminate-reset"
        val resetAttempt = DomainLifecycleAttempt(
            id = resetId,
            accountId = owner,
            domain = domain,
            kind = DomainLifecycleKind.RESET,
            baseline = preUpgradeBaseline.encode(),
            request = DomainLifecycleWire.reset(domain, resetId),
            knownKeys = emptyList(),
            proposedKey = null,
            phase = DomainLifecyclePhase.INDETERMINATE,
        )
        f.disk = DomainLifecycleState(pair.copyOf(), resetAttempt).encode()

        val upgradedManager = DomainLifecycleManager(
            owner,
            domain,
            f.crypto,
            object : DomainLifecycleRemote {
                override fun snapshot(domain: String, requestId: String): DomainLifecycleSnapshot {
                    val dBytes = if (f.epoch == 0) null else Proto.field(1, domainName) + Proto.integer(2, f.epoch.toLong())
                    val all = f.members.map { it.copyOf() }
                    val recipients = f.recipients.map { it.copyOf() }
                    val enriched = DomainLifecycleWire.enrichMembers(all, recipients, domain, f.epoch) {
                        throw AssertionError("Identical views should not need direct Get")
                    }
                    return DomainLifecycleSnapshot(dBytes, enriched, recipients)
                }

                override fun invoke(kind: DomainLifecycleKind, request: ByteArray): ByteArray {
                    f.apply(kind, request)
                    return byteArrayOf()
                }
            },
            f::state,
            { value -> f.verify(); f.disk = value.encode() },
            { f.verify(); listOf(DomainLifecycleKey(7, old)) },
            f::verify,
            { pair.copyOf() },
        )

        val reviewedAfterUpgrade = upgradedManager.review()
        assertArrayEquals(
            "Upgraded snapshot digest must match pre-upgrade origin/main baseline digest",
            preUpgradeBaseline.digest(),
            reviewedAfterUpgrade.digest(),
        )
        upgradedManager.retry(resetId, reviewedAfterUpgrade.digest())
        assertEquals(DomainLifecyclePhase.COMMITTED, f.state().attempt!!.phase)
        assertEquals(0, f.epoch)
        assertTrue(f.members.isEmpty())

        // Variant 2: origin/main accepted identical but incomplete list views (missing wrapped keys)
        // which now require direct enrichment. Retry must succeed when only missing keys were enriched,
        // and must STILL reject with ConflictException if metadata changed on the server.
        val incompleteMember = Proto.decode(canonicalMember)
            .replace(6, Proto.integer(1, 1))
            .replaceRepeated(3, listOf(Proto.field(1, domainName)))
            .encode()
        val fIncomplete = Fixture().apply {
            epoch = 7
            members = listOf(incompleteMember)
            recipients = listOf(incompleteMember)
        }
        val legacyIncompleteBaseline = DomainLifecycleSnapshot(domainBytes, listOf(incompleteMember), listOf(incompleteMember))
        val legacyResetId = "pre-upgrade-incomplete-reset"
        val legacyResetAttempt = DomainLifecycleAttempt(
            id = legacyResetId,
            accountId = owner,
            domain = domain,
            kind = DomainLifecycleKind.RESET,
            baseline = legacyIncompleteBaseline.encode(),
            request = DomainLifecycleWire.reset(domain, legacyResetId),
            knownKeys = emptyList(),
            proposedKey = null,
            phase = DomainLifecyclePhase.INDETERMINATE,
        )
        fIncomplete.disk = DomainLifecycleState(pair.copyOf(), legacyResetAttempt).encode()

        var listMemberForUpgrade = incompleteMember
        var directEnrichCalls = 0
        val upgradedIncompleteManager = DomainLifecycleManager(
            owner,
            domain,
            fIncomplete.crypto,
            object : DomainLifecycleRemote {
                override fun snapshot(domain: String, requestId: String): DomainLifecycleSnapshot {
                    val dBytes = if (fIncomplete.epoch == 0) null else Proto.field(1, domainName) + Proto.integer(2, fIncomplete.epoch.toLong())
                    val all = if (fIncomplete.epoch == 0) emptyList() else listOf(listMemberForUpgrade.copyOf())
                    val recipients = if (fIncomplete.epoch == 0) emptyList() else listOf(incompleteMember.copyOf())
                    val enriched = DomainLifecycleWire.enrichMembers(all, recipients, domain, fIncomplete.epoch) {
                        directEnrichCalls++
                        canonicalMember.copyOf()
                    }
                    return DomainLifecycleSnapshot(dBytes, enriched, recipients)
                }

                override fun invoke(kind: DomainLifecycleKind, request: ByteArray): ByteArray {
                    fIncomplete.apply(kind, request)
                    return byteArrayOf()
                }
            },
            fIncomplete::state,
            { value -> fIncomplete.verify(); fIncomplete.disk = value.encode() },
            { fIncomplete.verify(); listOf(DomainLifecycleKey(7, old)) },
            fIncomplete::verify,
            { pair.copyOf() },
        )

        // If direct enrichment observes a future epoch 8 while domain header still reports epoch 7,
        // both isEnrichedUpgradeBaseline() and retry() must reject RESET dispatch.
        val key7Only = Proto.decode(Proto.decode(canonicalMember).bytes(3).single()).bytes(3).single()
        val key8Proto = Proto.integer(1, 8) + Proto.field(2, SecureBox.wrapKey(public, fresh)) + Proto.field(3, hmac(fresh, public))
        val memberWithFutureEpoch8 = Proto.decode(canonicalMember)
            .replaceRepeated(3, listOf(Proto.field(1, domainName) + Proto.field(3, key7Only) + Proto.field(3, key8Proto)))
            .encode()
        val enrichedWithFutureEpoch8 = DomainLifecycleWire.mergeMemberKeyView(incompleteMember, memberWithFutureEpoch8, domain)
        val tornCurrentWithEpoch8 = DomainLifecycleSnapshot(domainBytes, listOf(enrichedWithFutureEpoch8), listOf(incompleteMember))
        assertFalse(
            "RESET upgrade compatibility must reject future epochs exceeding the domain header",
            DomainLifecycleWire.isEnrichedUpgradeBaseline(legacyIncompleteBaseline, tornCurrentWithEpoch8, domain),
        )
        assertThrows(ConflictException::class.java) {
            DomainLifecycleWire.validate(tornCurrentWithEpoch8, domain)
        }

        // Same future-epoch guard must apply when a member carries only epoch-7 keys plus an epoch-8 rotation proof,
        // while still permitting epoch-0 absent-domain partial RESET snapshots with lingering rotation proofs.
        val futureProof8 = Proto.integer(1, 8) + Proto.field(2, byteArrayOf(5, 6, 7, 8))
        val memberWithFutureProof8 = Proto.decode(canonicalMember)
            .replaceRepeated(3, listOf(Proto.field(1, domainName) + Proto.field(3, key7Only) + Proto.field(4, futureProof8)))
            .encode()
        val enrichedWithFutureProof8 = DomainLifecycleWire.mergeMemberKeyView(incompleteMember, memberWithFutureProof8, domain)
        val tornProofSnapshot = DomainLifecycleSnapshot(domainBytes, listOf(enrichedWithFutureProof8), listOf(incompleteMember))
        assertFalse(
            "RESET upgrade compatibility must reject future rotation-proof epochs exceeding the domain header",
            DomainLifecycleWire.isEnrichedUpgradeBaseline(legacyIncompleteBaseline, tornProofSnapshot, domain),
        )
        assertThrows(ConflictException::class.java) {
            DomainLifecycleWire.validate(tornProofSnapshot, domain)
        }
        // Epoch-0 absent-domain partial RESET snapshot with lingering keys/rotation proofs must remain valid.
        DomainLifecycleWire.validate(DomainLifecycleSnapshot(null, listOf(memberWithFutureProof8), listOf(memberWithFutureProof8)), domain)

        // If server metadata changed (field 6 flipped), compatibility check must still reject retry.
        listMemberForUpgrade = Proto.decode(incompleteMember).replace(6, Proto.integer(1, 0)).encode()
        val changedReview = upgradedIncompleteManager.review()
        assertThrows(ConflictException::class.java) {
            upgradedIncompleteManager.retry(legacyResetId, changedReview.digest())
        }

        // With unchanged server metadata, direct enrichment adds keys (changing raw digest) yet retry succeeds!
        listMemberForUpgrade = incompleteMember
        val unchangedReview = upgradedIncompleteManager.review()
        assertFalse(
            "Direct enrichment changes raw digest relative to incomplete origin/main baseline",
            legacyIncompleteBaseline.digest().contentEquals(unchangedReview.digest()),
        )
        assertTrue(directEnrichCalls >= 1)
        upgradedIncompleteManager.retry(legacyResetId, unchangedReview.digest())
        assertEquals(DomainLifecyclePhase.COMMITTED, fIncomplete.state().attempt!!.phase)
        assertEquals(0, fIncomplete.epoch)
        assertTrue(fIncomplete.members.isEmpty())
    }
    @Test fun directGetFallbackRejectsDuplicateEpochsAndOverlongKeyLists() {
        val fullMember = initialMember()
        val metadataOnly = Proto.decode(fullMember)
            .replaceRepeated(3, listOf(Proto.field(1, domainName)))
            .encode()
        val validKey7 = Proto.decode(Proto.decode(fullMember).bytes(3).single()).bytes(3).single()
        val dupUnrelated = Proto.integer(1, 2) + Proto.field(2, byteArrayOf(1, 2)) + Proto.field(3, byteArrayOf(3, 4))
        val withDupEpochs = Proto.decode(fullMember).replaceRepeated(
            3,
            listOf(Proto.field(1, domainName) + Proto.field(3, validKey7) + Proto.field(3, dupUnrelated) + Proto.field(3, dupUnrelated)),
        ).encode()
        assertThrows(ProtocolException::class.java) {
            DomainLifecycleWire.enrichMembers(listOf(metadataOnly), emptyList(), "chromesync", 7) { withDupEpochs }
        }
        assertThrows(ProtocolException::class.java) {
            DomainLifecycleWire.mergeMemberKeyView(metadataOnly, withDupEpochs, "chromesync")
        }

        val overlongKeys = (1..101).fold(byteArrayOf()) { acc, ep ->
            acc + Proto.field(3, Proto.integer(1, ep.toLong()) + Proto.field(2, byteArrayOf(1)) + Proto.field(3, byteArrayOf(2)))
        }
        val withTooManyKeys = Proto.decode(fullMember).replaceRepeated(
            3,
            listOf(Proto.field(1, domainName) + overlongKeys),
        ).encode()
        assertThrows(ProtocolException::class.java) {
            DomainLifecycleWire.enrichMembers(listOf(metadataOnly), emptyList(), "chromesync", 7) { withTooManyKeys }
        }
        assertThrows(ProtocolException::class.java) {
            DomainLifecycleWire.validateMemberKeys(withTooManyKeys, "chromesync")
        }
    }
    @Test fun collectSnapshotWithRetryRetriesOnceOnConflictAndPropagatesPersistentConflict() {
        val fullMember = initialMember()
        val domainProto = Proto.field(1, domainName) + Proto.integer(2, 7)
        val validSnapshot = DomainLifecycleSnapshot(domainProto, listOf(fullMember), listOf(fullMember))

        var attempts = 0
        val recovered = DomainLifecycleWire.collectSnapshotWithRetry("chromesync") {
            attempts++
            if (attempts == 1) throw ConflictException()
            validSnapshot
        }
        assertEquals(2, attempts)
        assertArrayEquals(validSnapshot.digest(), recovered.digest())

        var failingAttempts = 0
        assertThrows(ConflictException::class.java) {
            DomainLifecycleWire.collectSnapshotWithRetry("chromesync") {
                failingAttempts++
                throw ConflictException()
            }
        }
        assertEquals(2, failingAttempts)
    }
    @Test fun listAndGetSecurityDomainMemberRequestsEncodeViewAndForceMasterRead() {
        val listReq = org.microg.gms.auth.folsom.ListSecurityDomainMembersRequest(
            parent = "users/me",
            includeMemberTypes = listOf(1, 2),
            includeSecurityDomains = listOf(domainName),
            view = 3,
            pageToken = "page-2",
            requestHeader = org.microg.gms.auth.folsom.RequestHeader(forceMasterRead = true),
            requestId = "req-1",
        )
        val listProto = Proto.decode(listReq.encode())
        assertEquals("users/me", listProto.string(1))
        assertArrayEquals(byteArrayOf(1, 2), listProto.one(2))
        assertEquals(listOf(domainName), listProto.bytes(3).map { it.toString(Charsets.UTF_8) })
        assertEquals(3L, listProto.integer(4))
        assertEquals("page-2", listProto.string(6))
        assertEquals(1L, Proto.decode(listProto.one(7)).integer(1))
        assertEquals("req-1", listProto.string(8))

        val getReq = org.microg.gms.auth.folsom.GetSecurityDomainMemberRequest(
            name = EnrollmentWire.memberName(public),
            view = 2,
            requestHeader = org.microg.gms.auth.folsom.RequestHeader(forceMasterRead = true),
            requestId = "req-2",
        )
        val getProto = Proto.decode(getReq.encode())
        assertEquals(EnrollmentWire.memberName(public), getProto.string(1))
        assertEquals(2L, getProto.integer(2))
        assertEquals(1L, Proto.decode(getProto.one(3)).integer(1))
        assertEquals("req-2", getProto.string(4))
    }
    @Test fun accountRevocationDuringInvokeKeepsDurableLaunchAndCannotReleaseOrCommitSuccess() {
        val f = Fixture()
        f.invokeHook = { kind, request -> f.apply(kind, request); f.actualOwner = "removed-and-readded-account" }
        assertThrows(VaultLockedException::class.java) { f.prepare(DomainLifecycleKind.ROTATE) }
        assertEquals(DomainLifecyclePhase.LAUNCHED, f.state().attempt!!.phase)
        assertThrows(VaultLockedException::class.java) { f.manager().reconcile() }
        f.actualOwner = owner
        assertThrows(VaultLockedException::class.java) { f.manager(boundOwner = "another-account").reconcile() }
        assertThrows(VaultLockedException::class.java) { f.manager(boundDomain = "hw_protected").reconcile() }
        assertEquals(1, f.requests.size)
    }
    @Test fun confirmedResetRedactsRecoveryHistoryAndStaysFencedUntilNativeCacheClearAcknowledgement() {
        val f = Fixture()
        val history = Proto.field(1, old) + Proto.field(2, f.members.single())
        f.disk = DomainLifecycleState(pair.copyOf(), history = listOf(history)).encode()
        f.prepare(DomainLifecycleKind.RESET)
        val state = f.state(); val reset = state.attempt!!
        assertArrayEquals(reset.request, ResetSecurityDomainRequest.ADAPTER.decode(reset.request).encode())
        assertEquals(DomainLifecyclePhase.COMMITTED, reset.phase); assertFalse(reset.authorityCleared)
        assertTrue(reset.baseline.isEmpty()); assertNotNull(reset.baselineDigest)
        assertTrue(reset.knownKeys.isEmpty()); assertNull(reset.proposedKey)
        assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(history), Proto.decode(state.history.single()).one(1))
        assertThrows(ConflictException::class.java) { f.manager().close(reset.id) }
        assertThrows(PendingMutationException::class.java) { f.prepare(DomainLifecycleKind.CREATE) }
        f.manager().acknowledgeResetAuthorityCleared(reset.id)
        assertTrue(f.state().attempt!!.authorityCleared)
        f.manager().close(reset.id)
        assertNull(f.state().attempt); assertArrayEquals(pair, f.state().pair)
        f.prepare(DomainLifecycleKind.CREATE)
        assertEquals(DomainLifecyclePhase.COMMITTED, f.state().attempt!!.phase); assertEquals(0, f.generatedPairs)
    }
    @Test fun unknownResetCannotCloseAndMissingDomainAloneCannotProveAllMembersDeleted() {
        val f = Fixture()
        f.invokeHook = { _, _ -> throw IOException("Synthetic unknown reset") }
        assertThrows(Exception::class.java) { f.prepare(DomainLifecycleKind.RESET) }
        val reset = f.state().attempt!!
        assertThrows(ConflictException::class.java) { f.manager().close(reset.id) }
        assertThrows(ConflictException::class.java) { f.manager().acknowledgeResetAuthorityCleared(reset.id) }
        f.epoch = 0
        assertEquals(DomainLifecyclePhase.INDETERMINATE, f.manager().reconcile().attempt!!.phase)
        f.members = emptyList(); f.recipients = emptyList()
        assertEquals(DomainLifecyclePhase.COMMITTED, f.manager().reconcile().attempt!!.phase)
        assertEquals(1, f.requests.size)
    }
    @Test fun wrongReadbackKeyOrMembershipProofCannotCommitEvenWhenServerEpochIncreases() {
        val f = Fixture()
        f.invokeHook = { kind, request ->
            f.apply(kind, request)
            f.members = f.members.map { raw ->
                val member = Proto.decode(raw); val entry = Proto.decode(member.bytes(3).single())
                val keys = entry.bytes(3).map { encoded ->
                    val key = Proto.decode(encoded)
                    if (key.integer(1) == 8L) key.replace(3, ByteArray(32)).encode() else encoded
                }
                member.replaceRepeated(3, listOf(entry.replaceRepeated(3, keys).encode())).encode()
            }
            f.recipients = f.members
        }
        assertThrows(Exception::class.java) { f.prepare(DomainLifecycleKind.ROTATE) }
        assertEquals(DomainLifecyclePhase.INDETERMINATE, f.state().attempt!!.phase)
        assertThrows(Exception::class.java) { f.manager().reconcile() }
        assertEquals(1, f.requests.size)
    }
    @Test fun addingReviewedExternalMemberUsesExactPositiveEpochAndReadbackOfSentEnvelope() {
        val f = Fixture()
        val externalPair = SecureBox.generateKeyPairBytes()
        try {
            val external = EnrollmentWire.publicKey(externalPair)
            val manager = f.manager()
            manager.prepare(DomainLifecycleKind.ADD_MEMBER, manager.review().digest(), external, 6)
            val request = f.requests.single().second
            assertArrayEquals(request, JoinSecurityDomainRequest.ADAPTER.decode(request).encode())
            val p = Proto.decode(request); val member = Proto.decode(p.one(2))
            assertArrayEquals(external, member.one(2)); assertEquals(EnrollmentWire.memberName(external), member.string(1))
            assertNull(member.integer(4)); assertNull(member.optional(6)); assertEquals(6L, p.integer(4))
            val key = Proto.decode(p.bytes(3).single())
            assertEquals(7L, key.integer(1))
            assertArrayEquals(old, SecureBox.unwrapKey(externalPair, key.one(2), "V1 shared_key".toByteArray()))
            assertArrayEquals(hmac(old, external), key.one(3))
            assertEquals(DomainLifecyclePhase.COMMITTED, f.state().attempt!!.phase)
            assertEquals(7, f.state().attempt!!.resultEpoch); assertArrayEquals(pair, f.state().pair)
        } finally { externalPair.fill(0) }
    }
    /** GMS aubw.u: an external member's join on an empty domain creates it with a new key, kept at the assigned epoch. */
    @Test fun addingExternalMemberToEmptyDomainCreatesItAndCommitsTheNewKeyAtTheServerAssignedEpoch() {
        val f = Fixture(false)
        f.disk = DomainLifecycleState().encode(); f.existing = null
        val externalPair = SecureBox.generateKeyPairBytes()
        try {
            val external = EnrollmentWire.publicKey(externalPair)
            val manager = f.manager()
            manager.prepare(DomainLifecycleKind.ADD_MEMBER, manager.review().digest(), external, 6)
            val request = f.requests.single().second
            assertEquals(DomainLifecycleKind.ADD_MEMBER, f.requests.single().first)
            assertArrayEquals(request, JoinSecurityDomainRequest.ADAPTER.decode(request).encode())
            val p = Proto.decode(request); val member = Proto.decode(p.one(2))
            assertArrayEquals(external, member.one(2)); assertNull(member.integer(4)); assertEquals(6L, p.integer(4))
            val key = Proto.decode(p.bytes(3).single())
            assertNull("the new key is sent without an epoch", key.integer(1))
            assertArrayEquals(fresh, SecureBox.unwrapKey(externalPair, key.one(2), "V1 shared_key".toByteArray()))
            assertArrayEquals(hmac(fresh, external), key.one(3))
            val saved = f.state(); val attempt = saved.attempt!!
            assertEquals(DomainLifecyclePhase.COMMITTED, attempt.phase)
            assertEquals("the server-assigned epoch", 9, attempt.resultEpoch)
            assertTrue(attempt.knownKeys.isEmpty())
            DomainLifecycleKey.decode(attempt.proposedKey!!).use { proposed ->
                assertEquals(0, proposed.epoch); assertArrayEquals(fresh, proposed.material)
                // What LocalKeyManager keeps when it records the commit.
                proposed.atEpoch(attempt.resultEpoch).use { assertEquals(9, it.epoch); assertArrayEquals(fresh, it.material) }
            }
            assertNull("an external member needs no phone pair", saved.pair)
            assertEquals(1, f.generatedKeys); assertEquals(0, f.generatedPairs)
            assertEquals("an empty domain has no keys to read", 0, f.keyReads)
            assertEquals(DomainLifecyclePhase.COMMITTED, f.manager().reconcile().attempt!!.phase)
            assertEquals(1, f.requests.size)
        } finally { externalPair.fill(0) }
    }
    @Test fun externalJoinOnAnEmptyDomainCommitsOnlyWhenReadbackHoldsItsNewKey() {
        val f = Fixture(false)
        f.disk = DomainLifecycleState().encode(); f.existing = null
        val externalPair = SecureBox.generateKeyPairBytes()
        try {
            val external = EnrollmentWire.publicKey(externalPair)
            // Another device created the domain first; the server stores its key for our member, not ours.
            f.invokeHook = { kind, request ->
                f.apply(kind, request)
                f.members = f.members.map { raw ->
                    val member = Proto.decode(raw); val entry = Proto.decode(member.bytes(3).single())
                    val keys = entry.bytes(3).map { Proto.decode(it).replace(3, hmac(old, external)).encode() }
                    member.replaceRepeated(3, listOf(entry.replaceRepeated(3, keys).encode())).encode()
                }
                f.recipients = f.members
            }
            val manager = f.manager()
            assertThrows(Exception::class.java) { manager.prepare(DomainLifecycleKind.ADD_MEMBER, manager.review().digest(), external, 6) }
            assertEquals(DomainLifecyclePhase.INDETERMINATE, f.state().attempt!!.phase)
        } finally { externalPair.fill(0) }
    }
    @Test fun durableResetCommitFollowedBySaveAcknowledgementFailureCannotRestoreOldAuthorityOrReplay() {
        val f = Fixture()
        val oldReceipt = Proto.field(1, old) + Proto.field(2, f.members.single())
        f.disk = DomainLifecycleState(pair.copyOf(), history = listOf(oldReceipt)).encode()
        f.saveHook = { if (it.attempt?.phase == DomainLifecyclePhase.COMMITTED) throw IOException("Synthetic acknowledgement lost after atomic commit") }
        assertThrows(IOException::class.java) { f.prepare(DomainLifecycleKind.RESET) }
        val confirmed = f.state().attempt!!
        assertEquals(DomainLifecyclePhase.COMMITTED, confirmed.phase); assertFalse(confirmed.authorityCleared)
        assertTrue(confirmed.baseline.isEmpty()); assertTrue(confirmed.knownKeys.isEmpty()); assertNull(confirmed.proposedKey)
        assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(oldReceipt), Proto.decode(f.state().history.single()).one(1))
        f.saveHook = {}; f.readHook = { throw IOException("A confirmed operation requires no additional reconciliation RPC") }
        assertEquals(DomainLifecyclePhase.COMMITTED, f.manager().reconcile().attempt!!.phase)
        assertEquals(1, f.requests.size)
        assertThrows(ConflictException::class.java) { f.manager().close(confirmed.id) }
    }
    @Test fun neverDispatchedPreparedResetCanBeExplicitlyClosedAfterBaselineChangesWithoutPurgingAuthority() {
        val f = Fixture(); val originalMembers = f.members.map { it.copyOf() }
        f.saveHook = { if (it.attempt?.phase == DomainLifecyclePhase.PREPARED) throw AssertionError("Synthetic death before dispatch") }
        assertThrows(AssertionError::class.java) { f.prepare(DomainLifecycleKind.RESET) }
        val prepared = f.state().attempt!!
        assertEquals(DomainLifecyclePhase.PREPARED, prepared.phase); assertTrue(f.requests.isEmpty())
        f.saveHook = {}; f.epoch = 8
        f.manager().close(prepared.id)
        assertNull(f.state().attempt); assertArrayEquals(prepared.encode(), f.state().history.single())
        assertEquals(1, originalMembers.size); assertArrayEquals(originalMembers.single(), f.members.single())
        assertTrue(f.requests.isEmpty()); assertEquals(0, f.generatedPairs); assertEquals(0, f.generatedKeys)
    }
}
