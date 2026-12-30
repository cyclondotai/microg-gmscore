/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.cyclon

import android.accounts.Account
import android.accounts.AccountManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.ProviderInfo
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.JsonWriter
import android.util.Log
import org.json.JSONObject
import org.microg.gms.checkin.CheckinLock
import org.microg.gms.checkin.CheckinPreferences
import org.microg.gms.checkin.CheckinService
import org.microg.gms.checkin.LastCheckinInfo
import org.microg.gms.gcm.GcmPrefs
import org.microg.gms.settings.SettingsContract
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.io.StringWriter
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * What survives a factory reset for microG (CYC-2935): the phone's check-in identity, its accepted registration receipt
 * and Cyclon's own device account. Core stores it in `/metadata/cyclon/microg.json` and pushes it back once after a reset.
 *
 * A phone without the device account, such as one set up by invite, seals its check-in identity alone (CYC-6132), so it
 * keeps the Google ID that was registered for it. That is schema 2, `{schema, checkin}`; schema 1 always has the account.
 * A schema of its own means a schema 1 file that lost its account is refused and never read as a check-in-only one.
 *
 * Only an account [DeviceAccount.isDevice] accepts is ever read here. An owner's Google account, its token and its data
 * are never exported. Nothing in this file logs a token, an ID or the payload.
 */
object FactoryBaseline {
    private const val TAG = "CyclonFactoryBaseline"
    private const val GOOGLE = "com.google"
    private const val PREFERENCES = "cyclon_factory_baseline"
    private const val SEALED_DIGEST = "sealedDigest"
    private const val SEALED_IDENTITY = "sealedIdentity"
    private const val MICROG_PENDING = "cyclon.factory_baseline.microg_pending"
    private const val HOLD_WINDOW_MS = 600_000L
    private const val MAX_BYTES = 32_768
    private const val MAX_NAME = 200
    private const val MAX_TOKEN = 4_096
    // Core's limits (FactoryBaselineSchema), so nothing is offered that it would refuse.
    private const val MAX_CHECKIN_TEXT = 1_024
    private const val MAX_USER_DATA = 8_192
    private const val GOOGLE_USER_ID = "GoogleUserId"
    private const val SERVICES = "services"

    internal const val CORE_PACKAGE = "ai.cyclon.core"
    internal const val CORE_AUTHORITY = "ai.cyclon.core.factory_baseline"
    internal const val PROVIDER_MISMATCH = "factory_baseline.provider_mismatch"

    internal const val APPLIED = "applied"
    internal const val TARGET_PROVISIONED = "target_provisioned"
    internal const val INVALID_BASELINE = "invalid_baseline"
    internal const val BUSY = "busy"

    private const val ACCOUNT_SCHEMA = 1
    private const val CHECKIN_ONLY_SCHEMA = 2
    private val ACCOUNT_KEYS = setOf("schema", "checkin", "enrollment", "deviceAccount")
    private val CHECKIN_ONLY_KEYS = setOf("schema", "checkin")
    private val CHECKIN_KEYS =
        setOf("androidId", "securityToken", "digest", "lastCheckin", "versionInfo", "deviceDataVersionInfo", "enabled")
    private val ENROLLMENT_KEYS = setOf("key", "status")
    private val DEVICE_KEYS = setOf("name", "masterToken", "userData")
    /** Everything microG reads back from this account on the check-in and auth path; the rest regenerates. */
    private val USER_DATA_KEYS = listOf(DeviceAccount.MARKER, GOOGLE_USER_ID, SERVICES)
    private val DECIMAL = Regex("-?[1-9][0-9]{0,18}")
    private val ENROLLMENT_KEY = Regex("[0-9a-f]{64}")

    /** Replaced by host tests so a seal runs on the test's thread. */
    @Volatile internal var executor: Executor = Executors.newSingleThreadExecutor()
    private val queued = AtomicBoolean()

    /** Seals the current identity in the background when it differs from what Core last accepted. */
    fun sealIfNeeded(context: Context) {
        val app = context.applicationContext ?: context
        if (!queued.compareAndSet(false, true)) return
        executor.execute {
            queued.set(false)
            try {
                oneProcess(app) { seal(AndroidFactoryBaselineHost(app)) }
            } catch (e: Exception) {
                Log.w(TAG, "Seal skipped: ${e.javaClass.simpleName}")
            }
        }
    }

