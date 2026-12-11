/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.mobstore

import android.accounts.Account
import android.content.Context
import android.net.Uri
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import org.microg.gms.common.Constants
import org.microg.gms.common.GooglePackagePermission
import org.microg.gms.cyclon.DeviceAccount
import org.microg.gms.utils.ExtendedPackageInfo
import java.io.File
import java.security.MessageDigest

internal const val MOBSTORE_STATUS_FILE_NOT_FOUND = 33500

internal class MobStoreAccessException(val status: Status) : Exception(status.statusMessage)

internal enum class MobStoreAccessLevel {
    ANY,
    GOOGLE_OR_PLATFORM,
    ALLOWLIST,
    DENIED
}

internal data class MobStoreDirRule(
    val pathPrefix: String,
    val readAccess: MobStoreAccessLevel,
    val writeAccess: MobStoreAccessLevel = MobStoreAccessLevel.DENIED,
    val writeAllowlist: Set<String> = emptySet()
)

/**
 * Validates MobStore `android://com.google.android.gms/...` URIs, enforces the stock GMS
 * directory policy (`gms_icing_mdd_mobstore_config`), and resolves URIs to local files inside
 * GMS's private storage without path traversal or hidden-account leaks.
 */
object MobStoreUriResolver {
    private val VALID_LOCATIONS = setOf(
        "files",
        "cache",
        "external",
        "managed",
        "directboot-files",
        "directboot-cache"
    )

    internal const val MANAGED_MDISYNC_PREFIX = "/managed/mdisync/"
    internal const val PROFILE_INFO_REL_PATH = "profilesync/public/profile_info.pb"
    internal const val PROFILE_INFO_LOCK_REL_PATH = "profilesync/public/profile_info.pb.lock"
    internal const val PROFILE_PUBLIC_DIR_REL_PATH = "profilesync/public"
    private const val ACCOUNT_DIR_PREFIX = "acct_"

    // Matches stock GMS 26.11.36 default gms_icing_mdd_mobstore_config (jfxt.java).
    private val DIR_RULES = listOf(
        MobStoreDirRule(
            pathPrefix = "/files/mobstore/shared/assistant_geo_voice_biasing/public/",
            readAccess = MobStoreAccessLevel.GOOGLE_OR_PLATFORM,
            writeAccess = MobStoreAccessLevel.ALLOWLIST,
            writeAllowlist = setOf(
                "com.google.android.carassistant",
                "com.google.android.googlequicksearchbox"
            )
        ),
        MobStoreDirRule(
            pathPrefix = "/files/datadownload/shared/public/",
            readAccess = MobStoreAccessLevel.GOOGLE_OR_PLATFORM
        ),
        MobStoreDirRule(
            pathPrefix = "/files/datadownload/shared/public_3p/",
            readAccess = MobStoreAccessLevel.ANY
        ),
        MobStoreDirRule(
            pathPrefix = "/files/mdisync/shared/datadownload/public/",
            readAccess = MobStoreAccessLevel.GOOGLE_OR_PLATFORM
        ),
        MobStoreDirRule(
            pathPrefix = MANAGED_MDISYNC_PREFIX,
            readAccess = MobStoreAccessLevel.GOOGLE_OR_PLATFORM
        )
    )

    internal fun validateUri(uri: Uri?) {
        if (uri == null) {
            throw MobStoreAccessException(Status(CommonStatusCodes.DEVELOPER_ERROR, "Malformed URI: null"))
        }
        if (uri.scheme != "android") {
            throw MobStoreAccessException(Status(CommonStatusCodes.DEVELOPER_ERROR, "Scheme must be 'android'"))
        }
        if (uri.authority != Constants.GMS_PACKAGE_NAME) {
            throw MobStoreAccessException(
                Status(CommonStatusCodes.DEVELOPER_ERROR, "Expected uri package to be [${Constants.GMS_PACKAGE_NAME}]: $uri")
            )
        }
        if (!uri.query.isNullOrEmpty()) {
            throw MobStoreAccessException(Status(CommonStatusCodes.DEVELOPER_ERROR, "Did not expect uri to have query"))
        }
        if (!uri.fragment.isNullOrEmpty()) {
            throw MobStoreAccessException(Status(CommonStatusCodes.DEVELOPER_ERROR, "Fragment not supported (yet): $uri"))
        }
        val path = uri.path
        val segments = uri.pathSegments
        if (path.isNullOrEmpty() || segments.isEmpty() || !path.startsWith("/") || path.contains('\u0000')) {
            throw MobStoreAccessException(
                Status(CommonStatusCodes.DEVELOPER_ERROR, "Path must start with a valid logical location: $uri")
            )
        }
        if (segments[0] !in VALID_LOCATIONS) {
            throw MobStoreAccessException(
                Status(CommonStatusCodes.DEVELOPER_ERROR, "Path must start with a valid logical location: $uri")
            )
        }
        // Reject '.', '..', duplicate slashes, trailing slash traversal, or unnormalized paths (matches dcfu.a).
        val normalized = ArrayList<String>(segments.size)
        for (segment in segments) {
            if (segment.isEmpty() || segment == "." || segment == ".." || segment.contains('/') || segment.contains('\\')) {
                throw MobStoreAccessException(
                    Status(CommonStatusCodes.DEVELOPER_ERROR, "Potential path traversal detected: $uri")
                )
            }
            normalized.add(segment)
        }
        val rebuiltPath = "/" + normalized.joinToString("/")
        if (path != rebuiltPath) {
            throw MobStoreAccessException(
                Status(CommonStatusCodes.DEVELOPER_ERROR, "Potential path traversal detected: $uri")
            )
        }
    }

