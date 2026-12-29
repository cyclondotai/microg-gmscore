/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.auth.folsom

import android.accounts.Account
import android.accounts.AccountManager
import android.content.Context
import com.squareup.wire.GrpcClient
import com.squareup.wire.GrpcException
import com.squareup.wire.GrpcStatus
import okhttp3.OkHttpClient
import org.microg.gms.auth.folsom.utils.FolsomMemberPages
import org.microg.gms.auth.folsom.utils.LocalKeyManager
import org.microg.gms.auth.folsom.utils.SecureBox
import org.microg.gms.gcm.AuthHeaderInterceptor
import org.microg.gms.passwords.*
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal data class DomainLifecycleOwnerStatus(val domain: String, val epoch: Int, val members: Int, val digest: ByteArray,
    val operationId: String?, val operation: DomainLifecycleKind?, val phase: DomainLifecyclePhase?, val authorityCleared: Boolean,
    val memberNames: Set<String> = emptySet())

/** Native account-domain consumer for explicit owner lifecycle decisions, never background destructive repair. */
internal class DomainLifecycleClient(context: Context, private val account: Account, private val accountId: String,
    private val domain: String, private val expectedParent: String?, private val authorize: () -> Unit) {
    private val context = context.applicationContext
    private val stopped = AtomicBoolean(false)
    private val repository = PasswordRepository(this.context, account, expectedParent)
    private val local = LocalKeyManager.getInstance(this.context)
    private val http = OkHttpClient.Builder().retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false)
        .callTimeout(60, TimeUnit.SECONDS).connectTimeout(20, TimeUnit.SECONDS).readTimeout(40, TimeUnit.SECONDS).build()
    init { DomainLifecycleWire.checkedDomain(domain); verify() }
    fun cancel() { stopped.set(true); http.dispatcher.cancelAll() }
    private fun verify() {
        if (stopped.get() || Thread.currentThread().isInterrupted) throw VaultLockedException()
        authorize()
        val accounts = AccountManager.get(context)
        if (!accounts.getAccountsByType("com.google").contains(account) || accounts.getUserData(account, "GoogleUserId") != accountId)
            throw VaultLockedException()
        if (expectedParent != null && repository.trustedVaultRecoveryParent(accountId) != expectedParent) throw VaultResetException()
    }
    private fun service(): SecurityDomainServiceClient {
        verify(); val token = context.requestOauthToken(account.name); verify()
        return GrpcClient.Builder().client(http.newBuilder().addInterceptor(AuthHeaderInterceptor(token)).build())
            .baseUrl(SECURITY_DOMAIN_BASE_URL).minMessageToCompress(Long.MAX_VALUE).build().create(SecurityDomainServiceClient::class)
    }
    private fun domain(requestId: String): ByteArray? {
        verify()
        val response = try { service().GetSecurityDomain().executeBlocking(GetSecurityDomainRequest(
            name = DomainLifecycleWire.name(domain), view = 2, requestId = requestId)).encode() }
        catch (failure: GrpcException) { if (failure.grpcStatus == GrpcStatus.NOT_FOUND) null else throw failure }
        verify(); return response
    }
    private fun members(view: Int, id: String, absent: Boolean): List<ByteArray> {
        return try {
            FolsomMemberPages(accountId, { verify(); accountId }) { token ->
                verify()
                service().ListSecurityDomainMembers().executeBlocking(ListSecurityDomainMembersRequest(parent = USERS,
                    includeSecurityDomains = listOf(DomainLifecycleWire.name(domain)), view = view, pageToken = token,
                    requestHeader = RequestHeader(forceMasterRead = true), requestId = id)).also { verify() }
            }.load().members.map { it.encode() }
        } catch (failure: GrpcException) {
            if (absent && failure.grpcStatus == GrpcStatus.NOT_FOUND) emptyList() else throw failure
        }
    }
    private fun memberByName(name: String, id: String): ByteArray? {
        verify()
        return try {
            service().GetSecurityDomainMember().executeBlocking(GetSecurityDomainMemberRequest(
                name = name, view = 2, requestHeader = RequestHeader(forceMasterRead = true), requestId = id
            )).also { verify(); if (it.name != name) throw ProtocolException() }.encode()
        } catch (failure: GrpcException) {
            if (failure.grpcStatus == GrpcStatus.NOT_FOUND) null else throw failure
        }
    }
    @Volatile private var pendingTargetNames: Set<String> = emptySet()
    private val remote = object : DomainLifecycleRemote {
        override fun snapshot(domain: String, requestId: String): DomainLifecycleSnapshot {
            if (domain != this@DomainLifecycleClient.domain) throw ProtocolException()
            val before = this@DomainLifecycleClient.domain(requestId)
            val all = members(3, requestId, before == null)
            val recipients = members(2, requestId, before == null) // GMS aubw.M(domain, 4) -> view=2.
            // ListSecurityDomainMembers(view=3) returns SECURITY_DOMAIN_MEMBER_METADATA; enrich target members
            // (and any member missing wrapped_key) via view=2 / GetSecurityDomainMember(view=2) so reconcile()
            // can unwrap wrapped_key + verify member_proof.
            val enriched = enrichMembersWithKeyView(all, recipients, requestId)
            val after = this@DomainLifecycleClient.domain(requestId)
            if ((before == null) != (after == null) || before != null && after != null &&
                DomainLifecycleWire.epoch(DomainLifecycleSnapshot(before, emptyList(), emptyList()), domain) !=
                DomainLifecycleWire.epoch(DomainLifecycleSnapshot(after, emptyList(), emptyList()), domain)) throw ConflictException()
            verify()
            return DomainLifecycleSnapshot(after, enriched, recipients)
        }
        private fun hasWrappedKey(raw: ByteArray): Boolean =
            Proto.decode(raw).bytes(3).map(Proto::decode)
                .singleOrNull { it.string(1) == DomainLifecycleWire.name(domain) }
                ?.bytes(3)?.map(Proto::decode)?.any { it.optional(2) != null } == true
        private fun enrichMembersWithKeyView(all: List<ByteArray>, recipients: List<ByteArray>, requestId: String): List<ByteArray> {
            val recipientByName = recipients.associateBy { Proto.decode(it).string(1) }
            val targets = pendingTargetNames
            val result = ArrayList<ByteArray>(all.size)
            for (raw in all) {
                if (hasWrappedKey(raw)) {
                    result.add(raw)
                    continue
                }
                val rawProto = Proto.decode(raw)
                val name = rawProto.string(1)
                val replacement = recipientByName[name]?.takeIf(::hasWrappedKey)
                    ?: if (name in targets) memberByName(name, requestId) else null
                if (replacement != null) {
                    val replacementProto = Proto.decode(replacement)
                    if (!MessageDigest.isEqual(rawProto.one(2), replacementProto.one(2))) throw ConflictException()
                    val rawType = rawProto.integer(4)
                    val repType = replacementProto.integer(4)
                    if (rawType != null && repType != null && rawType != repType) throw ConflictException()
                    result.add(replacement)
                } else {
                    result.add(raw)
                }
            }
            return result
        }
        override fun invoke(kind: DomainLifecycleKind, request: ByteArray): ByteArray {
            verify()
            val client = service()
            // Every encoded request is canonical and persisted before this one no-retry physical RPC.
            return when (kind) {
                DomainLifecycleKind.CREATE, DomainLifecycleKind.ENROLL, DomainLifecycleKind.ADD_MEMBER -> {
                    val body = JoinSecurityDomainRequest.ADAPTER.decode(request)
                    if (!request.contentEquals(body.encode())) throw ProtocolException()
                    client.JoinSecurityDomain().executeBlocking(body).encode()
                }
                DomainLifecycleKind.RESET -> {
                    val body = ResetSecurityDomainRequest.ADAPTER.decode(request)
                    if (!request.contentEquals(body.encode())) throw ProtocolException()
                    client.ResetSecurityDomain().executeBlocking(body).encode()
                }
                DomainLifecycleKind.ROTATE -> {
                    val body = RotateSharedKeyRequest.ADAPTER.decode(request)
                    if (!request.contentEquals(body.encode())) throw ProtocolException()
                    client.RotateSharedKey().executeBlocking(body).encode()
                }
            } // Follow-up failures are handled after the coordinator knows the mutation returned.
        }
    }
    private val crypto = object : DomainLifecycleCrypto {
        override fun generatePair() = SecureBox.generateKeyPairBytes()
        override fun generateSharedKey() = ByteArray(32).also { SecureRandom().nextBytes(it) }
        override fun wrap(publicKey: ByteArray, material: ByteArray) = SecureBox.wrapKey(publicKey, material)
        override fun unwrap(pair: ByteArray, wrapped: ByteArray) = SecureBox.unwrapKey(pair, wrapped, "V1 shared_key".toByteArray())
        override fun rotationProof(previous: ByteArray, next: ByteArray) = SecureBox.wrapShared(previous, next, byteArrayOf(0))
    }
    private fun keys(): List<DomainLifecycleKey> {
        verify()
        if (domain == "chromesync") {
            try {
                val parent = expectedParent ?: repository.trustedVaultRecoveryParent(accountId)
                val retained = repository.versionedTrustedVaultKeys(parent, accountId)
                val raw = ArrayList<ByteArray>()
                val result = ArrayList<DomainLifecycleKey>()
                try {
                    retained.forEach { raw.add(it.material) }
                    val metadata = PasswordApi(repository.sharingTransport()).metadata()
                    verify()
                    if (Proto.decode(metadata).string(1) != parent) throw VaultResetException()
                    VaultKeys.unlock(metadata, trustedVaultKeys = raw).destroy()
                    retained.forEachIndexed { i, key -> result.add(DomainLifecycleKey(key.epoch, raw[i])) }
                    verify(); return result
                } catch (failure: Throwable) { result.forEach { it.close() }; throw failure }
                finally { raw.forEach { it.fill(0) }; retained.forEach { it.destroy() } }
            } catch (failure: VaultLockedException) {
                // On a cold password vault (for instance right after an epoch-0 join created chromesync), fall back to
                // the retained Folsom keys unless the caller pinned a specific password-vault parent.
                if (expectedParent != null) throw failure
            }
        }
        val result = ArrayList<DomainLifecycleKey>()
        try {
            local.getKeysForDomain(account.name, domain).forEach { key ->
                val raw = key.keyMaterial?.toByteArray() ?: throw VaultLockedException()
                try { result.add(DomainLifecycleKey(key.keyVersion?.takeIf { it > 0 } ?: throw VaultLockedException(), raw)) }
                finally { raw.fill(0) }
            }
            verify(); return result
        } catch (failure: Throwable) { result.forEach { it.close() }; throw failure }
    }
    fun localStatus(): DomainLifecycleOwnerStatus = local.withDomainLifecycle(account.name, accountId, domain) { session ->
        verify()
        val operation = session.load().attempt
        val baseline = operation?.baseline?.let(DomainLifecycleSnapshot::decode) ?: DomainLifecycleSnapshot(null, emptyList(), emptyList())
        DomainLifecycleOwnerStatus(domain, DomainLifecycleWire.epoch(baseline, domain), baseline.members.size, baseline.digest(),
            operation?.id, operation?.kind, operation?.phase, operation?.authorityCleared == true).also { verify() }
    }
    /** action null is read-only reconciliation; retry and closure require the reviewed exact operation ID. */
    fun perform(action: DomainLifecycleKind? = null, digest: ByteArray? = null, retry: String? = null, close: String? = null,
        externalPublic: ByteArray? = null, joinOptions: Int = 0): DomainLifecycleOwnerStatus {
        verify()
        externalPublic?.let { SecureBox.deserializePublicKey(it) }
        return local.withDomainLifecycle(account.name, accountId, domain) { session ->
            val targets = LinkedHashSet<String>()
            externalPublic?.let { targets.add(EnrollmentWire.memberName(it)) }
            fun refreshTargets() {
                val state = session.load()
                try {
                    state.pair?.let { targets.add(EnrollmentWire.memberName(EnrollmentWire.publicKey(it))) }
                    session.existingPair()?.let { pair ->
                        try { targets.add(EnrollmentWire.memberName(EnrollmentWire.publicKey(pair))) }
                        finally { pair.fill(0) }
                    }
                    state.attempt?.takeIf { it.kind == DomainLifecycleKind.ADD_MEMBER }?.let { attempt ->
                        runCatching {
                            val ext = Proto.decode(Proto.decode(attempt.request).one(2)).one(2)
                            targets.add(EnrollmentWire.memberName(ext))
                        }
                    }
                    pendingTargetNames = targets.toSet()
                } finally {
                    state.destroy()
                }
            }
            refreshTargets()
            try {
                val manager = DomainLifecycleManager(accountId, domain, crypto, remote,
                    { verify(); session.load() }, { state -> verify(); session.save(state); refreshTargets(); verify() }, ::keys, ::verify, session::existingPair)
                when {
                    retry != null -> manager.retry(retry, digest ?: throw ProtocolException())
                    close != null -> manager.close(close)
                    action != null -> manager.prepare(action, digest ?: throw ProtocolException(), externalPublic, joinOptions)
                    else -> manager.reconcile()
                }
                var state = session.load()
                val operation = state.attempt
                if (operation?.kind == DomainLifecycleKind.RESET && operation.phase == DomainLifecyclePhase.COMMITTED && !operation.authorityCleared) {
                    if (domain == "chromesync") repository.clearTrustedVaultRecovery(expectedParent, accountId, ::verify)
                    verify(); manager.acknowledgeResetAuthorityCleared(operation.id); state = session.load()
                }
                val snapshot = manager.review()
                verify()
                val memberNames = snapshot.members.mapTo(LinkedHashSet()) { Proto.decode(it).string(1) }
                DomainLifecycleOwnerStatus(domain, DomainLifecycleWire.epoch(snapshot, domain), snapshot.members.size, snapshot.digest(),
                    state.attempt?.id, state.attempt?.kind, state.attempt?.phase, state.attempt?.authorityCleared == true, memberNames)
            } finally {
                pendingTargetNames = emptySet()
            }
        }
    }
}