    /**
     * After a check-in: seals a phone without the device account as soon as it has a Google ID, since nothing else would
     * before its next boot, and again at each check-in until Core has taken this very ID and token. A phone with the account
     * is sealed by its accepted registration, as always.
     */
    @JvmStatic
    fun sealAfterCheckin(context: Context) {
        val app = context.applicationContext ?: context
        // Not through [queued]: a full seal must never be folded into this conditional one.
        executor.execute {
            try {
                oneProcess(app) {
                    val host = AndroidFactoryBaselineHost(app)
                    if (sealsAfterCheckin(host)) seal(host)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Seal skipped: ${e.javaClass.simpleName}")
            }
        }
    }

    /**
     * One microG process seals at a time, from reading the identity to Core's answer: `:ui` checks in too, and a seal it
     * read before a newer token was sealed must not follow that one. [executor] keeps this process to one. Not the
     * check-in lock, which nothing may hold while it waits for another app.
     */
    private fun oneProcess(context: Context, action: () -> Unit) {
        RandomAccessFile(sealLockFile(context), "rw").use { file -> file.channel.lock().use { action() } }
    }

    internal fun sealLockFile(context: Context) = File(context.noBackupFilesDir, "cyclon_seal.lock")

    internal fun sealsAfterCheckin(host: FactoryBaselineHost): Boolean =
        host.sealedIdentity() != identityOf(host.checkin()) && host.googleAccounts().none(host::isDevice)

    /** Names an ID and its token without holding them. The rest of a check-in changes every time. */
    private fun identityOf(info: LastCheckinInfo): String = identityOf(info.androidId, info.securityToken)
    private fun identityOf(androidId: Long, securityToken: Long): String =
        sha256("$androidId\n$securityToken".toByteArray(Charsets.UTF_8))

    /**
     * Whether a first check-in must wait for the restore: without this, a check-in on cellular would create a new
     * Android ID before Core delivers the sealed one.
     */
    @JvmStatic
    fun holdsCheckin(context: Context): Boolean =
        holds(pendingProperty() == "1", SystemClock.elapsedRealtime()) { LastCheckinInfo.read(context).androidId }

    internal fun holds(pending: Boolean, elapsedMs: Long, androidId: () -> Long): Boolean =
        pending && elapsedMs < HOLD_WINDOW_MS && androidId() <= 0

    fun interface CheckinStoreAction<T> {
        @Throws(IOException::class)
        fun run(current: LastCheckinInfo): T
    }

    /**
     * Runs [action] under [CheckinLock] only while the stored check-in identity is still [requestedFor], returning null
     * when a factory-baseline restore replaced it (CYC-2935, CYC-3890). The lock is held around local writes only,
     * never across a network call, so a restore is not held up by a slow check-in and wins over one in flight.
     */
    @JvmStatic
    @Throws(IOException::class)
    fun <T> withCheckinLock(context: Context, requestedFor: Long, action: CheckinStoreAction<T>): T? {
        val held = CheckinLock.acquire(lockFile(context))
        try {
            val current = try {
                LastCheckinInfo.read(context)
            } catch (_: RuntimeException) {
                throw IOException("Check-in identity not read")
            }
            if (current.androidId != requestedFor) return null
            return action.run(current)
        } finally {
            held.release()
        }
    }

    /** Persists [info] without leaking its identity or token in failure messages (CYC-2935). */
    @JvmStatic
    @Throws(IOException::class)
    fun writeCheckinInfo(context: Context, info: LastCheckinInfo) {
        try {
            info.write(context)
        } catch (_: RuntimeException) {
            throw IOException("Check-in identity not saved")
        }
    }

    /**
     * Saves a check-in response unless the identity it was requested for has changed since. The lock is taken only here,
     * never across the network call, so a restore is not held up by a slow check-in and wins over one in flight: the stale
     * response is dropped instead of tying the restored receipt to a new Android ID.
     *
     * @return false when the response was dropped
     * @throws IOException when it could not be saved, which callers already handle as a failed check-in
     */
    @JvmStatic
    @Throws(IOException::class)
    fun storeCheckinResponse(context: Context, requestedFor: Long, info: LastCheckinInfo): Boolean =
        withCheckinLock(context, requestedFor) {
            writeCheckinInfo(context, info)
            true
        } ?: false

    internal fun lockFile(context: Context) = File(context.noBackupFilesDir, CheckinLock.FILE_NAME)

    private fun pendingProperty(): String = runCatching {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java, String::class.java)
            .invoke(null, MICROG_PENDING, "") as String
    }.getOrDefault("")

