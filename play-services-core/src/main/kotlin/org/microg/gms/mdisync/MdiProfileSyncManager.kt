/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.mdisync

import android.accounts.Account
import android.accounts.AccountManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import android.util.TypedValue
import com.google.android.gms.common.api.CommonStatusCodes
import org.microg.gms.auth.AuthConstants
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
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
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

private const val MAX_PHOTO_BYTES = 8 * 1024 * 1024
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
    val avatarUrl: String?
)

internal interface MdiProfileDataSource {
    /** Refreshes remote userinfo and returns the latest owner snapshot, or null if unavailable. */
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
    override fun fetchProfile(context: Context, account: Account): OwnerProfileSnapshot? {
        PeopleManager.loadUserInfo(context, account)
        return readCachedProfile(context, account)
    }

    override fun readCachedProfile(context: Context, account: Account): OwnerProfileSnapshot? {
        val profile = PeopleManager.getOwnerProfile(context, account.name) ?: return null
        return OwnerProfileSnapshot(
            gaiaId = profile.gaiaId?.takeIf { it.isNotBlank() },
            displayName = profile.displayName?.takeIf { it.isNotBlank() },
            givenName = profile.givenName?.takeIf { it.isNotBlank() },
            familyName = profile.familyName?.takeIf { it.isNotBlank() },
            avatarUrl = profile.avatarUrl?.takeIf { it.isNotBlank() }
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
 * matching stock GMS 26.11.36 (`gbtz` / `gbsx` / `gbsf`).
 */
object MdiProfileSyncManager {
    private val accountLocks = ConcurrentHashMap<String, ReentrantLock>()
    private val backgroundExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "microg-mdi-profile-sync").apply { isDaemon = true }
    }

    // Matches stock GMS 26.11.36 gbsx.a(0..5) dimension resources:
    // 0: 32dp, 1: 48dp, 2: 64dp, 3: 120dp, 4: 96px, 5: 240dp.
    private val SIZE_DIPS = floatArrayOf(32f, 48f, 64f, 120f, -96f, 240f)
    private val FIFE_HOSTS = setOf("googleusercontent.com", "ggpht.com")
    private val FIFE_SIZE_SUFFIX = Regex("=[^/?#]+$")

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
            return if (FIFE_SIZE_SUFFIX.containsMatchIn(cleaned)) {
                FIFE_SIZE_SUFFIX.replace(cleaned, "=s${pixelSize}-c")
            } else {
                "$cleaned=s${pixelSize}-c"
            }
        }
        val sep = if (rawUrl.contains('?')) '&' else '?'
        return "$rawUrl${sep}sz=$pixelSize"
    }

    @JvmStatic
    fun syncAccountAsync(context: Context, account: Account?) {
        if (account == null || account.type != AuthConstants.DEFAULT_ACCOUNT_TYPE) return
        val appContext = context.applicationContext ?: context
        if (!DeviceAccount.mayShow(appContext, account)) return
        backgroundExecutor.execute {
            runCatching {
                syncAccount(appContext, account)
            }.onFailure {
                Log.w(TAG, "Background MDI profile sync failed", it)
            }
        }
    }

    @JvmStatic
    fun syncAccountByNameAsync(context: Context, accountName: String?) {
        if (accountName.isNullOrBlank()) return
        syncAccountAsync(context, Account(accountName, AuthConstants.DEFAULT_ACCOUNT_TYPE))
    }

    @JvmStatic
    fun cleanupRemovedAccountsAsync(context: Context) {
        val appContext = context.applicationContext ?: context
        backgroundExecutor.execute {
            runCatching { cleanupRemovedAccounts(appContext) }
                .onFailure { Log.w(TAG, "Failed cleaning up removed MDI profile caches", it) }
        }
    }

    /**
     * Synchronizes [account] into MobStore storage and returns the serialized [MdiGetPeopleResponse]
     * bytes (returned directly in `SyncResult.data` by `MdiSyncService` for `PROFILE_FORCE_SYNC`).
     */
    @Throws(MdiSyncException::class)
    internal fun syncAccount(
        context: Context,
        account: Account,
        nowMillis: Long = System.currentTimeMillis(),
        dataSource: MdiProfileDataSource = DefaultMdiProfileDataSource,
        visibleAccountsProvider: (Context) -> Array<Account> = { ctx ->
            DeviceAccount.visible(ctx, AccountManager.get(ctx).accounts)
        },
        broadcastSender: (Context, Intent) -> Unit = { ctx, intent -> ctx.sendBroadcast(intent) }
    ): MdiGetPeopleResponse {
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

        val lockKey = "${account.type}:${account.name}"
        val lock = accountLocks.computeIfAbsent(lockKey) { ReentrantLock() }
        return lock.withLock {
            syncAccountLocked(
                context = context,
                account = account,
                nowMillis = nowMillis,
                dataSource = dataSource,
                visibleAccounts = visibleAccounts,
                broadcastSender = broadcastSender
            )
        }
    }

    private fun syncAccountLocked(
        context: Context,
        account: Account,
        nowMillis: Long,
        dataSource: MdiProfileDataSource,
        visibleAccounts: Array<Account>,
        broadcastSender: (Context, Intent) -> Unit
    ): MdiGetPeopleResponse {
        val oldProfile = readStoredProfileInfo(context, account)

        val snapshot = dataSource.fetchProfile(context, account)
            ?: dataSource.readCachedProfile(context, account)
            ?: buildMinimalAccountSnapshot(context, account)

        val sizes = photoPixelSizes(context)
        val avatarUrl = snapshot.avatarUrl
        var photoUris: MdiProfilePhotoUris? = null
        var photoToken: String? = null
        val keptPhotoFiles = HashSet<String>()

        if (!avatarUrl.isNullOrBlank()) {
            val photoBytes = downloadOrLoadCachedPhoto(context, account, avatarUrl, sizes, dataSource)
            if (photoBytes != null && photoBytes.isNotEmpty()) {
                val hash8 = sha256Prefix(photoBytes, 8)
                photoToken = hash8
                val publicDir = MobStoreUriResolver.profilePublicDir(context, account)
                if (!publicDir.exists() && !publicDir.mkdirs()) {
                    throw MdiSyncException(CommonStatusCodes.INTERNAL_ERROR, "Unable to create MDI profile directory")
                }
                val uriList = ArrayList<String>(sizes.size)
                val decoded = runCatching { BitmapFactory.decodeByteArray(photoBytes, 0, photoBytes.size) }.getOrNull()
                try {
                    for (idx in sizes.indices) {
                        val fileName = "photo_${hash8}_${idx}.img"
                        keptPhotoFiles.add(fileName)
                        val targetFile = MobStoreUriResolver.profilePhotoFile(context, account, fileName)
                        if (!targetFile.isFile || targetFile.length() == 0L) {
                            val bytesToWrite = if (decoded != null) {
                                encodeScaledBitmap(decoded, sizes[idx]) ?: photoBytes
                            } else {
                                photoBytes
                            }
                            writeFileAtomically(targetFile, bytesToWrite)
                        }
                        uriList.add(MobStoreUriResolver.buildMdiProfilePhotoUri(account, fileName).toString())
                    }
                } finally {
                    decoded?.recycle()
                }
                photoUris = MdiProfilePhotoUris(
                    tiny_photo_uri = uriList[0],
                    small_photo_uri = uriList[1],
                    medium_photo_uri = uriList[2],
                    large_photo_uri = uriList[3],
                    thumbnail_photo_uri = uriList[4],
                    x_large_photo_uri = uriList[5]
                )
            }
        }

        val response = buildGetPeopleResponse(snapshot, photoToken, hasPhoto = photoUris != null)
        val newProfile = MdiProfileInfo(
            get_people_response = response,
            photo_uris = photoUris,
            last_sync_time = MdiTimestamp(
                seconds = nowMillis / 1000L,
                nanos = ((nowMillis % 1000L) * 1_000_000L).toInt()
            )
        )

        val profileFile = MobStoreUriResolver.profileInfoFile(context, account)
        writeFileAtomically(profileFile, newProfile.encode())
        cleanupSupersededPhotos(MobStoreUriResolver.profilePublicDir(context, account), keptPhotoFiles)

        val infoChanged = oldProfile == null || oldProfile.get_people_response != newProfile.get_people_response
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
        return response
    }

    private fun buildMinimalAccountSnapshot(context: Context, account: Account): OwnerProfileSnapshot {
        val am = AccountManager.get(context)
        val gaiaId = runCatching { am.getUserData(account, "GoogleUserId") }.getOrNull()?.takeIf { it.isNotBlank() }
        val first = runCatching { am.getUserData(account, "firstName") }.getOrNull()?.takeIf { it.isNotBlank() }
        val last = runCatching { am.getUserData(account, "lastName") }.getOrNull()?.takeIf { it.isNotBlank() }
        val display = listOfNotNull(first, last).joinToString(" ").takeIf { it.isNotBlank() }
        return OwnerProfileSnapshot(
            gaiaId = gaiaId,
            displayName = display,
            givenName = first,
            familyName = last,
            avatarUrl = null
        )
    }

    private fun downloadOrLoadCachedPhoto(
        context: Context,
        account: Account,
        avatarUrl: String,
        sizes: IntArray,
        dataSource: MdiProfileDataSource
    ): ByteArray? {
        val maxTargetPx = min(max(sizes.maxOrNull() ?: 512, 512), 720)
        val highResUrl = buildSizedPhotoUrl(avatarUrl, maxTargetPx)
        try {
            return dataSource.downloadPhoto(highResUrl)
        } catch (e: IOException) {
            Log.d(TAG, "High-res photo download failed, retrying original URL: ${e.message}")
        }
        if (highResUrl != avatarUrl) {
            try {
                return dataSource.downloadPhoto(avatarUrl)
            } catch (e: IOException) {
                Log.w(TAG, "Profile photo download failed, falling back to cached file: ${e.message}")
            }
        }
        return dataSource.readCachedPhoto(context, account)
    }

    private fun encodeScaledBitmap(source: Bitmap, targetPx: Int): ByteArray? {
        if (source.width <= 0 || source.height <= 0) return null
        val dim = targetPx.coerceIn(32, max(source.width, source.height))
        val scaled = if (source.width == dim && source.height == dim) {
            source
        } else {
            val scale = min(dim.toFloat() / source.width, dim.toFloat() / source.height)
            val w = max(1, (source.width * scale).roundToInt())
            val h = max(1, (source.height * scale).roundToInt())
            Bitmap.createScaledBitmap(source, w, h, true)
        }
        return try {
            val out = ByteArrayOutputStream()
            val format = if (scaled.hasAlpha()) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
            val quality = if (format == Bitmap.CompressFormat.PNG) 100 else 90
            if (!scaled.compress(format, quality, out)) return null
            out.toByteArray().takeIf { it.isNotEmpty() }
        } finally {
            if (scaled !== source) {
                scaled.recycle()
            }
        }
    }

    internal fun buildGetPeopleResponse(
        snapshot: OwnerProfileSnapshot,
        photoToken: String?,
        hasPhoto: Boolean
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

        val photos = if (hasPhoto && !snapshot.avatarUrl.isNullOrBlank()) {
            listOf(
                MdiPersonPhoto(
                    metadata = primaryMeta,
                    url = snapshot.avatarUrl,
                    is_default = false,
                    photo_token = photoToken
                )
            )
        } else {
            emptyList()
        }

        val profileInfos = if (!snapshot.gaiaId.isNullOrBlank()) {
            listOf(MdiReadOnlyProfileInfo(owner_id = snapshot.gaiaId))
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
        val activeDirs = visibleAccountsProvider(context).mapTo(HashSet()) { MobStoreUriResolver.accountDirName(it) }
        var removed = 0
        val children = root.listFiles() ?: return 0
        for (child in children) {
            if (MobStoreUriResolver.isManagedAccountDir(child) && child.name !in activeDirs) {
                if (child.deleteRecursively()) {
                    removed++
                }
            }
        }
        return removed
    }

    private fun cleanupSupersededPhotos(publicDir: File, keptPhotoFiles: Set<String>) {
        val files = publicDir.listFiles() ?: return
        for (file in files) {
            if (file.isFile && file.name.startsWith("photo_") && file.name.endsWith(".img") && file.name !in keptPhotoFiles) {
                file.delete()
            }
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
}
