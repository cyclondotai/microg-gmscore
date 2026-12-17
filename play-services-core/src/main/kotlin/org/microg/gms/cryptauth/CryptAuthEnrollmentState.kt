/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cryptauth

import android.content.Context
import android.os.Build.VERSION.SDK_INT
import cryptauthv2.ClientDirective
import cryptauthv2.PolicyReference
import okio.ByteString.Companion.encodeUtf8
import org.json.JSONObject
import org.microg.gms.auth.authzen.AtomicFileStorage
import org.microg.gms.auth.authzen.AuthZenLock
import org.microg.gms.auth.authzen.AuthZenStorage
import org.microg.gms.auth.authzen.CryptAuthFileLock
import org.microg.gms.auth.authzen.commit
import java.io.File

internal const val CRYPTAUTH_DEFAULT_CHECKIN_DELAY_MILLIS = 30L * 24 * 60 * 60 * 1000
internal const val CRYPTAUTH_MIN_CHECKIN_DELAY_MILLIS = 60L * 60 * 1000
internal const val CRYPTAUTH_MAX_CHECKIN_DELAY_MILLIS = 60L * 24 * 60 * 60 * 1000
internal const val CRYPTAUTH_DEFAULT_RETRY_PERIOD_MILLIS = 12L * 60 * 60 * 1000
internal const val CRYPTAUTH_MIN_RETRY_PERIOD_MILLIS = 10L * 60 * 1000
internal const val CRYPTAUTH_MAX_RETRY_PERIOD_MILLIS = 24L * 60 * 60 * 1000
internal const val CRYPTAUTH_RATE_LIMIT_BACKOFF_MILLIS = 60L * 60 * 1000

/**
 * Redacted per-account CryptAuth v2 enrollment state & `ClientDirective`, persisted outside backups
 * under `noBackupFilesDir/cryptauth_state/`. Never stores account names, tokens, or key bytes.
 */
internal data class CryptAuthAccountState(
    val regIdSha256: String? = null,
    val screenlock: Boolean? = null,
    val publicKeyEnrolled: Boolean = false,
    val publicKeyHandleAscii: String? = null,
    val authzenKeyEnrolled: Boolean = false,
    val authzenFeatureMetadataHex: String? = null,
    val lastSuccessMillis: Long = 0L,
    val nextCheckinMillis: Long = 0L,
    val policyName: String? = null,
    val policyVersion: Long = 0L,
    val retryAttempts: Int = 3,
    val retryPeriodMillis: Long = CRYPTAUTH_DEFAULT_RETRY_PERIOD_MILLIS,
    val consecutiveFailures: Int = 0,
    val nextRetryAfterMillis: Long = 0L,
    val lastOutcome: String? = null,
) {
    fun policyReference(): PolicyReference? =
        policyName?.takeIf { it.isNotEmpty() }?.let { PolicyReference(name = it, version = policyVersion) }

    fun toJson(): String = JSONObject().apply {
        put("format", FORMAT)
        regIdSha256?.let { put("regIdSha256", it) }
        screenlock?.let { put("screenlock", it) }
        put("publicKeyEnrolled", publicKeyEnrolled)
        publicKeyHandleAscii?.let { put("publicKeyHandleAscii", it) }
        put("authzenKeyEnrolled", authzenKeyEnrolled)
        authzenFeatureMetadataHex?.let { put("authzenFeatureMetadataHex", it) }
        put("lastSuccessMillis", lastSuccessMillis)
        put("nextCheckinMillis", nextCheckinMillis)
        policyName?.let { put("policyName", it) }
        put("policyVersion", policyVersion)
        put("retryAttempts", retryAttempts)
        put("retryPeriodMillis", retryPeriodMillis)
        put("consecutiveFailures", consecutiveFailures)
        put("nextRetryAfterMillis", nextRetryAfterMillis)
        lastOutcome?.let { put("lastOutcome", it) }
    }.toString()

    companion object {
        private const val FORMAT = 1

        fun fromJson(text: String): CryptAuthAccountState? = try {
            val json = JSONObject(text)
            if (json.optInt("format") != FORMAT) null else CryptAuthAccountState(
                regIdSha256 = json.optString("regIdSha256", "").takeIf { it.isNotEmpty() },
                screenlock = if (json.has("screenlock")) json.getBoolean("screenlock") else null,
                publicKeyEnrolled = json.optBoolean("publicKeyEnrolled", false),
                publicKeyHandleAscii = json.optString("publicKeyHandleAscii", "").takeIf { it.isNotEmpty() },
                authzenKeyEnrolled = json.optBoolean("authzenKeyEnrolled", false),
                authzenFeatureMetadataHex = json.optString("authzenFeatureMetadataHex", "").takeIf { it.isNotEmpty() },
                lastSuccessMillis = json.optLong("lastSuccessMillis", 0L),
                nextCheckinMillis = json.optLong("nextCheckinMillis", 0L),
                policyName = json.optString("policyName", "").takeIf { it.isNotEmpty() },
                policyVersion = json.optLong("policyVersion", 0L),
                retryAttempts = json.optInt("retryAttempts", 3),
                retryPeriodMillis = json.optLong("retryPeriodMillis", CRYPTAUTH_DEFAULT_RETRY_PERIOD_MILLIS),
                consecutiveFailures = json.optInt("consecutiveFailures", 0),
                nextRetryAfterMillis = json.optLong("nextRetryAfterMillis", 0L),
                lastOutcome = json.optString("lastOutcome", "").takeIf { it.isNotEmpty() },
            )
        } catch (e: Exception) {
            null
        }
    }
}