    /**
     * `empty`, `partial` (a restore that stopped before it finished) or `provisioned`. The identity is read before the
     * marker: a restore commits the two together and clears the marker last, so an identity followed by no marker can
     * only be a finished restore, even when a running one commits between these two reads.
     */
    internal fun state(host: FactoryBaselineHost): String {
        val androidId = host.checkin().androidId
        return when {
            host.restoreMarker() != null -> "partial"
            androidId > 0 -> "provisioned"
            host.googleAccounts().any(host::isDevice) -> "partial"
            else -> "empty"
        }
    }

    internal fun seal(host: FactoryBaselineHost) {
        val baseline = buildBaseline(host) ?: return
        val payload = encode(baseline)
        try {
            // Never seal what a restore would refuse.
            if (parse(payload) == null) return
            // Core is still restoring from the baseline it holds; a half-finished restore does not replace it.
            if (host.restoreMarker() != null) return
            val digest = sha256(payload)
            if (host.sealedDigest() == digest) return
            when (host.corePin()) {
                CorePin.ABSENT -> return
                CorePin.MISMATCH -> {
                    Log.w(TAG, PROVIDER_MISMATCH)
                    return
                }
                CorePin.OK -> Unit
            }
            val result = try {
                host.sealToCore(payload)
            } catch (e: Exception) {
                Log.w(TAG, "Core did not take the seal: ${e.javaClass.simpleName}")
                return
            }
            if (result == "ok") host.storeSealed(digest, identityOf(baseline.androidId, baseline.securityToken))
        } finally {
            payload.fill(0)
        }
    }

    /**
     * What to seal: the single device account, or the check-in alone on a phone without one. Null when this phone has
     * nothing complete to seal: a device account that is not registered yet is not a phone without one.
     */
    internal fun buildBaseline(host: FactoryBaselineHost): Baseline? {
        // The identity first: a restore adds the account before it, so an identity read here never misses its account.
        val info = host.checkin()
        if (info.androidId <= 0 || info.securityToken == 0L) return null
        val devices = host.googleAccounts().filter(host::isDevice)
        val account = if (devices.isEmpty()) null
            else devices.singleOrNull()?.let { sealedAccount(host, it, info.androidId) } ?: return null
        return Baseline(
            androidId = info.androidId,
            securityToken = info.securityToken,
            digest = info.digest,
            lastCheckin = info.lastCheckin,
            versionInfo = info.versionInfo,
            deviceDataVersionInfo = info.deviceDataVersionInfo,
            enabled = host.checkinEnabled(),
            account = account,
        )
    }

    private fun sealedAccount(host: FactoryBaselineHost, account: Account, androidId: Long): BaselineAccount? {
        if (!host.enrollmentAccepted(account.name, androidId)) return null
        val masterToken = host.password(account)?.takeIf { it.isNotEmpty() } ?: return null
        val userData = linkedMapOf(DeviceAccount.MARKER to "1")
        for (key in listOf(GOOGLE_USER_ID, SERVICES)) {
            host.userData(account, key)?.takeIf { it.isNotEmpty() }?.let { userData[key] = it }
        }
        return BaselineAccount(EnrollmentSession.keyFor(account.name, androidId), account.name, masterToken, userData)
    }

    /**
     * Applies a sealed baseline to a wiped microG: the account and receipt if it has them, then the identity with a marker
     * in one commit, then push and check-in. The marker stays until both are durably on, so a restore that stops early reads as `partial`
     * and the next attempt finishes it. Never waits for the lock: Core bounds this call and retries `busy`.
     */
    internal fun restore(host: FactoryBaselineHost, payload: ByteArray): String {
        val baseline = parse(payload) ?: return INVALID_BASELINE
        return try {
            host.tryCheckinLock { restoreLocked(host, baseline) } ?: BUSY
        } catch (e: Exception) {
            // The class name only. Whatever was saved stays, and the next attempt resumes from it.
            Log.w(TAG, "Restore deferred: ${e.javaClass.simpleName}")
            BUSY
        }
    }

    private fun restoreLocked(host: FactoryBaselineHost, baseline: Baseline): String {
        val stored = host.checkin().androidId
        val marker = host.restoreMarker()
        if (stored > 0) {
            if (marker == null) return TARGET_PROVISIONED
            // An earlier restore stopped after saving its identity. Finish it whatever this payload holds: the identity
            // on disk is never replaced, and only the same baseline counts as applied.
            finishRestore(host)
            return if (marker == baseline.restoreMarker && stored == baseline.androidId) APPLIED else TARGET_PROVISIONED
        }
        if (marker != null) host.clearRestoreMarker()
        val outcome = applyIdentity(host, baseline)
        if (outcome == APPLIED) finishRestore(host)
        return outcome
    }

