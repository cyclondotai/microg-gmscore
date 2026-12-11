/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.mdisync

import android.accounts.Account
import android.accounts.AccountManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.util.Log
import android.util.TypedValue
import com.google.android.gms.common.api.CommonStatusCodes
import okio.ByteString
import org.microg.gms.auth.AuthConstants
import org.microg.gms.common.NotOkayException
import org.microg.gms.cyclon.DeviceAccount
import org.microg.gms.mdisync.proto.MdiFieldMetadata
import org.microg.gms.mdisync.proto.MdiGetPeopleResponse
import org.microg.gms.mdisync.proto.MdiPerson
import org.microg.gms.mdisync.proto.MdiPersonName
import org.microg.gms.mdisync.proto.MdiPersonPhoto
import org.microg.gms.mdisync.proto.MdiPersonResponse
import org.microg.gms.mdisync.proto.MdiProfileInfo
import org.microg.gms.mdisync.proto.MdiProfilePhotoUris
import org.microg.gms.mdisync.proto.MdiReadOnlyProfileInfo
import org.microg.gms.mdisync.proto.MdiTimestamp
import org.microg.gms.mobstore.MobStoreUriResolver
import org.microg.gms.people.PeopleManager
import org.microg.gms.people.PeopleServiceImpl
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private const val TAG = "MdiProfileSync"

internal const val MDI_STATUS_CALLER_DISALLOWED = 38000
internal const val MDI_STATUS_UNSUPPORTED_OPERATION = 38001
internal const val MDI_STATUS_MALFORMED_REQUEST = 38002
internal const val MDI_STATUS_AUTH_ERROR = 38003
internal const val MDI_STATUS_CONSTRAINTS_NOT_MET = 38004
internal const val MDI_STATUS_DISABLED_BY_FLAG = 38005
internal const val MDI_STATUS_PRECONDITION_FAILED = 38006

internal const val ACTION_PROFILE_INFO_UPDATED = "com.google.android.mdi.sync.profile.PROFILE_INFO_UPDATED"
internal const val ACTION_PROFILE_PHOTO_UPDATED = "com.google.android.mdi.sync.profile.PROFILE_PHOTO_UPDATED"
internal const val EXTRA_ACCOUNT_INDEX = "account_index"

internal const val OWNER_USER_TYPE_WORKSPACE = 4
internal const val OWNER_USER_TYPE_CHILD = 7
internal const val OWNER_USER_TYPE_GOOGLE_ONE = 10

private const val MAX_PHOTO_BYTES = 8 * 1024 * 1024
private const val MAX_DECODED_DIMENSION_PX = 1024
private const val HTTP_CONNECT_TIMEOUT_MS = 15_000
private const val HTTP_READ_TIMEOUT_MS = 15_000

internal class MdiSyncException(
    val statusCode: Int,
    override val message: String,
    cause: Throwable? = null
) : Exception(message, cause)

internal data class OwnerProfileSnapshot(
    val gaiaId: String?,
    val displayName: String?,
    val givenName: String?,
    val familyName: String?,
    val avatarUrl: String?,
    val isDasher: Boolean = false,
    val dasherDomain: String? = null,
    val ownerUserTypes: List<Int> = emptyList()
)

internal interface MdiProfileDataSource {
    /**
     * Fetches the full stock [MdiGetPeopleResponse] via `InternalPeopleService/GetPeople` when
     * available (providing authoritative `is_default`, `photo_token`, `owner_user_type`, and
     * `age_range`), returning null to fall back to [fetchProfile].
     */
    @Throws(IOException::class, MdiSyncException::class)
    fun fetchGetPeopleResponse(context: Context, account: Account): MdiGetPeopleResponse? = null

    /**
     * Refreshes remote userinfo and returns the latest owner snapshot.
     * Throws [MdiSyncException] or [IOException] on auth/network failure instead of returning null.
     */
    @Throws(IOException::class, MdiSyncException::class)
    fun fetchProfile(context: Context, account: Account): OwnerProfileSnapshot?

    /** Reads the already-cached owner snapshot without network, if any. */
    fun readCachedProfile(context: Context, account: Account): OwnerProfileSnapshot?

    /** Downloads photo bytes from [url], throwing [IOException] on transport error. */
    @Throws(IOException::class)
    fun downloadPhoto(url: String): ByteArray

    /** Reads already-cached photo bytes from PeopleManager cache, if any. */
    fun readCachedPhoto(context: Context, account: Account): ByteArray?
}

internal object DefaultMdiProfileDataSource : MdiProfileDataSource {
    @Throws(IOException::class, MdiSyncException::class)
    override fun fetchGetPeopleResponse(context: Context, account: Account): MdiGetPeopleResponse? {
        return try {
            val response = InternalPeopleGrpcClient.getPeopleMe(context, account)
            if (response.person_response.any { it.person != null }) {
                response
            } else {
                null
            }
        } catch (e: MdiSyncException) {
            Log.d(TAG, "People gRPC GetPeople unavailable (status=${e.statusCode}), falling back to userinfo")
            null
        }
    }

    @Throws(IOException::class, MdiSyncException::class)
    override fun fetchProfile(context: Context, account: Account): OwnerProfileSnapshot? {
        try {
            PeopleManager.loadUserInfoStrict(context, account)
        } catch (e: NotOkayException) {
            // Only map client/auth errors to AUTH_ERROR (38003); 5xx / 429 server failures are transient NETWORK_ERROR (7).
            if (e.httpStatus >= 500 || e.httpStatus == 429) {
                throw MdiSyncException(CommonStatusCodes.NETWORK_ERROR, "Sync failed with a network error!", e)
            }
            throw MdiSyncException(MDI_STATUS_AUTH_ERROR, "Sync failed with an authentication error!", e)
        } catch (e: IOException) {
            throw MdiSyncException(CommonStatusCodes.NETWORK_ERROR, "Sync failed with a network error!", e)
        }
        return readCachedProfile(context, account)
    }

    override fun readCachedProfile(context: Context, account: Account): OwnerProfileSnapshot? {
        val profile = PeopleManager.getOwnerProfile(context, account.name) ?: return null
        val dasherDomain = profile.dasherDomain?.takeIf { it.isNotBlank() }
        val isDasher = profile.isDasher || dasherDomain != null
        val services = runCatching {
            AccountManager.get(context).getUserData(account, "services")
        }.getOrNull()
        val ownerTypes = MdiProfileSyncManager.deriveOwnerUserTypes(isDasher, dasherDomain, services)
        return OwnerProfileSnapshot(
            gaiaId = profile.gaiaId?.takeIf { it.isNotBlank() },
            displayName = profile.displayName?.takeIf { it.isNotBlank() },
            givenName = profile.givenName?.takeIf { it.isNotBlank() },
            familyName = profile.familyName?.takeIf { it.isNotBlank() },
            avatarUrl = profile.avatarUrl?.takeIf { it.isNotBlank() },
            isDasher = isDasher,
            dasherDomain = dasherDomain,
            ownerUserTypes = ownerTypes
        )
    }