/**
 * Decides whether background CryptAuth v2 enrollment should run now for an account.
 */
internal fun needsCryptAuthEnrollment(
    state: CryptAuthAccountState?,
    hasPublicKey: Boolean,
    hasAuthZenKey: Boolean,
    currentRegIdSha256: String,
    currentScreenlock: Boolean,
    nowMillis: Long,
    force: Boolean = false,
    hasCryptAuthIidToken: Boolean = true,
): Boolean {
    if (force) return true
    if (state != null && state.nextRetryAfterMillis > nowMillis && nowMillis >= state.lastSuccessMillis) {
        return false
    }
    if (state == null) return true
    if (!hasPublicKey || !hasAuthZenKey || !hasCryptAuthIidToken) return true
    if (!state.publicKeyEnrolled || !state.authzenKeyEnrolled) return true
    if (state.regIdSha256 != currentRegIdSha256) return true
    if (state.screenlock != currentScreenlock) return true
    if (state.nextCheckinMillis <= 0L || nowMillis >= state.nextCheckinMillis) return true
    return false
}

/** Clamps a server `ClientDirective` check-in delay into a safe interval so no server value can storm. */
internal fun computeNextCheckinMillis(directive: ClientDirective?, nowMillis: Long): Long {
    val rawDelay = directive?.checkin_delay_millis?.takeIf { it > 0L } ?: CRYPTAUTH_DEFAULT_CHECKIN_DELAY_MILLIS
    val clamped = rawDelay.coerceIn(CRYPTAUTH_MIN_CHECKIN_DELAY_MILLIS, CRYPTAUTH_MAX_CHECKIN_DELAY_MILLIS)
    return nowMillis + clamped
}

internal fun computeRetryAfterMillis(
    state: CryptAuthAccountState?,
    directive: ClientDirective?,
    rateLimited: Boolean,
    nowMillis: Long,
): Long {
    if (rateLimited) return nowMillis + CRYPTAUTH_RATE_LIMIT_BACKOFF_MILLIS
    val base = directive?.retry_period_millis?.takeIf { it > 0L }
        ?: state?.retryPeriodMillis?.takeIf { it > 0L }
        ?: CRYPTAUTH_MIN_RETRY_PERIOD_MILLIS
    val failures = (state?.consecutiveFailures ?: 0) + 1
    val step = if (failures <= 1) CRYPTAUTH_MIN_RETRY_PERIOD_MILLIS else base
    val clamped = step.coerceIn(CRYPTAUTH_MIN_RETRY_PERIOD_MILLIS, CRYPTAUTH_MAX_RETRY_PERIOD_MILLIS)
    return nowMillis + clamped
}