    private fun finishRestore(host: FactoryBaselineHost) {
        host.enableGcm()
        host.enableCheckin()
        host.clearRestoreMarker()
    }

    private fun applyIdentity(host: FactoryBaselineHost, baseline: Baseline): String {
        // A check-in-only baseline neither reads nor changes accounts: whoever's they are, the ID is the phone's own.
        val refused = baseline.account?.let { applyAccount(host, it) }
        if (refused != null) return refused
        // An aged time makes TriggerReceiver check in now; the initial digest makes that check-in refill GServices.
        val aged = maxOf(0L, minOf(baseline.lastCheckin, host.now() - CheckinService.REGULAR_CHECKIN_INTERVAL - 60_000L))
        host.writeCheckin(
            LastCheckinInfo(
                aged,
                baseline.androidId,
                baseline.securityToken,
                SettingsContract.CheckIn.INITIAL_DIGEST,
                baseline.versionInfo,
                baseline.deviceDataVersionInfo,
            ),
            baseline.restoreMarker,
        )
        return APPLIED
    }

    /** Null when the account and its receipt are in place, else the outcome that ends this attempt. */
    private fun applyAccount(host: FactoryBaselineHost, account: BaselineAccount): String? {
        val accounts = host.googleAccounts()
        val devices = accounts.filter(host::isDevice)
        if (devices.any { it.name != account.name }) return TARGET_PROVISIONED
        if (devices.isEmpty()) {
            // An unmarked account of this name belongs to the owner and is never adopted.
            if (accounts.any { it.name == account.name }) return TARGET_PROVISIONED
            val added = try {
                host.addAccount(Account(account.name, GOOGLE), account.masterToken, account.userData)
            } catch (_: SecurityException) {
                false
            }
            if (!added) return BUSY
        }
        host.hideFromApps()
        return if (host.restoreEnrollment(account.enrollmentKey)) null else BUSY
    }

    internal fun pinCore(provider: ProviderInfo?): CorePin = when {
        provider == null -> CorePin.ABSENT
        provider.packageName == CORE_PACKAGE &&
            (provider.applicationInfo?.flags ?: 0) and ApplicationInfo.FLAG_SYSTEM != 0 -> CorePin.OK
        else -> CorePin.MISMATCH
    }

    internal fun encode(baseline: Baseline): ByteArray {
        val out = StringWriter()
        JsonWriter(out).use { json ->
            json.beginObject()
            json.name("schema").value(if (baseline.account == null) CHECKIN_ONLY_SCHEMA else ACCOUNT_SCHEMA)
            json.name("checkin").beginObject()
            json.name("androidId").value(baseline.androidId.toString())
            json.name("securityToken").value(baseline.securityToken.toString())
            json.name("digest").value(baseline.digest)
            json.name("lastCheckin").value(baseline.lastCheckin)
            json.name("versionInfo").value(baseline.versionInfo)
            json.name("deviceDataVersionInfo").value(baseline.deviceDataVersionInfo)
            json.name("enabled").value(baseline.enabled)
            json.endObject()
            baseline.account?.let { encodeAccount(json, it) }
            json.endObject()
        }
        return out.toString().toByteArray(Charsets.UTF_8)
    }

    private fun encodeAccount(json: JsonWriter, account: BaselineAccount) {
        json.name("enrollment").beginObject()
        json.name("key").value(account.enrollmentKey)
        json.name("status").value("accepted")
        json.endObject()
        json.name("deviceAccount").beginObject()
        json.name("name").value(account.name)
        json.name("masterToken").value(account.masterToken)
        json.name("userData").beginObject()
        for (key in USER_DATA_KEYS) account.userData[key]?.let { json.name(key).value(it) }
        json.endObject()
        json.endObject()
    }

    /** The validated baseline, or null for anything outside the sealed schema. */
    internal fun parse(bytes: ByteArray): Baseline? {
        if (bytes.size > MAX_BYTES) return null
        return try {
            decode(bytes)
        } catch (_: Exception) {
            null
        }
    }