    internal fun findRule(uri: Uri): MobStoreDirRule {
        val path = uri.path ?: ""
        for (rule in DIR_RULES) {
            if (path.startsWith(rule.pathPrefix)) {
                return rule
            }
        }
        throw MobStoreAccessException(
            Status(CommonStatusCodes.DEVELOPER_ERROR, "Access denied to uri (dir not in list): $uri")
        )
    }

    internal fun isGoogleOrPlatformCaller(context: Context, packageName: String): Boolean {
        if (packageName == context.packageName) return true
        val info = ExtendedPackageInfo(context, packageName)
        return info.isGoogleOrPlatformPackage || info.hasGooglePackagePermission(GooglePackagePermission.OWNER)
    }

    internal fun assertReadAllowed(
        context: Context,
        packageName: String,
        uri: Uri,
        isGoogleCaller: Boolean = isGoogleOrPlatformCaller(context, packageName)
    ) {
        val rule = findRule(uri)
        when (rule.readAccess) {
            MobStoreAccessLevel.ANY -> Unit
            MobStoreAccessLevel.GOOGLE_OR_PLATFORM -> {
                if (!isGoogleCaller) {
                    throw MobStoreAccessException(
                        Status(CommonStatusCodes.DEVELOPER_ERROR, "Expecting a google signed package but got : $packageName")
                    )
                }
            }
            MobStoreAccessLevel.ALLOWLIST, MobStoreAccessLevel.DENIED -> {
                throw MobStoreAccessException(
                    Status(CommonStatusCodes.DEVELOPER_ERROR, "Access denied to uri (not allowed): $uri")
                )
            }
        }
    }

    internal fun assertWriteAllowed(
        context: Context,
        packageName: String,
        uri: Uri,
        isGoogleCaller: Boolean = isGoogleOrPlatformCaller(context, packageName)
    ) {
        val rule = findRule(uri)
        when (rule.writeAccess) {
            MobStoreAccessLevel.ANY -> Unit
            MobStoreAccessLevel.GOOGLE_OR_PLATFORM -> {
                if (!isGoogleCaller) {
                    throw MobStoreAccessException(
                        Status(CommonStatusCodes.DEVELOPER_ERROR, "Expecting a google signed package but got : $packageName")
                    )
                }
            }
            MobStoreAccessLevel.ALLOWLIST -> {
                if (!isGoogleCaller || packageName !in rule.writeAllowlist) {
                    throw MobStoreAccessException(
                        Status(CommonStatusCodes.DEVELOPER_ERROR, "Access denied to uri (not allowed): $uri")
                    )
                }
            }
            MobStoreAccessLevel.DENIED -> {
                throw MobStoreAccessException(
                    Status(CommonStatusCodes.DEVELOPER_ERROR, "Access denied to uri (not allowed): $uri")
                )
            }
        }
        // Matches stock GMS dcfr.b: write/delete/rename only permitted directly inside the allowed directory.
        val ruleSegments = Uri.parse(rule.pathPrefix).pathSegments.size
        if (uri.pathSegments.size != ruleSegments + 1) {
            throw MobStoreAccessException(
                Status(CommonStatusCodes.DEVELOPER_ERROR, "Subdirectory system not supported: $uri")
            )
        }
    }

    internal fun parseAccountSegment(segment: String): Account? {
        if (segment == "shared") return null
        val colon = segment.indexOf(':')
        if (colon <= 0 || colon >= segment.length - 1) {
            throw MobStoreAccessException(
                Status(CommonStatusCodes.DEVELOPER_ERROR, "Malformed account segment: $segment")
            )
        }
        val type = segment.substring(0, colon)
        val name = segment.substring(colon + 1)
        return Account(name, type)
    }