/**
 * Earliest future timestamp (epoch ms) at which CryptAuth upkeep should wake up across [states]:
 * prefers any pending retry deadline (`nextRetryAfterMillis > nowMillis`), otherwise the next
 * server-directed check-in (`nextCheckinMillis > nowMillis`), or `null` if nothing needs scheduling.
 */
internal fun nextCryptAuthScheduleTimeMillis(states: List<CryptAuthAccountState>, nowMillis: Long): Long? {
    var earliest: Long? = null
    for (state in states) {
        val candidate = when {
            state.nextRetryAfterMillis > nowMillis -> state.nextRetryAfterMillis
            state.nextCheckinMillis > nowMillis -> state.nextCheckinMillis
            else -> null
        }
        if (candidate != null && (earliest == null || candidate < earliest)) {
            earliest = candidate
        }
    }
    return earliest
}

internal class CryptAuthStateStore(
    private val storage: AuthZenStorage,
    private val lock: AuthZenLock,
) {
    fun read(accountName: String): CryptAuthAccountState? = lock.withLock(blobName(accountName)) {
        storage.read(blobName(accountName))?.let { CryptAuthAccountState.fromJson(String(it, Charsets.UTF_8)) }
    }

    fun write(accountName: String, state: CryptAuthAccountState) = lock.withLock(blobName(accountName)) {
        storage.commit(blobName(accountName), state.toJson().toByteArray(Charsets.UTF_8))
    }

    fun delete(accountName: String) = lock.withLock(blobName(accountName)) {
        storage.delete(blobName(accountName))
    }

    companion object {
        fun blobName(accountName: String): String =
            "state-" + accountName.encodeUtf8().sha256().hex() + ".json"
    }
}

private const val STATE_DIRECTORY = "cryptauth_state"

internal fun Context.cryptAuthStateStore(): CryptAuthStateStore {
    val base = if (SDK_INT >= 21) noBackupFilesDir else filesDir
    val dir = File(base, STATE_DIRECTORY)
    // AtomicFileStorage requires blob names with [A-Za-z0-9_-]; store JSON without dot in AtomicFileStorage or use custom File storage.
    return CryptAuthStateStore(CryptAuthJsonFileStorage(dir), CryptAuthFileLock(this))
}

/**
 * Atomic file storage for `.json` redacted state files under `noBackupFilesDir/cryptauth_state/`.
 * Uses the same write-fsync-rename discipline as `AtomicFileStorage` while allowing `.json` suffixes.
 */
internal class CryptAuthJsonFileStorage(private val directory: File) : AuthZenStorage {
    private val delegate = AtomicFileStorage(directory)

    private fun stripJson(name: String): String = name.removeSuffix(".json")

    private fun file(name: String): File {
        require(name.isNotEmpty() && name.all { it.isLetterOrDigit() || it == '-' || it == '_' || it == '.' } && !name.contains("..")) {
            "Bad state file name"
        }
        return File(directory, name)
    }

    override fun read(name: String): ByteArray? =
        if (name.endsWith(".json")) file(name).takeIf { it.isFile }?.readBytes() else delegate.read(name)

    override fun write(name: String, bytes: ByteArray) {
        if (!name.endsWith(".json")) {
            delegate.write(name, bytes)
            return
        }
        directory.mkdirs()
        val target = file(name)
        val tmp = File.createTempFile("${stripJson(name)}.", ".tmp", directory)
        try {
            tmp.outputStream().use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            if (!tmp.renameTo(target)) throw java.io.IOException("Rename failed")
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    override fun delete(name: String) {
        if (!name.endsWith(".json")) {
            delegate.delete(name)
            return
        }
        val target = file(name)
        if (target.exists()) target.delete()
    }
}