    private fun decode(bytes: ByteArray): Baseline? {
        val root = JSONObject(Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString())
        val withAccount = when (root.opt("schema")) {
            ACCOUNT_SCHEMA -> true
            CHECKIN_ONLY_SCHEMA -> false
            else -> return null
        }
        if (root.fieldNames() != if (withAccount) ACCOUNT_KEYS else CHECKIN_ONLY_KEYS) return null
        val checkin = root.opt("checkin") as? JSONObject ?: return null
        if (checkin.fieldNames() != CHECKIN_KEYS) return null

        val androidId = decimal(checkin.opt("androidId"))?.takeIf { it > 0 } ?: return null
        val securityToken = decimal(checkin.opt("securityToken"))?.takeIf { it != 0L } ?: return null
        val digest = checkinText(checkin.opt("digest")) ?: return null
        val lastCheckin = (checkin.opt("lastCheckin") as? Number)?.takeIf { it is Int || it is Long }?.toLong()
            ?.takeIf { it >= 0 } ?: return null
        val versionInfo = checkinText(checkin.opt("versionInfo")) ?: return null
        val deviceDataVersionInfo = checkinText(checkin.opt("deviceDataVersionInfo")) ?: return null
        val enabled = checkin.opt("enabled") as? Boolean ?: return null
        val account = if (withAccount) decodeAccount(root, androidId) ?: return null else null
        return Baseline(
            androidId, securityToken, digest, lastCheckin, versionInfo, deviceDataVersionInfo, enabled, account,
        )
    }

    private fun decodeAccount(root: JSONObject, androidId: Long): BaselineAccount? {
        val enrollment = root.opt("enrollment") as? JSONObject ?: return null
        val device = root.opt("deviceAccount") as? JSONObject ?: return null
        if (enrollment.fieldNames() != ENROLLMENT_KEYS || device.fieldNames() != DEVICE_KEYS) return null
        val name = (device.opt("name") as? String)
            ?.takeIf { it.length in 1..MAX_NAME && it.all { c -> c in '!'..'~' } } ?: return null
        val masterToken = (device.opt("masterToken") as? String)
            ?.takeIf { it.length in 1..MAX_TOKEN && it.all { c -> c in ' '..'~' } } ?: return null
        val sealedUserData = device.opt("userData") as? JSONObject ?: return null
        if (!USER_DATA_KEYS.containsAll(sealedUserData.fieldNames())) return null
        val userData = LinkedHashMap<String, String>()
        for (key in USER_DATA_KEYS) {
            if (sealedUserData.has(key)) userData[key] = text(sealedUserData.opt(key), MAX_USER_DATA) ?: return null
        }
        if (userData[DeviceAccount.MARKER] != "1") return null

        val key = (enrollment.opt("key") as? String)?.takeIf(ENROLLMENT_KEY::matches) ?: return null
        if (enrollment.opt("status") != "accepted" || key != EnrollmentSession.keyFor(name, androidId)) return null
        return BaselineAccount(key, name, masterToken, userData)
    }

    private fun checkinText(value: Any?): String? = text(value, MAX_CHECKIN_TEXT)
    private fun text(value: Any?, max: Int): String? =
        (value as? String)?.takeIf { it.length <= max && it.indexOf('\u0000') < 0 }

    private fun decimal(value: Any?): Long? = (value as? String)?.takeIf(DECIMAL::matches)?.toLongOrNull()

    private fun JSONObject.fieldNames(): Set<String> = keys().asSequence().toSet()

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** Private preferences that hold only digests: of the last payload Core accepted, and of the ID and token in it. */
    internal fun preferences(context: Context) =
        @Suppress("DEPRECATION") context.getSharedPreferences(PREFERENCES, Context.MODE_MULTI_PROCESS)

    internal fun sealedDigestOf(context: Context): String? = preferences(context).getString(SEALED_DIGEST, null)

    internal fun sealedIdentityOf(context: Context): String? = preferences(context).getString(SEALED_IDENTITY, null)

    internal fun storeSealed(context: Context, digest: String, identity: String) {
        preferences(context).edit().putString(SEALED_DIGEST, digest).putString(SEALED_IDENTITY, identity).commit()
    }
}

internal enum class CorePin { OK, ABSENT, MISMATCH }

/** The sealed identity. A plain class on purpose: it has no generated toString that could print the token. */
internal class Baseline(
    val androidId: Long,
    val securityToken: Long,
    val digest: String,
    val lastCheckin: Long,
    val versionInfo: String,
    val deviceDataVersionInfo: String,
    val enabled: Boolean,
    /** Null on a phone without the device account. */
    val account: BaselineAccount?,
) {
    /** Names this baseline in an unfinished restore. No account has an empty name, so the two kinds never share one. */
    val restoreMarker: String get() = account?.enrollmentKey ?: EnrollmentSession.keyFor("", androidId)
}