    @Throws(IOException::class)
    override fun downloadPhoto(url: String): ByteArray {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = HTTP_CONNECT_TIMEOUT_MS
        conn.readTimeout = HTTP_READ_TIMEOUT_MS
        conn.instanceFollowRedirects = true
        conn.doInput = true
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IOException("HTTP $code downloading profile photo")
            }
            return conn.inputStream.use { readBounded(it, MAX_PHOTO_BYTES) }
        } finally {
            conn.disconnect()
        }
    }

    override fun readCachedPhoto(context: Context, account: Account): ByteArray? {
        val cached = PeopleManager.getOwnerAvatarFile(context, account.name, false) ?: return null
        if (!cached.isFile || cached.length() <= 0L || cached.length() > MAX_PHOTO_BYTES) return null
        return runCatching { cached.readBytes() }.getOrNull()
    }

    private fun readBounded(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) {
                throw IOException("Profile photo exceeds $maxBytes bytes")
            }
            out.write(buf, 0, n)
        }
        if (total == 0) {
            throw IOException("Empty profile photo response")
        }
        return out.toByteArray()
    }
}

/**
 * Synchronizes Google account profile metadata and multi-resolution avatars into GMS MobStore
 * (`/managed/mdisync/<account>/profilesync/public/profile_info.pb` and sized photo files)
 * matching stock GMS 26.11.36 (`gbtz` / `gbsx` / `gbsf`), including People gRPC reads and
 * write mutations (`UpdatePerson`, `UpdatePersonPhoto`).
 */
object MdiProfileSyncManager {
    private data class InFlightSync(
        val startedAtMillis: Long,
        val future: CompletableFuture<MdiGetPeopleResponse>
    )

    private data class DecodedPhoto(
        val rawBytes: ByteArray,
        val bitmap: Bitmap,
        val isFullResolution: Boolean
    )