    internal fun formatAccountSegment(account: Account): String {
        require(!account.type.contains(':') && !account.type.contains('/')) { "Invalid account type" }
        require(!account.name.contains('/')) { "Invalid account name" }
        return "${account.type}:${account.name}"
    }

    internal fun accountDirName(account: Account): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("${account.type}\u0000${account.name}".toByteArray(Charsets.UTF_8))
        return ACCOUNT_DIR_PREFIX + digest.joinToString("") { "%02x".format(it) }
    }

    internal fun managedMdiSyncRoot(context: Context): File =
        File(File(context.filesDir, "managed"), "mdisync")

    internal fun managedMdiSyncAccountDir(context: Context, account: Account): File =
        File(managedMdiSyncRoot(context), accountDirName(account))

    internal fun profilePublicDir(context: Context, account: Account): File =
        File(managedMdiSyncAccountDir(context, account), PROFILE_PUBLIC_DIR_REL_PATH)

    internal fun profileInfoFile(context: Context, account: Account): File =
        File(managedMdiSyncAccountDir(context, account), PROFILE_INFO_REL_PATH)

    internal fun profileInfoLockFile(context: Context, account: Account): File =
        File(managedMdiSyncAccountDir(context, account), PROFILE_INFO_LOCK_REL_PATH)

    internal fun profilePhotoFile(context: Context, account: Account, fileName: String): File =
        File(profilePublicDir(context, account), fileName)

    internal fun buildMdiProfileInfoUri(account: Account): Uri =
        buildMdiManagedUri(account, PROFILE_INFO_REL_PATH)

    internal fun buildMdiProfileInfoLockUri(account: Account): Uri =
        buildMdiManagedUri(account, PROFILE_INFO_LOCK_REL_PATH)

    internal fun buildMdiProfilePhotoUri(account: Account, fileName: String): Uri =
        buildMdiManagedUri(account, "$PROFILE_PUBLIC_DIR_REL_PATH/$fileName")

    internal fun buildMdiManagedUri(account: Account, relativePath: String): Uri {
        val cleanRel = relativePath.trimStart('/')
        return Uri.Builder()
            .scheme("android")
            .authority(Constants.GMS_PACKAGE_NAME)
            .path("/managed/mdisync/${formatAccountSegment(account)}/$cleanRel")
            .build()
    }

    /**
     * Resolves a validated MobStore URI to a local file inside GMS storage.
     * Rejects hidden Cyclon device accounts with [MOBSTORE_STATUS_FILE_NOT_FOUND].
     */
    internal fun resolveFile(context: Context, uri: Uri): File {
        validateUri(uri)
        val segments = ArrayList(uri.pathSegments)
        val location = segments[0]
        val baseDir: File = when (location) {
            "files" -> context.filesDir
            "cache" -> context.cacheDir
            "external" -> context.getExternalFilesDir(null)
                ?: throw MobStoreAccessException(Status(CommonStatusCodes.ERROR, "External files dir unavailable"))
            "directboot-files" -> context.createDeviceProtectedStorageContext().filesDir
            "directboot-cache" -> context.createDeviceProtectedStorageContext().cacheDir
            "managed" -> {
                if (segments.size < 4) {
                    throw MobStoreAccessException(
                        Status(CommonStatusCodes.DEVELOPER_ERROR, "Malformed managed URI: $uri")
                    )
                }
                val accountSegment = segments[2]
                val account = parseAccountSegment(accountSegment)
                if (account != null) {
                    if (!DeviceAccount.mayShow(context, account)) {
                        throw MobStoreAccessException(
                            Status(MOBSTORE_STATUS_FILE_NOT_FOUND, "File not found: $uri")
                        )
                    }
                    segments[2] = accountDirName(account)
                }
                File(context.filesDir, "managed")
            }
            else -> throw MobStoreAccessException(
                Status(CommonStatusCodes.DEVELOPER_ERROR, "Path must start with a valid logical location: $uri")
            )
        }

        val relative = segments.subList(1, segments.size).joinToString(File.separator)
        val target = File(baseDir, relative)
        val canonicalBase = baseDir.canonicalFile
        val canonicalTarget = target.canonicalFile
        val basePrefix = canonicalBase.path.trimEnd(File.separatorChar) + File.separatorChar
        if (!canonicalTarget.path.startsWith(basePrefix)) {
            throw MobStoreAccessException(
                Status(CommonStatusCodes.DEVELOPER_ERROR, "Potential path traversal detected: $uri")
            )
        }
        return canonicalTarget
    }

    internal fun isManagedAccountDir(dir: File): Boolean =
        dir.isDirectory && dir.name.startsWith(ACCOUNT_DIR_PREFIX)
}