/** The device account and its accepted receipt. Also without a generated toString. */
internal class BaselineAccount(
    val enrollmentKey: String,
    val name: String,
    val masterToken: String,
    val userData: Map<String, String>,
)

/** The Android calls seal and restore make, kept apart so their order and refusals can be tested on a host. */
internal interface FactoryBaselineHost {
    fun now(): Long
    fun checkin(): LastCheckinInfo
    fun checkinEnabled(): Boolean
    fun googleAccounts(): List<Account>
    fun isDevice(account: Account): Boolean
    fun password(account: Account): String?
    fun userData(account: Account, key: String): String?
    fun enrollmentAccepted(name: String, androidId: Long): Boolean
    fun sealedDigest(): String?
    /** The ID and token Core last accepted, as a digest. */
    fun sealedIdentity(): String?
    fun storeSealed(digest: String, identity: String)
    fun corePin(): CorePin
    fun sealToCore(payload: ByteArray): String?
    fun addAccount(account: Account, masterToken: String, userData: Map<String, String>): Boolean
    fun hideFromApps()
    fun restoreEnrollment(key: String): Boolean
    /** Saves the identity and the restore marker in one durable commit, or throws. */
    fun writeCheckin(info: LastCheckinInfo, restoreMarker: String)
    fun restoreMarker(): String?
    fun clearRestoreMarker()
    /** Runs [block] holding the cross-process check-in lock, or returns null at once when it is taken. */
    fun tryCheckinLock(block: () -> String): String?
    /** Both save the flag durably before returning, or throw. */
    fun enableGcm()
    fun enableCheckin()
}

internal class AndroidFactoryBaselineHost(private val context: Context) : FactoryBaselineHost {
    private val accounts get() = AccountManager.get(context)

    override fun now() = System.currentTimeMillis()
    override fun checkin() = LastCheckinInfo.read(context)
    override fun checkinEnabled() = CheckinPreferences.isEnabled(context)
    override fun googleAccounts() = accounts.getAccountsByType("com.google").toList()
    override fun isDevice(account: Account) = DeviceAccount.isDevice(context, account)
    override fun password(account: Account): String? = accounts.getPassword(account)
    override fun userData(account: Account, key: String): String? = accounts.getUserData(account, key)
    override fun enrollmentAccepted(name: String, androidId: Long) = EnrollmentSession(context, name, androidId).accepted
    override fun sealedDigest() = FactoryBaseline.sealedDigestOf(context)
    override fun sealedIdentity() = FactoryBaseline.sealedIdentityOf(context)
    override fun storeSealed(digest: String, identity: String) = FactoryBaseline.storeSealed(context, digest, identity)
    override fun corePin() =
        FactoryBaseline.pinCore(context.packageManager.resolveContentProvider(FactoryBaseline.CORE_AUTHORITY, 0))

    override fun sealToCore(payload: ByteArray): String? = context.contentResolver.call(
        Uri.parse("content://${FactoryBaseline.CORE_AUTHORITY}"), "seal_microg", null,
        Bundle().apply {
            putInt("schema", 1)
            putByteArray("microg", payload)
        },
    )?.getString("result")

    override fun addAccount(account: Account, masterToken: String, userData: Map<String, String>): Boolean {
        val extras = Bundle().apply { userData.forEach { (key, value) -> putString(key, value) } }
        return accounts.addAccountExplicitly(account, masterToken, extras)
    }

    override fun hideFromApps() = DeviceAccount.hideFromApps(context)
    override fun restoreEnrollment(key: String) = EnrollmentSession.restoreAccepted(context, key)
    override fun writeCheckin(info: LastCheckinInfo, restoreMarker: String) {
        info.write(context, restoreMarker)
    }

    override fun restoreMarker() = LastCheckinInfo.restoreMarker(context)
    override fun clearRestoreMarker() = LastCheckinInfo.clearRestoreMarker(context)
    override fun tryCheckinLock(block: () -> String): String? {
        val held = CheckinLock.tryAcquire(FactoryBaseline.lockFile(context)) ?: return null
        try {
            return block()
        } finally {
            held.release()
        }
    }

    override fun enableGcm() = GcmPrefs.enableDurably(context)
    override fun enableCheckin() = CheckinPreferences.enableDurably(context)
}