    private val accountLocks = ConcurrentHashMap<String, ReentrantLock>()
    private val inFlightSyncs = ConcurrentHashMap<String, InFlightSync>()
    private val backgroundExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "microg-mdi-profile-sync").apply { isDaemon = true }
    }

    // Matches stock GMS 26.11.36 gbsx.a(0..5) dimension resources:
    // 0: 32dp, 1: 48dp, 2: 64dp, 3: 120dp, 4: 96px, 5: 240dp.
    private val SIZE_DIPS = floatArrayOf(32f, 48f, 64f, 120f, -96f, 240f)
    private val FIFE_HOSTS = setOf("googleusercontent.com", "ggpht.com")
    private val FIFE_SIZE_SUFFIX = Regex("=[^/?#]+$")
    private val FIFE_PATH_SIZE_SEGMENT = Regex("/s\\d+(?:-[a-z0-9-]+)*/(?=[^/]+$)")

    internal fun deriveOwnerUserTypes(
        isDasher: Boolean,
        dasherDomain: String?,
        servicesCsv: String?
    ): List<Int> {
        val serviceTokens = servicesCsv
            ?.split(',')
            ?.map { it.trim().lowercase() }
            ?.filter { it.isNotEmpty() }
            ?.toSet()
            .orEmpty()
        val types = ArrayList<Int>(3)
        if (isDasher || !dasherDomain.isNullOrBlank() || "hosted" in serviceTokens || "dasher" in serviceTokens) {
            types.add(OWNER_USER_TYPE_WORKSPACE)
        }
        if ("uca" in serviceTokens || "usm" in serviceTokens) {
            types.add(OWNER_USER_TYPE_CHILD)
        }
        if ("googleone" in serviceTokens || "g1" in serviceTokens) {
            types.add(OWNER_USER_TYPE_GOOGLE_ONE)
        }
        return types
    }

    internal fun photoPixelSizes(context: Context): IntArray {
        val dm = context.resources?.displayMetrics
        return IntArray(SIZE_DIPS.size) { idx ->
            val spec = SIZE_DIPS[idx]
            if (spec < 0f) {
                (-spec).roundToInt()
            } else if (dm != null) {
                TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, spec, dm).roundToInt().coerceAtLeast(32)
            } else {
                (spec * 2f).roundToInt()
            }
        }
    }

    internal fun buildSizedPhotoUrl(rawUrl: String, pixelSize: Int): String {
        val uri = runCatching { Uri.parse(rawUrl) }.getOrNull()
        val host = uri?.host?.lowercase()
        val isFife = host != null && FIFE_HOSTS.any { host == it || host.endsWith(".$it") }
        if (isFife) {
            val cleaned = rawUrl.substringBefore('?')
            return when {
                FIFE_SIZE_SUFFIX.containsMatchIn(cleaned) ->
                    FIFE_SIZE_SUFFIX.replace(cleaned, "=s${pixelSize}-c")
                FIFE_PATH_SIZE_SEGMENT.containsMatchIn(cleaned) ->
                    FIFE_PATH_SIZE_SEGMENT.replace(cleaned, "/s${pixelSize}-c/")
                else ->
                    "$cleaned=s${pixelSize}-c"
            }
        }
        val sep = if (rawUrl.contains('?')) '&' else '?'
        return "$rawUrl${sep}sz=$pixelSize"
    }

    /**
     * Returns the pre-scaled MobStore avatar file matching legacy `People.AvatarSize` (`0..5`),
     * or null if not yet cached.
     */
    @JvmStatic
    fun getStoredPhotoFileForSize(context: Context, accountName: String?, size: Int): File? {
        if (accountName.isNullOrBlank()) return null
        val account = Account(accountName, AuthConstants.DEFAULT_ACCOUNT_TYPE)
        if (!DeviceAccount.mayShow(context, account)) return null
        val uris = readStoredProfileInfo(context, account)?.photo_uris ?: return null
        val uriStr = when (size) {
            0 -> uris.tiny_photo_uri
            1 -> uris.small_photo_uri
            2 -> uris.medium_photo_uri
            3 -> uris.large_photo_uri
            4 -> uris.thumbnail_photo_uri
            5 -> uris.x_large_photo_uri
            else -> uris.medium_photo_uri ?: uris.large_photo_uri
        } ?: return null
        val fileName = runCatching { Uri.parse(uriStr).lastPathSegment }.getOrNull() ?: return null
        if (!fileName.startsWith("photo_") || !fileName.endsWith(".img")) return null
        val file = MobStoreUriResolver.profilePhotoFile(context, account, fileName)
        return file.takeIf { it.isFile && it.length() > 0L }
    }

    @JvmStatic
    fun syncAccountAsync(context: Context, account: Account?) {
        dispatchBackgroundSync(context, account, refreshRemote = true, maxAgeMillis = 0L)
    }

    @JvmStatic
    fun syncAccountByNameAsync(context: Context, accountName: String?) {
        if (accountName.isNullOrBlank()) return
        dispatchBackgroundSync(context, Account(accountName, AuthConstants.DEFAULT_ACCOUNT_TYPE), refreshRemote = true, maxAgeMillis = 0L)
    }

    @JvmStatic
    fun syncAccountWithFreshnessAsync(context: Context, accountName: String?, maxAgeMillis: Long) {
        if (accountName.isNullOrBlank()) return
        dispatchBackgroundSync(
            context,
            Account(accountName, AuthConstants.DEFAULT_ACCOUNT_TYPE),
            refreshRemote = true,
            maxAgeMillis = maxAgeMillis.coerceAtLeast(0L)
        )
    }

    @JvmStatic
    fun syncAccountFromCacheAsync(context: Context, account: Account?) {
        dispatchBackgroundSync(context, account, refreshRemote = false, maxAgeMillis = 0L)
    }

    @JvmStatic
    fun syncAccountFromCacheByNameAsync(context: Context, accountName: String?) {
        if (accountName.isNullOrBlank()) return
        dispatchBackgroundSync(context, Account(accountName, AuthConstants.DEFAULT_ACCOUNT_TYPE), refreshRemote = false, maxAgeMillis = 0L)
    }

    private fun dispatchBackgroundSync(
        context: Context,
        account: Account?,
        refreshRemote: Boolean,
        maxAgeMillis: Long
    ) {
        if (account == null || account.type != AuthConstants.DEFAULT_ACCOUNT_TYPE) return
        val appContext = context.applicationContext ?: context
        if (!DeviceAccount.mayShow(appContext, account)) return
        if (!isMainProcess(appContext)) {
            val intent = Intent(appContext, MdiProfileInternalSyncReceiver::class.java).apply {
                action = MdiProfileInternalSyncReceiver.ACTION_INTERNAL_PROFILE_SYNC
                putExtra(MdiProfileInternalSyncReceiver.EXTRA_ACCOUNT_NAME, account.name)
                putExtra(MdiProfileInternalSyncReceiver.EXTRA_ACCOUNT_TYPE, account.type)
                putExtra(MdiProfileInternalSyncReceiver.EXTRA_REFRESH_REMOTE, refreshRemote)
                putExtra(MdiProfileInternalSyncReceiver.EXTRA_MAX_AGE_MILLIS, maxAgeMillis)
            }
            appContext.sendBroadcast(intent)
            return
        }
        executeBackgroundSyncInCurrentProcess(appContext, account, refreshRemote, maxAgeMillis, onComplete = null)
    }

    internal fun executeBackgroundSyncInCurrentProcess(
        context: Context,
        account: Account,
        refreshRemote: Boolean,
        maxAgeMillis: Long = 0L,
        onComplete: (() -> Unit)? = null
    ) {
        val appContext = context.applicationContext ?: context
        if (refreshRemote) {
            // Coalesce burst background triggers (e.g. multiple sgbe_update_profile pushes on reconnect
            // or repeated legacy requestSync calls) through the per-account in-flight future.
            val now = System.currentTimeMillis()
            val minFreshness = if (maxAgeMillis > 0L) (now - maxAgeMillis).coerceAtLeast(1L) else now
            syncAccountFuture(
                context = appContext,
                account = account,
                executor = backgroundExecutor,
                minFreshnessMillis = minFreshness,
                refreshRemote = true
            ).whenComplete { _, err ->
                if (err != null) {
                    Log.w(TAG, "Background MDI profile sync failed", err)
                }
                onComplete?.invoke()
            }
            return
        }
        backgroundExecutor.execute {
            try {
                if (DeviceAccount.mayShow(appContext, account)) {
                    syncAccount(appContext, account, refreshRemote = false)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Background MDI profile sync failed", t)
            } finally {
                onComplete?.invoke()
            }
        }
    }

    internal fun isMainProcess(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 28) {
            val processName = runCatching { Application.getProcessName() }.getOrNull()
            if (!processName.isNullOrEmpty()) {
                return processName == context.packageName
            }
        }
        return true
    }

    @JvmStatic
    fun cleanupRemovedAccountsAsync(context: Context) {
        cleanupRemovedAccountsAsync(context, onComplete = null)
    }

    internal fun cleanupRemovedAccountsAsync(context: Context, onComplete: (() -> Unit)?) {
        val appContext = context.applicationContext ?: context
        backgroundExecutor.execute {
            try {
                cleanupRemovedAccounts(appContext)
            } catch (t: Throwable) {
                Log.w(TAG, "Failed cleaning up removed MDI profile caches", t)
            } finally {
                onComplete?.invoke()
            }
        }
    }

    /**
     * Executes `OPERATION_PROFILE_UPDATE_PERSON_ME` (op 2): forwards the client's
     * `UpdatePersonRequest` bytes to `InternalPeopleService/UpdatePerson`, updates `profile_info.pb`,
     * photos, legacy People DB, broadcasts and legacy listeners, and returns the exact raw
     * `UpdatePersonResponse` bytes (`{1: PersonResponse}`).
     */
    @Throws(MdiSyncException::class)
    internal fun updatePersonMe(
        context: Context,
        account: Account,
        requestBytes: ByteArray,
        clock: () -> Long = { System.currentTimeMillis() },
        rpcClient: MdiPeopleRpcClient = InternalPeopleGrpcClient,
        dataSource: MdiProfileDataSource = DefaultMdiProfileDataSource,
        visibleAccountsProvider: (Context) -> Array<Account> = { ctx ->
            DeviceAccount.visible(ctx, AccountManager.get(ctx).accounts)
        },
        broadcastSender: (Context, Intent) -> Unit = { ctx, intent -> ctx.sendBroadcast(intent) },
        syncPeopleDb: Boolean = true
    ): ByteArray {
        validateAndLoadVisibleAccounts(context, account, visibleAccountsProvider)
        val lockKey = MobStoreUriResolver.accountDirName(account)
        val lock = accountLocks.computeIfAbsent(lockKey) { ReentrantLock() }
        var legacyScopes = 0
        val encoded = lock.withLock {
            val visibleAccounts = validateAndLoadVisibleAccounts(context, account, visibleAccountsProvider)
            val updateResponse = rpcClient.updatePerson(context, account, requestBytes)
            val personResp = updateResponse.person_response
            if (personResp != null) {
                val getPeople = MdiGetPeopleResponse(person_response = listOf(personResp))
                try {
                    legacyScopes = persistGetPeopleResponseLocked(
                        context = context,
                        account = account,
                        remoteResponse = getPeople,
                        clock = clock,
                        dataSource = dataSource,
                        visibleAccounts = visibleAccounts,
                        broadcastSender = broadcastSender,
                        syncPeopleDb = syncPeopleDb
                    ).legacyScopes
                } catch (t: Throwable) {
                    // Server mutation already succeeded; return the response rather than prompting a duplicate retry.
                    Log.w(TAG, "Local profile persist failed after UpdatePerson succeeded", t)
                }
            }
            updateResponse.encode()
        }
        if (legacyScopes != 0) {
            PeopleServiceImpl.notifyDataChanged(account.name, legacyScopes)
        }
        return encoded
    }

    /**
     * Executes `OPERATION_PROFILE_UPDATE_PHOTO_ME` (op 3): forwards the client's
     * `UpdatePersonPhotoRequest` bytes to `InternalPeopleService/UpdatePersonPhoto`, updates
     * `profile_info.pb`, all 6 photo files, legacy People DB, broadcasts and legacy listeners,
     * and returns the exact raw `UpdatePersonPhotoResponse` bytes (`{1: url, 2: token, 3: PersonResponse}`).
     */
    @Throws(MdiSyncException::class)
    internal fun updatePhotoMe(
        context: Context,
        account: Account,
        requestBytes: ByteArray,
        clock: () -> Long = { System.currentTimeMillis() },
        rpcClient: MdiPeopleRpcClient = InternalPeopleGrpcClient,
        dataSource: MdiProfileDataSource = DefaultMdiProfileDataSource,
        visibleAccountsProvider: (Context) -> Array<Account> = { ctx ->
            DeviceAccount.visible(ctx, AccountManager.get(ctx).accounts)
        },
        broadcastSender: (Context, Intent) -> Unit = { ctx, intent -> ctx.sendBroadcast(intent) },
        syncPeopleDb: Boolean = true
    ): ByteArray {
        validateAndLoadVisibleAccounts(context, account, visibleAccountsProvider)
        val lockKey = MobStoreUriResolver.accountDirName(account)
        val lock = accountLocks.computeIfAbsent(lockKey) { ReentrantLock() }
        var legacyScopes = 0
        val encoded = lock.withLock {
            val visibleAccounts = validateAndLoadVisibleAccounts(context, account, visibleAccountsProvider)
            val updateResponse = rpcClient.updatePersonPhoto(context, account, requestBytes)
            val personResp = updateResponse.person_response
            if (personResp != null) {
                val getPeople = MdiGetPeopleResponse(person_response = listOf(personResp))
                try {
                    legacyScopes = persistGetPeopleResponseLocked(
                        context = context,
                        account = account,
                        remoteResponse = getPeople,
                        clock = clock,
                        dataSource = dataSource,
                        visibleAccounts = visibleAccounts,
                        broadcastSender = broadcastSender,
                        syncPeopleDb = syncPeopleDb
                    ).legacyScopes
                } catch (t: Throwable) {
                    // Server mutation already succeeded; return the response rather than prompting a duplicate upload.
                    Log.w(TAG, "Local profile persist failed after UpdatePersonPhoto succeeded", t)
                }
            }
            updateResponse.encode()
        }
        if (legacyScopes != 0) {
            PeopleServiceImpl.notifyDataChanged(account.name, legacyScopes)
        }
        return encoded
    }

    /**
     * Asynchronous, per-account coalesced entry point used by [MdiSyncServiceImpl] so multiple
     * apps requesting `PROFILE_FORCE_SYNC` for the same account share a single network fetch and
     * never park additional worker threads on the per-account lock.
     */
    internal fun syncAccountFuture(
        context: Context,
        account: Account,
        executor: Executor,
        nowMillis: Long? = null,
        minFreshnessMillis: Long = 0L,
        refreshRemote: Boolean = true,
        clock: () -> Long = { nowMillis ?: System.currentTimeMillis() },
        dataSource: MdiProfileDataSource = DefaultMdiProfileDataSource,
        visibleAccountsProvider: (Context) -> Array<Account> = { ctx ->
            DeviceAccount.visible(ctx, AccountManager.get(ctx).accounts)
        },
        broadcastSender: (Context, Intent) -> Unit = { ctx, intent -> ctx.sendBroadcast(intent) }
    ): CompletableFuture<MdiGetPeopleResponse> {
        try {
            validateAndLoadVisibleAccounts(context, account, visibleAccountsProvider)
        } catch (e: MdiSyncException) {
            return failedFuture(e)
        }

        if (minFreshnessMillis > 0L) {
            val fresh = freshStoredResponseIfValid(context, account, minFreshnessMillis)
            if (fresh != null) {
                return CompletableFuture.completedFuture(fresh)
            }
        }

        val lockKey = MobStoreUriResolver.accountDirName(account)
        val requestWallMillis = clock()
        var shouldLaunch = false
        val entry = inFlightSyncs.compute(lockKey) { _, existing ->
            // An already in-flight sync will stamp last_sync_time upon completion, so any caller
            // requesting freshness up to the current wall clock can safely coalesce onto it.
            if (existing != null && !existing.future.isDone && (minFreshnessMillis <= 0L || minFreshnessMillis <= requestWallMillis + 1_000L)) {
                existing
            } else {
                shouldLaunch = true
                InFlightSync(requestWallMillis, CompletableFuture())
            }
        }!!

        if (shouldLaunch) {
            try {
                executor.execute {
                    try {
                        val response = syncAccountWithLock(
                            context = context,
                            account = account,
                            lockKey = lockKey,
                            clock = clock,
                            minFreshnessMillis = minFreshnessMillis,
                            refreshRemote = refreshRemote,
                            dataSource = dataSource,
                            visibleAccountsProvider = visibleAccountsProvider,
                            broadcastSender = broadcastSender
                        )
                        entry.future.complete(response)
                    } catch (t: Throwable) {
                        entry.future.completeExceptionally(t)
                    } finally {
                        inFlightSyncs.remove(lockKey, entry)
                    }
                }
            } catch (t: Throwable) {
                inFlightSyncs.remove(lockKey, entry)
                entry.future.completeExceptionally(t)
            }
        }
        return entry.future
    }

    /**
     * Synchronizes [account] into MobStore storage and returns the serialized [MdiGetPeopleResponse]
     * bytes (returned directly in `SyncResult.data` by `MdiSyncService` for `PROFILE_FORCE_SYNC`).
     */
    @Throws(MdiSyncException::class)
    internal fun syncAccount(
        context: Context,
        account: Account,
        nowMillis: Long? = null,
        minFreshnessMillis: Long = 0L,
        refreshRemote: Boolean = true,
        clock: () -> Long = { nowMillis ?: System.currentTimeMillis() },
        dataSource: MdiProfileDataSource = DefaultMdiProfileDataSource,
        visibleAccountsProvider: (Context) -> Array<Account> = { ctx ->
            DeviceAccount.visible(ctx, AccountManager.get(ctx).accounts)
        },
        broadcastSender: (Context, Intent) -> Unit = { ctx, intent -> ctx.sendBroadcast(intent) }
    ): MdiGetPeopleResponse {
        validateAndLoadVisibleAccounts(context, account, visibleAccountsProvider)
        val lockKey = MobStoreUriResolver.accountDirName(account)
        return syncAccountWithLock(
            context = context,
            account = account,
            lockKey = lockKey,
            clock = clock,
            minFreshnessMillis = minFreshnessMillis,
            refreshRemote = refreshRemote,
            dataSource = dataSource,
            visibleAccountsProvider = visibleAccountsProvider,
            broadcastSender = broadcastSender
        )
    }

    @Throws(MdiSyncException::class)
    private fun validateAndLoadVisibleAccounts(
        context: Context,
        account: Account,
        visibleAccountsProvider: (Context) -> Array<Account>
    ): Array<Account> {
        if (account.type != AuthConstants.DEFAULT_ACCOUNT_TYPE || account.name.isBlank()) {
            throw MdiSyncException(MDI_STATUS_AUTH_ERROR, "Sync failed with an authentication error!")
        }
        if (!DeviceAccount.mayShow(context, account)) {
            throw MdiSyncException(MDI_STATUS_AUTH_ERROR, "Sync failed with an authentication error!")
        }
        val visibleAccounts = visibleAccountsProvider(context)
        if (visibleAccounts.none { it == account }) {
            throw MdiSyncException(MDI_STATUS_AUTH_ERROR, "Account not found for sync")
        }
        return visibleAccounts
    }

    private data class PersistResult(
        val response: MdiGetPeopleResponse,
        val legacyScopes: Int
    )

    private fun syncAccountWithLock(
        context: Context,
        account: Account,
        lockKey: String,
        clock: () -> Long,
        minFreshnessMillis: Long,
        refreshRemote: Boolean,
        dataSource: MdiProfileDataSource,
        visibleAccountsProvider: (Context) -> Array<Account>,
        broadcastSender: (Context, Intent) -> Unit
    ): MdiGetPeopleResponse {
        val lock = accountLocks.computeIfAbsent(lockKey) { ReentrantLock() }
        val result = lock.withLock {
            // Re-validate inside the per-account lock so a concurrent account removal cannot
            // be undone by a queued sync recreating the directory.
            val visibleAccounts = validateAndLoadVisibleAccounts(context, account, visibleAccountsProvider)
            syncAccountLocked(
                context = context,
                account = account,
                clock = clock,
                minFreshnessMillis = minFreshnessMillis,
                refreshRemote = refreshRemote,
                dataSource = dataSource,
                visibleAccounts = visibleAccounts,
                broadcastSender = broadcastSender
            )
        }
        if (result.legacyScopes != 0) {
            PeopleServiceImpl.notifyDataChanged(account.name, result.legacyScopes)
        }
        return result.response
    }

    private fun syncAccountLocked(
        context: Context,
        account: Account,
        clock: () -> Long,
        minFreshnessMillis: Long,
        refreshRemote: Boolean,
        dataSource: MdiProfileDataSource,
        visibleAccounts: Array<Account>,
        broadcastSender: (Context, Intent) -> Unit
    ): PersistResult {
        val oldProfile = readStoredProfileInfo(context, account)
        if (minFreshnessMillis > 0L) {
            val fresh = freshStoredResponseIfValid(context, account, minFreshnessMillis, oldProfile)
            if (fresh != null) {
                return PersistResult(fresh, legacyScopes = 0)
            }
        }

        // Prefer stock InternalPeopleService/GetPeople when doing a remote refresh (gives exact
        // is_default, photo_token, owner_user_type, and age_range); fall back cleanly to userinfo.
        if (refreshRemote) {
            val grpcResponse = try {
                dataSource.fetchGetPeopleResponse(context, account)
            } catch (e: MdiSyncException) {
                Log.d(TAG, "GetPeople gRPC failed (${e.statusCode}), falling back to userinfo")
                null
            } catch (e: IOException) {
                Log.d(TAG, "GetPeople gRPC IO error, falling back to userinfo: ${e.message}")
                null
            }
            if (grpcResponse != null) {
                return persistGetPeopleResponseLocked(
                    context = context,
                    account = account,
                    remoteResponse = grpcResponse,
                    clock = clock,
                    dataSource = dataSource,
                    visibleAccounts = visibleAccounts,
                    broadcastSender = broadcastSender,
                    syncPeopleDb = dataSource === DefaultMdiProfileDataSource
                )
            }
        }

        val snapshot = try {
            if (refreshRemote) {
                dataSource.fetchProfile(context, account)
            } else {
                dataSource.readCachedProfile(context, account)
                    ?: dataSource.fetchProfile(context, account)
            }
        } catch (e: MdiSyncException) {
            throw e
        } catch (e: IOException) {
            throw MdiSyncException(CommonStatusCodes.NETWORK_ERROR, "Sync failed with a network error!", e)
        } ?: throw MdiSyncException(CommonStatusCodes.NETWORK_ERROR, "Profile metadata unavailable")

        val baseResponse = mergeWithPriorRichFields(
            buildGetPeopleResponse(snapshot, snapshot.avatarUrl, photoToken = null),
            oldProfile?.get_people_response
        )
        return persistGetPeopleResponseLocked(
            context = context,
            account = account,
            remoteResponse = baseResponse,
            clock = clock,
            dataSource = dataSource,
            visibleAccounts = visibleAccounts,
            broadcastSender = broadcastSender,
            syncPeopleDb = false
        )
    }

    private fun persistGetPeopleResponseLocked(
        context: Context,
        account: Account,
        remoteResponse: MdiGetPeopleResponse,
        clock: () -> Long,
        dataSource: MdiProfileDataSource,
        visibleAccounts: Array<Account>,
        broadcastSender: (Context, Intent) -> Unit,
        syncPeopleDb: Boolean
    ): PersistResult {
        val oldProfile = readStoredProfileInfo(context, account)
        val sizes = photoPixelSizes(context)
        val oldPhoto = extractPrimaryPhoto(oldProfile?.get_people_response)
        val oldPhotoUris = oldProfile?.photo_uris
        val oldPhotoFileNames = if (oldPhotoUris != null) validStoredPhotoFileNames(context, account, oldPhotoUris) else null
        val oldPhotosIntact = oldPhotoUris != null && oldPhotoFileNames != null
        val oldPhotosAreFullRes = oldPhotosIntact && oldPhotoFileNames!!.none { it.startsWith("photo_lowres_") }

        val incomingPhoto = extractPrimaryPhoto(remoteResponse)
        val avatarUrl = incomingPhoto?.url?.takeIf { it.isNotBlank() }
        val incomingToken = incomingPhoto?.photo_token?.takeIf { it.isNotBlank() }

        var photoUris: MdiProfilePhotoUris? = null
        var effectivePhotoUrl: String? = avatarUrl
        var effectivePhotoToken: String? = incomingToken
        val keptPhotoFiles = HashSet<String>()
        // Delayed old-photo deletion: keep the previous generation's 6 files alongside the new set
        // so apps holding cached MobStore photo URIs mid-rotation never hit 33500.
        if (oldPhotoFileNames != null) {
            keptPhotoFiles.addAll(oldPhotoFileNames)
        }

        if (!avatarUrl.isNullOrBlank()) {
            val samePhoto = avatarUrl == oldPhoto?.url &&
                (incomingToken == null || incomingToken == oldPhoto?.photo_token)
            if (oldPhotosAreFullRes && samePhoto) {
                photoUris = oldPhotoUris
                effectivePhotoToken = incomingToken ?: oldPhoto?.photo_token
                effectivePhotoUrl = oldPhoto?.url
            } else {
                val decodedPhoto = downloadAndDecodePhoto(context, account, avatarUrl, sizes, dataSource)
                if (decodedPhoto != null) {
                    val photoBytes = decodedPhoto.rawBytes
                    val decoded = decodedPhoto.bitmap
                    val prefix = if (decodedPhoto.isFullResolution) "photo_" else "photo_lowres_"
                    try {
                        val hash8 = sha256Prefix(photoBytes, 8)
                        effectivePhotoToken = incomingToken ?: hash8
                        effectivePhotoUrl = avatarUrl
                        val publicDir = MobStoreUriResolver.profilePublicDir(context, account)
                        if (!publicDir.exists() && !publicDir.mkdirs()) {
                            throw MdiSyncException(CommonStatusCodes.INTERNAL_ERROR, "Unable to create MDI profile directory")
                        }
                        val uriList = ArrayList<String>(sizes.size)
                        for (idx in sizes.indices) {
                            val fileName = "${prefix}${hash8}_${idx}.img"
                            keptPhotoFiles.add(fileName)
                            val targetFile = MobStoreUriResolver.profilePhotoFile(context, account, fileName)
                            if (!targetFile.isFile || targetFile.length() == 0L) {
                                val bytesToWrite = encodeScaledBitmap(decoded, sizes[idx]) ?: photoBytes
                                writeFileAtomically(targetFile, bytesToWrite)
                            }
                            uriList.add(MobStoreUriResolver.buildMdiProfilePhotoUri(account, fileName).toString())
                        }
                        photoUris = MdiProfilePhotoUris(
                            tiny_photo_uri = uriList[0],
                            small_photo_uri = uriList[1],
                            medium_photo_uri = uriList[2],
                            large_photo_uri = uriList[3],
                            thumbnail_photo_uri = uriList[4],
                            x_large_photo_uri = uriList[5]
                        )
                    } finally {
                        decoded.recycle()
                    }
                } else if (oldPhotosIntact) {
                    // Photo download/decode failed, so preserve the existing stored avatar and keep
                    // oldPhoto.url so a future sync retries the new avatarUrl.
                    photoUris = oldPhotoUris
                    effectivePhotoToken = oldPhoto?.photo_token
                    effectivePhotoUrl = oldPhoto?.url
                } else {
                    // Matches stock GMS gbtz.d ("Photo download failed!"): still persist name and
                    // Photo.url with photo_uris = null so a bad photo never blocks the user's name.
                    effectivePhotoUrl = avatarUrl
                    effectivePhotoToken = incomingToken
                    photoUris = null
                }
            }
        }

        val finalResponse = applyEffectivePhotoToResponse(remoteResponse, effectivePhotoUrl, effectivePhotoToken)
        if (syncPeopleDb) {
            syncLegacyPeopleDb(context, account, finalResponse)
        }

        // Stamp last_sync_time after fetch + photo download complete (matches stock GMS gbtz.c).
        val completedMillis = clock()
        val newProfile = MdiProfileInfo(
            get_people_response = finalResponse,
            photo_uris = photoUris,
            last_sync_time = MdiTimestamp(
                seconds = completedMillis / 1000L,
                nanos = ((completedMillis % 1000L) * 1_000_000L).toInt()
            )
        )

        val profileFile = MobStoreUriResolver.profileInfoFile(context, account)
        val lockFile = MobStoreUriResolver.profileInfoLockFile(context, account)
        writeProfileInfoWithLock(profileFile, lockFile, newProfile.encode())
        cleanupSupersededPhotos(MobStoreUriResolver.profilePublicDir(context, account), keptPhotoFiles)

        val infoChanged = oldProfile == null ||
            profileInfoComparisonKey(oldProfile.get_people_response) != profileInfoComparisonKey(newProfile.get_people_response)
        val photoChanged = oldProfile == null || oldProfile.photo_uris != newProfile.photo_uris
        val accountIndex = visibleAccounts.indexOf(account)
        if (accountIndex >= 0) {
            if (infoChanged) {
                broadcastSender(
                    context,
                    Intent(ACTION_PROFILE_INFO_UPDATED).putExtra(EXTRA_ACCOUNT_INDEX, accountIndex)
                )
            }
            if (photoChanged) {
                broadcastSender(
                    context,
                    Intent(ACTION_PROFILE_PHOTO_UPDATED).putExtra(EXTRA_ACCOUNT_INDEX, accountIndex)
                )
            }
        }
        var legacyScopes = 0
        if (infoChanged) legacyScopes = legacyScopes or PeopleServiceImpl.DATA_CHANGED_SCOPE_OWNERS
        if (photoChanged) legacyScopes = legacyScopes or PeopleServiceImpl.DATA_CHANGED_SCOPE_AVATARS
        return PersistResult(finalResponse, legacyScopes)
    }

    /**
     * Compares only modeled non-photo profile fields (matches stock GMS `gbtz.i`/`l` stripping photos
     * and volatile metadata) so photo-only or server-metadata updates do not emit spurious
     * `PROFILE_INFO_UPDATED` broadcasts.
     */
    private fun profileInfoComparisonKey(response: MdiGetPeopleResponse?): MdiPerson? {
        val person = response?.person_response?.firstOrNull()?.person ?: return null
        return MdiPerson(
            person_id = person.person_id,
            name = person.name.map {
                MdiPersonName(
                    metadata = it.metadata?.let { m -> MdiFieldMetadata(primary = m.primary) },
                    display_name = it.display_name,
                    given_name = it.given_name,
                    family_name = it.family_name,
                    unknownFields = ByteString.EMPTY
                )
            },
            photo = emptyList(),
            read_only_profile_info = person.read_only_profile_info.map {
                MdiReadOnlyProfileInfo(
                    owner_id = it.owner_id,
                    owner_user_type = it.owner_user_type,
                    unknownFields = ByteString.EMPTY
                )
            },
            age_range = person.age_range.map {
                it.copy(
                    metadata = it.metadata?.let { m -> MdiFieldMetadata(primary = m.primary) },
                    unknownFields = ByteString.EMPTY
                )
            },
            unknownFields = ByteString.EMPTY
        )
    }

    /**
     * When building a fallback or cache-only profile from `userinfo` (e.g. `updateOwnerAvatar`),
     * preserve rich `GetPeople` fields (`age_range`, `owner_user_type`, `is_default` when URL
     * matches, and server-provided unknown fields) so cache-only refreshes never downgrade a
     * previously synced `GetPeople` record.
     */
    private fun mergeWithPriorRichFields(
        candidate: MdiGetPeopleResponse,
        prior: MdiGetPeopleResponse?
    ): MdiGetPeopleResponse {
        val priorPerson = prior?.person_response?.firstOrNull()?.person ?: return candidate
        val candResp = candidate.person_response.firstOrNull() ?: return candidate
        val candPerson = candResp.person ?: return candidate
        val mergedProfileInfo = if (candPerson.read_only_profile_info.firstOrNull()?.owner_user_type.isNullOrEmpty() &&
            priorPerson.read_only_profile_info.isNotEmpty()
        ) {
            priorPerson.read_only_profile_info
        } else {
            candPerson.read_only_profile_info
        }
        val mergedAgeRange = candPerson.age_range.ifEmpty { priorPerson.age_range }
        val candPhoto = candPerson.photo.firstOrNull()
        val priorPhoto = extractPrimaryPhoto(prior)
        val mergedPhotos = if (candPhoto != null && priorPhoto != null &&
            sameBasePhotoUrl(candPhoto.url, priorPhoto.url)
        ) {
            listOf(
                candPhoto.copy(
                    is_default = priorPhoto.is_default,
                    photo_token = candPhoto.photo_token ?: priorPhoto.photo_token
                )
            )
        } else {
            candPerson.photo
        }
        val mergedPerson = candPerson.copy(
            photo = mergedPhotos,
            read_only_profile_info = mergedProfileInfo,
            age_range = mergedAgeRange,
            unknownFields = priorPerson.unknownFields
        )
        return candidate.copy(
            person_response = listOf(candResp.copy(person = mergedPerson))
        )
    }

    private fun sameBasePhotoUrl(a: String?, b: String?): Boolean {
        if (a.isNullOrBlank() || b.isNullOrBlank()) return false
        if (a == b) return true
        val stripSuffix = { u: String -> u.substringBefore('?').substringBefore('=') }
        return stripSuffix(a) == stripSuffix(b)
    }

    private fun extractPrimaryPhoto(response: MdiGetPeopleResponse?): MdiPersonPhoto? {
        val photos = response?.person_response?.firstOrNull()?.person?.photo ?: return null
        return photos.firstOrNull { it.metadata?.primary == true } ?: photos.firstOrNull()
    }

    private fun applyEffectivePhotoToResponse(
        response: MdiGetPeopleResponse,
        effectiveUrl: String?,
        effectiveToken: String?
    ): MdiGetPeopleResponse {
        val firstResp = response.person_response.firstOrNull() ?: return response
        val person = firstResp.person ?: return response
        if (person.photo.isEmpty()) return response
        val primaryIdx = person.photo.indexOfFirst { it.metadata?.primary == true }.let { if (it >= 0) it else 0 }
        val orig = person.photo[primaryIdx]
        if (orig.url == effectiveUrl && orig.photo_token == effectiveToken) return response
        val updatedPhotos = person.photo.toMutableList()
        updatedPhotos[primaryIdx] = orig.copy(
            url = effectiveUrl,
            photo_token = effectiveToken
        )
        val updatedResponses = response.person_response.toMutableList()
        updatedResponses[0] = firstResp.copy(person = person.copy(photo = updatedPhotos))
        return response.copy(person_response = updatedResponses)
    }

    private fun syncLegacyPeopleDb(context: Context, account: Account, response: MdiGetPeopleResponse) {
        val person = response.person_response.firstOrNull()?.person ?: return
        val primaryName = person.name.firstOrNull { it.metadata?.primary == true } ?: person.name.firstOrNull()
        val primaryPhoto = extractPrimaryPhoto(response)
        val profileInfo = person.read_only_profile_info.firstOrNull()
        val gaiaId = profileInfo?.owner_id?.takeIf { it.isNotBlank() } ?: person.person_id
        val isDasher = profileInfo?.owner_user_type?.contains(OWNER_USER_TYPE_WORKSPACE) == true
        PeopleManager.upsertOwnerProfile(
            context,
            account.name,
            gaiaId,
            primaryName?.display_name,
            primaryName?.given_name,
            primaryName?.family_name,
            primaryPhoto?.url,
            isDasher,
            null
        )
    }

    private fun freshStoredResponseIfValid(
        context: Context,
        account: Account,
        minFreshnessMillis: Long,
        stored: MdiProfileInfo? = readStoredProfileInfo(context, account)
    ): MdiGetPeopleResponse? {
        val profile = stored ?: return null
        val response = profile.get_people_response ?: return null
        val ts = profile.last_sync_time ?: return null
        val storedMillis = (ts.seconds ?: 0L) * 1000L + ((ts.nanos ?: 0) / 1_000_000L)
        if (storedMillis < minFreshnessMillis) return null
        val photoUris = profile.photo_uris
        if (photoUris != null && validStoredPhotoFileNames(context, account, photoUris) == null) {
            return null
        }
        if (!MobStoreUriResolver.profileInfoLockFile(context, account).isFile) {
            return null
        }
        return response
    }

    private fun validStoredPhotoFileNames(
        context: Context,
        account: Account,
        photoUris: MdiProfilePhotoUris
    ): Set<String>? {
        val uris = listOf(
            photoUris.tiny_photo_uri,
            photoUris.small_photo_uri,
            photoUris.medium_photo_uri,
            photoUris.large_photo_uri,
            photoUris.thumbnail_photo_uri,
            photoUris.x_large_photo_uri
        )
        val fileNames = HashSet<String>(uris.size)
        for (uriStr in uris) {
            if (uriStr.isNullOrBlank()) return null
            val fileName = runCatching { Uri.parse(uriStr).lastPathSegment }.getOrNull()
            if (fileName.isNullOrBlank() || !fileName.startsWith("photo_") || !fileName.endsWith(".img")) {
                return null
            }
            val file = MobStoreUriResolver.profilePhotoFile(context, account, fileName)
            if (!file.isFile || file.length() <= 0L) return null
            fileNames.add(fileName)
        }
        return fileNames
    }

    private fun downloadAndDecodePhoto(
        context: Context,
        account: Account,
        avatarUrl: String,
        sizes: IntArray,
        dataSource: MdiProfileDataSource
    ): DecodedPhoto? {
        val maxTargetPx = min(max(sizes.maxOrNull() ?: 512, 512), 720)
        val highResUrl = buildSizedPhotoUrl(avatarUrl, maxTargetPx)
        try {
            val bytes = dataSource.downloadPhoto(highResUrl)
            decodePhotoSafely(bytes)?.let { return DecodedPhoto(bytes, it, isFullResolution = true) }
            Log.w(TAG, "High-res profile photo response was not a decodable image")
        } catch (e: IOException) {
            Log.d(TAG, "High-res photo download failed, retrying original URL: ${e.message}")
        }
        if (highResUrl != avatarUrl) {
            try {
                val bytes = dataSource.downloadPhoto(avatarUrl)
                decodePhotoSafely(bytes)?.let { return DecodedPhoto(bytes, it, isFullResolution = false) }
                Log.w(TAG, "Original profile photo response was not a decodable image")
            } catch (e: IOException) {
                Log.w(TAG, "Profile photo download failed, falling back to cached file: ${e.message}")
            }
        }
        val cached = dataSource.readCachedPhoto(context, account)
        if (cached != null && cached.isNotEmpty()) {
            decodePhotoSafely(cached)?.let { return DecodedPhoto(cached, it, isFullResolution = false) }
        }
        return null
    }

    internal fun hasKnownImageHeader(bytes: ByteArray): Boolean {
        if (bytes.size < 4) return false
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF
        val b3 = bytes[3].toInt() and 0xFF
        // JPEG: FF D8 FF
        if (b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF) return true
        // PNG: 89 50 4E 47
        if (b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47) return true
        // GIF: GIF8
        if (b0 == 0x47 && b1 == 0x49 && b2 == 0x46 && b3 == 0x38) return true
        // BMP: BM
        if (b0 == 0x42 && b1 == 0x4D) return true
        // WebP: RIFF....WEBP
        if (bytes.size >= 12 &&
            b0 == 0x52 && b1 == 0x49 && b2 == 0x46 && b3 == 0x46 &&
            bytes[8].toInt() == 0x57 && bytes[9].toInt() == 0x45 &&
            bytes[10].toInt() == 0x42 && bytes[11].toInt() == 0x50
        ) return true
        // HEIF/AVIF ISO BMFF: ....ftyp
        if (bytes.size >= 12 &&
            bytes[4].toInt() == 0x66 && bytes[5].toInt() == 0x74 &&
            bytes[6].toInt() == 0x79 && bytes[7].toInt() == 0x70
        ) return true
        return false
    }

    private fun decodePhotoSafely(bytes: ByteArray): Bitmap? {
        if (bytes.isEmpty() || !hasKnownImageHeader(bytes)) return null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sampleSize = 1
            if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                var w = bounds.outWidth
                var h = bounds.outHeight
                while (w / 2 >= MAX_DECODED_DIMENSION_PX || h / 2 >= MAX_DECODED_DIMENSION_PX) {
                    w /= 2
                    h /= 2
                    sampleSize *= 2
                }
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
            if (bitmap != null && bitmap.width > 0 && bitmap.height > 0) bitmap else null
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "OOM decoding profile photo (${bytes.size} bytes)", e)
            null
        } catch (e: RuntimeException) {
            Log.w(TAG, "Failed decoding profile photo", e)
            null
        }
    }

    internal fun encodeScaledBitmap(source: Bitmap, targetPx: Int): ByteArray? {
        if (source.width <= 0 || source.height <= 0) return null
        val maxSide = max(source.width, source.height)
        val dim = min(max(targetPx, 1), maxSide)
        val scaled = try {
            if (source.width == dim && source.height == dim) {
                source
            } else {
                val scale = min(dim.toFloat() / source.width, dim.toFloat() / source.height)
                val w = max(1, (source.width * scale).roundToInt())
                val h = max(1, (source.height * scale).roundToInt())
                Bitmap.createScaledBitmap(source, w, h, true)
            }
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "OOM scaling profile photo to ${dim}px", e)
            return null
        }
        return try {
            val out = ByteArrayOutputStream()
            val format = if (scaled.hasAlpha()) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
            val quality = if (format == Bitmap.CompressFormat.PNG) 100 else 90
            if (!scaled.compress(format, quality, out)) return null
            out.toByteArray().takeIf { it.isNotEmpty() }
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "OOM compressing profile photo", e)
            null
        } finally {
            if (scaled !== source) {
                scaled.recycle()
            }
        }
    }

    internal fun buildGetPeopleResponse(
        snapshot: OwnerProfileSnapshot,
        photoUrl: String?,
        photoToken: String?
    ): MdiGetPeopleResponse {
        val primaryMeta = MdiFieldMetadata(primary = true)
        val names = if (
            !snapshot.displayName.isNullOrBlank() ||
            !snapshot.givenName.isNullOrBlank() ||
            !snapshot.familyName.isNullOrBlank()
        ) {
            listOf(
                MdiPersonName(
                    metadata = primaryMeta,
                    display_name = snapshot.displayName,
                    given_name = snapshot.givenName,
                    family_name = snapshot.familyName
                )
            )
        } else {
            emptyList()
        }

        val photos = if (!photoUrl.isNullOrBlank()) {
            listOf(
                MdiPersonPhoto(
                    metadata = primaryMeta,
                    url = photoUrl,
                    is_default = false,
                    photo_token = photoToken
                )
            )
        } else {
            emptyList()
        }

        val effectiveOwnerTypes = if (snapshot.ownerUserTypes.isNotEmpty()) {
            snapshot.ownerUserTypes
        } else {
            deriveOwnerUserTypes(snapshot.isDasher, snapshot.dasherDomain, null)
        }
        val profileInfos = if (!snapshot.gaiaId.isNullOrBlank() || effectiveOwnerTypes.isNotEmpty()) {
            listOf(
                MdiReadOnlyProfileInfo(
                    owner_id = snapshot.gaiaId,
                    owner_user_type = effectiveOwnerTypes
                )
            )
        } else {
            emptyList()
        }

        val person = MdiPerson(
            person_id = snapshot.gaiaId,
            name = names,
            photo = photos,
            read_only_profile_info = profileInfos
        )
        return MdiGetPeopleResponse(
            person_response = listOf(MdiPersonResponse(person = person))
        )
    }

    internal fun readStoredProfileInfo(context: Context, account: Account): MdiProfileInfo? {
        val file = MobStoreUriResolver.profileInfoFile(context, account)
        if (!file.isFile) return null
        return runCatching { MdiProfileInfo.ADAPTER.decode(file.readBytes()) }.getOrNull()
    }

    internal fun cleanupRemovedAccounts(
        context: Context,
        visibleAccountsProvider: (Context) -> Array<Account> = { ctx ->
            DeviceAccount.visible(ctx, AccountManager.get(ctx).getAccountsByType(AuthConstants.DEFAULT_ACCOUNT_TYPE))
        }
    ): Int {
        val root = MobStoreUriResolver.managedMdiSyncRoot(context)
        if (!root.isDirectory) return 0
        val children = root.listFiles() ?: return 0
        var removed = 0
        for (child in children) {
            if (!MobStoreUriResolver.isManagedAccountDir(child)) continue
            val lock = accountLocks.computeIfAbsent(child.name) { ReentrantLock() }
            lock.withLock {
                val activeDirs = visibleAccountsProvider(context).mapTo(HashSet()) { MobStoreUriResolver.accountDirName(it) }
                if (child.name !in activeDirs && child.exists()) {
                    if (child.deleteRecursively()) {
                        removed++
                    }
                }
            }
        }
        return removed
    }

    private fun cleanupSupersededPhotos(publicDir: File, keptPhotoFiles: Set<String>) {
        val files = publicDir.listFiles() ?: return
        for (file in files) {
            if (!file.isFile) continue
            val name = file.name
            val isStalePhoto = name.startsWith("photo_") && name.endsWith(".img") && name !in keptPhotoFiles
            val isOrphanTmp = name.contains(".tmp.")
            if (isStalePhoto || isOrphanTmp) {
                file.delete()
            }
        }
    }

    /**
     * Ensures OneGoogle's ProtoDataStore companion lock file (`profile_info.pb.lock`) exists and
     * holds an exclusive POSIX file lock on it while atomically replacing `profile_info.pb`,
     * matching stock GMS `ProtoDataStore` cross-process locking (`bsoi` / `bsmf`).
     */
    private fun writeProfileInfoWithLock(profileFile: File, lockFile: File, bytes: ByteArray) {
        val parent = lockFile.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw MdiSyncException(CommonStatusCodes.INTERNAL_ERROR, "Unable to create directory ${parent.name}")
        }
        try {
            if (!lockFile.exists()) {
                lockFile.createNewFile()
            }
            RandomAccessFile(lockFile, "rw").use { raf ->
                val fileLock = try {
                    raf.channel.lock()
                } catch (e: IOException) {
                    Log.w(TAG, "Unable to acquire POSIX lock on ${lockFile.name}, continuing under process lock", e)
                    null
                }
                try {
                    writeFileAtomically(profileFile, bytes)
                } finally {
                    runCatching { fileLock?.release() }
                }
            }
        } catch (e: IOException) {
            throw MdiSyncException(CommonStatusCodes.INTERNAL_ERROR, "Unable to lock/write MDI profile: ${e.message}", e)
        }
    }

    private fun writeFileAtomically(target: File, bytes: ByteArray) {
        val parent = target.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw MdiSyncException(CommonStatusCodes.INTERNAL_ERROR, "Unable to create directory ${parent.name}")
        }
        val tmp = File(parent, "${target.name}.tmp.${System.nanoTime()}")
        try {
            FileOutputStream(tmp).use { fos ->
                fos.write(bytes)
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            if (!tmp.renameTo(target)) {
                if (target.exists() && target.delete() && tmp.renameTo(target)) {
                    return
                }
                throw IOException("Failed to rename ${tmp.name} to ${target.name}")
            }
        } catch (e: IOException) {
            tmp.delete()
            throw MdiSyncException(CommonStatusCodes.INTERNAL_ERROR, "Unable to write MDI file: ${e.message}", e)
        }
    }

    private fun sha256Prefix(bytes: ByteArray, hexChars: Int): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }.take(hexChars)
    }

    private fun <T> failedFuture(error: Throwable): CompletableFuture<T> =
        CompletableFuture<T>().apply { completeExceptionally(error) }
}
