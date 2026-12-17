// Modified by Cyclon in 2026: full GMS 26.45.31 parity CryptAuth v2 enrollment (PublicKey + authzen +
// FeatureMetadata(AUTHZEN), unified GMS InstanceID, gRPC Enrollment service, ClientDirective scheduling).
package org.microg.gms.cryptauth

import android.accounts.Account
import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Build as AndroidBuild
import android.provider.Settings
import android.util.Base64
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.PendingIntentCompat
import com.google.android.gms.BuildConfig
import com.google.android.gms.common.Scopes
import com.google.android.gms.droidguard.DroidGuardClient
import com.google.android.gms.tasks.await
import cryptauthv2.ApplicationSpecificMetadata
import cryptauthv2.ClientAppMetadata
import cryptauthv2.ClientMetadata
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okio.ByteString.Companion.toByteString
import org.microg.gms.auth.AuthConstants
import org.microg.gms.auth.AuthManager
import org.microg.gms.auth.appcert.AppCertManager
import org.microg.gms.auth.authzen.authZenKeys
import org.microg.gms.checkin.LastCheckinInfo
import org.microg.gms.common.Constants
import org.microg.gms.common.DeviceConfiguration
import org.microg.gms.common.Utils
import org.microg.gms.constellation.ConstellationIidTokens
import org.microg.gms.constellation.DEFAULT_IID_SCOPE
import org.microg.gms.constellation.dropGmsInstanceIdToken
import org.microg.gms.constellation.gmsInstanceIdToken
import org.microg.gms.cyclon.DeviceAccount
import org.microg.gms.gcm.ACTION_GCM_REGISTER_ALL_ACCOUNTS
import org.microg.gms.profile.Build
import java.io.PrintWriter
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.roundToInt

private const val TAG = "CryptAuthFlow"

internal const val CRYPTAUTH_IID_SENDER = "16502139086"
internal const val GMS_GCM_NOTIFICATION_SENDER = "745476177629"

private const val RSA_KEY_SIZE = 2048
private const val AFTER_REQUEST_DELAY = 5000L
private const val DROIDGUARD_TIMEOUT_MILLIS = 10_000L
private const val SPATULA_TIMEOUT_MILLIS = 5_000L
private const val CRYPTAUTH_UPKEEP_ALARM_REQUEST_CODE = 0x43525950 // "CRYP"

suspend fun Context.sendDeviceScreenlockState(account: Account): Boolean = sendDeviceScreenlockState(account.name)

/**
 * Workspace screen-lock proof entry point (called by `ErrorResolver`). Uses the unified GMS-parity
 * CryptAuth v2 enrollment flow so Workspace accounts receive both screen-lock proof and `PublicKey` +
 * `authzen` enrollment, and preserves `CryptAuthHttpException` propagation for 429 backoff.
 */
suspend fun Context.sendDeviceScreenlockState(accountName: String): Boolean {
    val result = enrollAccountWithCryptAuth(
        accountName = accountName,
        gcmRegId = null,
        invocationReason = ClientMetadata.InvocationReason.NEW_ACCOUNT,
        force = true,
        rethrowHttpErrors = true,
    )
    if (result.succeeded) {
        delay(AFTER_REQUEST_DELAY)
        return true
    }
    return false
}

/**
 * Keeps CryptAuth v2 enrollment (`["PublicKey", "authzen"]` + `FeatureMetadata(AUTHZEN)`) current
 * for every visible Google account on the phone (excluding Cyclon's hidden device account).
 * Failure-isolated per account so a single failure never blocks other accounts, Chime, or GNOTS.
 */
suspend fun Context.ensureAllAccountsCryptAuthEnrolled(
    gcmRegId: String,
    invocationReason: ClientMetadata.InvocationReason,
    force: Boolean = false,
): Int {
    val visibleAccounts = DeviceAccount.googleAccounts(this)
    cleanupRemovedAccountCryptAuthState(visibleAccounts.map { it.name }.toSet())
    var enrolledCount = 0
    for (account in visibleAccounts) {
        val ok = runCatching {
            enrollAccountWithCryptAuth(
                accountName = account.name,
                gcmRegId = gcmRegId,
                invocationReason = invocationReason,
                force = force,
                rethrowHttpErrors = false,
            ).succeeded
        }.onFailure {
            Log.w(TAG, "Background CryptAuth enrollment failed: ${it.javaClass.simpleName}")
        }.getOrDefault(false)
        if (ok) enrolledCount++
    }
    scheduleNextCryptAuthUpkeep(visibleAccounts)
    return enrolledCount
}

/**
 * Schedules a single coalesced `AlarmManager` wakeup for the earliest pending CryptAuth retry
 * (`nextRetryAfterMillis`) or server-directed check-in (`nextCheckinMillis`) across visible accounts,
 * or cancels any existing alarm if no accounts remain.
 */
internal fun Context.scheduleNextCryptAuthUpkeep(visibleAccounts: Array<Account> = DeviceAccount.googleAccounts(this)) {
    runCatching {
        val alarmManager = getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val broadcastIntent = Intent(ACTION_GCM_REGISTER_ALL_ACCOUNTS).setPackage(Constants.GMS_PACKAGE_NAME)
        val pendingIntent = PendingIntentCompat.getBroadcast(
            this,
            CRYPTAUTH_UPKEEP_ALARM_REQUEST_CODE,
            broadcastIntent,
            PendingIntent.FLAG_UPDATE_CURRENT,
            false,
        ) ?: return
        val stateStore = cryptAuthStateStore()
        val states = visibleAccounts.mapNotNull { stateStore.read(it.name) }
        val nextAt = nextCryptAuthScheduleTimeMillis(states, System.currentTimeMillis())
        if (nextAt != null) {
            alarmManager.set(AlarmManager.RTC, nextAt, pendingIntent)
        } else {
            alarmManager.cancel(pendingIntent)
        }
    }.onFailure {
        Log.w(TAG, "Failed to schedule CryptAuth upkeep alarm: ${it.javaClass.simpleName}")
    }
}

/** Count of visible Google accounts with both an enrolled `PublicKey` and an active `authzen` key. */
internal fun Context.cryptAuthEnrolledAccountCount(): Int {
    val azKeys = authZenKeys()
    return DeviceAccount.googleAccounts(this).count { account ->
        getCryptAuthUserKey(account.name) != null && azKeys.keys(account.name).active != null
    }
}

/** Redacted CryptAuth / InstanceID status summary for `McsService.dump` (booleans/counts only). */
internal fun Context.dumpCryptAuthSummary(writer: PrintWriter) {
    val visible = DeviceAccount.googleAccounts(this)
    val azKeys = authZenKeys()
    val stateStore = cryptAuthStateStore()
    val iid = runCatching { ConstellationIidTokens.get(this) }.getOrNull()
    val gcmPrefs = getSharedPreferences("com.google.android.gcm", Context.MODE_PRIVATE)
    val gcmReg = gcmPrefs.getString("regId", null)
    val cached745 = iid?.cachedToken(GMS_GCM_NOTIFICATION_SENDER, DEFAULT_IID_SCOPE)?.token
    val cached165 = iid?.cachedToken(CRYPTAUTH_IID_SENDER, DEFAULT_IID_SCOPE)?.token
    val iidAligned = gcmReg != null && cached745 != null && gcmReg == cached745 &&
        iid.instanceId().let { gcmReg.startsWith("$it:") }
    val pkCount = visible.count { getCryptAuthUserKey(it.name) != null }
    val azCount = visible.count { azKeys.keys(it.name).active != null }
    val outcomes = visible.mapIndexed { idx, acct ->
        val st = stateStore.read(acct.name)
        "acct#$idx:${st?.lastOutcome ?: "none"}(pk=${getCryptAuthUserKey(acct.name) != null},az=${azKeys.keys(acct.name).active != null})"
    }.joinToString(" ")
    writer.println("CryptAuth / GMS InstanceID summary (redacted):")
    writer.println("  iid_aligned=$iidAligned gcm_745_cached=${cached745 != null} cryptauth_165_cached=${cached165 != null} visible_accounts=${visible.size} public_key=$pkCount authzen=$azCount")
    if (outcomes.isNotEmpty()) writer.println("  accounts: $outcomes")
}

internal suspend fun Context.enrollAccountWithCryptAuth(
    accountName: String,
    gcmRegId: String?,
    invocationReason: ClientMetadata.InvocationReason,
    force: Boolean,
    rethrowHttpErrors: Boolean,
): CryptAuthEnrollmentResult {
    val checkinInfo = LastCheckinInfo.read(this)
    if (checkinInfo.androidId == 0L) {
        Log.w(TAG, "Device is not checked in (androidId=0). Skipping CryptAuth enrollment.")
        return CryptAuthEnrollmentResult(CryptAuthEnrollmentOutcome.FAILED, publicKeyEnrolled = false, authzenKeyEnrolled = false)
    }

    val effectiveGcmRegId = gcmRegId ?: runCatching {
        gmsInstanceIdToken(GMS_GCM_NOTIFICATION_SENDER, DEFAULT_IID_SCOPE).token
    }.getOrNull()
    if (effectiveGcmRegId.isNullOrEmpty()) {
        Log.w(TAG, "No GMS 745476177629 registration id available; skipping CryptAuth enrollment.")
        return CryptAuthEnrollmentResult(CryptAuthEnrollmentOutcome.FAILED, publicKeyEnrolled = false, authzenKeyEnrolled = false)
    }

    val screenlock = isLockscreenConfigured()
    val stateStore = cryptAuthStateStore()
    val azKeys = authZenKeys()
    val hasPk = getCryptAuthUserKey(accountName) != null
    val hasAz = azKeys.keys(accountName).active != null
    val hasCryptAuthIid = runCatching {
        ConstellationIidTokens.get(this).cachedToken(CRYPTAUTH_IID_SENDER, DEFAULT_IID_SCOPE, checkinInfo.androidId) != null
    }.getOrDefault(true)
    val regIdSha = CryptAuthCrypto.sha256Hex(effectiveGcmRegId)
    val currentState = stateStore.read(accountName)

    if (!needsCryptAuthEnrollment(currentState, hasPk, hasAz, regIdSha, screenlock, System.currentTimeMillis(), force, hasCryptAuthIid)) {
        return CryptAuthEnrollmentResult(
            outcome = CryptAuthEnrollmentOutcome.SYNCED_NO_NEW_KEYS,
            publicKeyEnrolled = hasPk,
            authzenKeyEnrolled = hasAz,
        )
    }

    val enroller = CryptAuthEnroller(
        publicKeyStore = ContextPublicKeyStore(this),
        authZenKeys = azKeys,
        stateStore = stateStore,
    )

    // Serialize per account across threads and GmsCore processes; skip non-forced run if already enrolling.
    return withContext(Dispatchers.IO) {
        val locked = withCryptAuthLock("enroll", accountName, wait = force) {
            runBlocking {
                val insidePk = getCryptAuthUserKey(accountName) != null
                val insideAz = azKeys.keys(accountName).active != null
                val insideCryptAuthIid = runCatching {
                    ConstellationIidTokens.get(this@enrollAccountWithCryptAuth)
                        .cachedToken(CRYPTAUTH_IID_SENDER, DEFAULT_IID_SCOPE, checkinInfo.androidId) != null
                }.getOrDefault(true)
                val insideState = stateStore.read(accountName)
                if (!needsCryptAuthEnrollment(insideState, insidePk, insideAz, regIdSha, screenlock, System.currentTimeMillis(), force, insideCryptAuthIid)) {
                    return@runBlocking CryptAuthEnrollmentResult(
                        outcome = CryptAuthEnrollmentOutcome.SYNCED_NO_NEW_KEYS,
                        publicKeyEnrolled = insidePk,
                        authzenKeyEnrolled = insideAz,
                    )
                }

                var authToken = authenticateForCryptAuth(accountName)
                if (authToken.isNullOrEmpty()) {
                    Log.w(TAG, "CryptAuth OAuth authentication failed.")
                    enroller.recordFailure(accountName, rateLimited = false, outcomeTag = "auth_failed")
                    return@runBlocking CryptAuthEnrollmentResult(CryptAuthEnrollmentOutcome.FAILED, insidePk, insideAz)
                }

                val spatulaHeader = runCatching {
                    withTimeoutOrNull(SPATULA_TIMEOUT_MILLIS) {
                        AppCertManager(this@enrollAccountWithCryptAuth).getSpatulaHeader(Constants.GMS_PACKAGE_NAME)
                    }
                }.getOrNull()

                // Try once; if CryptAuth rejects the 16502139086 Instance ID token (gRPC FAILED_PRECONDITION,
                // atfk.java:72) or cached OAuth token (UNAUTHENTICATED / 401), refresh and retry once.
                var forceIidRefresh = false
                for (attempt in 1..2) {
                    val cryptAuthIid = runCatching {
                        gmsInstanceIdToken(CRYPTAUTH_IID_SENDER, DEFAULT_IID_SCOPE, forceRefresh = forceIidRefresh)
                    }.onFailure {
                        Log.w(TAG, "Failed to obtain CryptAuth Instance ID token: ${it.javaClass.simpleName}")
                    }.getOrNull()
                    if (cryptAuthIid == null) {
                        enroller.recordFailure(accountName, rateLimited = false, outcomeTag = "iid_failed")
                        return@runBlocking CryptAuthEnrollmentResult(CryptAuthEnrollmentOutcome.FAILED, insidePk, insideAz)
                    }

                    val clientAppMetadata = buildClientAppMetadata(
                        checkinInfo = checkinInfo,
                        instanceId = cryptAuthIid.instanceId,
                        instanceIdToken = cryptAuthIid.token,
                        gcmRegId = effectiveGcmRegId,
                        screenlock = screenlock,
                    )
                    val transport = CryptAuthGrpcTransport(oauthToken = authToken!!, spatulaHeader = spatulaHeader)
                    try {
                        return@runBlocking enroller.enroll(
                            accountName = accountName,
                            transport = transport,
                            clientAppMetadata = clientAppMetadata,
                            invocationReason = invocationReason,
                            gcmRegId = effectiveGcmRegId,
                            screenlock = screenlock,
                        )
                    } catch (e: CryptAuthInvalidInstanceIdTokenException) {
                        Log.w(TAG, "CryptAuth rejected Instance ID token (attempt $attempt); refreshing.")
                        dropGmsInstanceIdToken(CRYPTAUTH_IID_SENDER, DEFAULT_IID_SCOPE)
                        forceIidRefresh = true
                        if (attempt == 2) {
                            enroller.recordFailure(accountName, rateLimited = false, outcomeTag = "invalid_iid_token")
                            if (rethrowHttpErrors) throw CryptAuthHttpException(400, e.message)
                            return@runBlocking CryptAuthEnrollmentResult(CryptAuthEnrollmentOutcome.FAILED, insidePk, insideAz)
                        }
                    } catch (e: CryptAuthHttpException) {
                        if (e.code == 401 && attempt == 1) {
                            Log.w(TAG, "CryptAuth returned UNAUTHENTICATED; invalidating OAuth token and retrying.")
                            invalidateCryptAuthToken(accountName, authToken!!)
                            authToken = authenticateForCryptAuth(accountName)
                            if (!authToken.isNullOrEmpty()) continue
                        }
                        val rateLimited = e.code == 429
                        Log.w(TAG, "CryptAuth enrollment refused with code ${e.code}.")
                        enroller.recordFailure(accountName, rateLimited = rateLimited, outcomeTag = "http_${e.code}")
                        if (rethrowHttpErrors) throw e
                        return@runBlocking CryptAuthEnrollmentResult(CryptAuthEnrollmentOutcome.FAILED, insidePk, insideAz)
                    } catch (e: Exception) {
                        Log.w(TAG, "CryptAuth enrollment error: ${e.javaClass.simpleName}")
                        enroller.recordFailure(accountName, rateLimited = false, outcomeTag = "error_${e.javaClass.simpleName}")
                        return@runBlocking CryptAuthEnrollmentResult(CryptAuthEnrollmentOutcome.FAILED, insidePk, insideAz)
                    }
                }
                CryptAuthEnrollmentResult(CryptAuthEnrollmentOutcome.FAILED, insidePk, insideAz)
            }
        }
        try {
            locked ?: CryptAuthEnrollmentResult(CryptAuthEnrollmentOutcome.SYNCED_NO_NEW_KEYS, hasPk, hasAz)
        } finally {
            scheduleNextCryptAuthUpkeep()
        }
    }
}

private suspend fun Context.buildClientAppMetadata(
    checkinInfo: LastCheckinInfo,
    instanceId: String,
    instanceIdToken: String,
    gcmRegId: String,
    screenlock: Boolean,
): ClientAppMetadata {
    val deviceConfig = DeviceConfiguration(this)
    val pm = packageManager
    val hasStrongBox = pm.hasSystemFeature("android.hardware.strongbox_keystore")
    val hasBle = pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)
    val hasBt = pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH)
    val hasMobileData = runCatching {
        @Suppress("DEPRECATION")
        (getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)?.getNetworkInfo(ConnectivityManager.TYPE_MOBILE) != null
    }.getOrDefault(pm.hasSystemFeature(PackageManager.FEATURE_TELEPHONY))
    val notificationsEnabled = runCatching {
        NotificationManagerCompat.from(this).areNotificationsEnabled()
    }.getOrDefault(true)
    val mandatoryBiometrics = runCatching {
        Settings.Secure.getInt(contentResolver, "mandatory_biometrics", 0) != 0
    }.getOrDefault(false)
    val biometricsEnrolled = isBiometricsEnrolled()
    val localeTag = if (AndroidBuild.VERSION.SDK_INT >= 24) {
        Locale.getDefault().toLanguageTag()
    } else {
        Utils.getLocale(this).toString().replace("_", "-")
    }
    val softwareVersion = runCatching {
        packageManager.getPackageInfo(Constants.GMS_PACKAGE_NAME, 0).versionName
    }.getOrNull()?.takeIf { it.isNotEmpty() } ?: "%09d".format(Constants.GMS_VERSION_CODE).let {
        "${it.substring(0, 2)}.${it.substring(2, 4)}.${it.substring(4, 6)} (260400-0)"
    }

    val droidGuardResponse = runCatching {
        withTimeoutOrNull(DROIDGUARD_TIMEOUT_MILLIS) {
            val args = hashMapOf(
                "instanceId" to CryptAuthCrypto.droidGuardHashInstanceId(instanceId),
                "deviceId" to CryptAuthCrypto.droidGuardHashDeviceId(checkinInfo.androidId),
            )
            DroidGuardClient.getResults(this@buildClientAppMetadata, "cryptauth_synckeys_request", args).await()
        }
    }.getOrNull().orEmpty()

    return ClientAppMetadata(
        application_specific_metadata = listOf(
            ApplicationSpecificMetadata(
                gcm_registration_id = gcmRegId.toByteArray(Charsets.UTF_8).toByteString(),
                notification_enabled = notificationsEnabled,
                device_software_version = softwareVersion,
                device_software_version_code = Constants.GMS_VERSION_CODE.toLong(),
                device_software_package = Constants.GMS_PACKAGE_NAME,
            )
        ),
        instance_id = instanceId,
        instance_id_token = instanceIdToken,
        android_device_id = checkinInfo.androidId,
        locale = localeTag,
        device_os_version = Build.DISPLAY ?: "",
        device_os_version_code = Build.VERSION.SDK_INT.toLong(),
        device_os_release = Build.VERSION.RELEASE ?: "",
        device_os_codename = Build.VERSION.CODENAME ?: "",
        device_display_diagonal_mils = (deviceConfig.diagonalInch * 1000).roundToInt(),
        device_model = Build.MODEL ?: "",
        device_manufacturer = Build.MANUFACTURER ?: "",
        device_type = ClientAppMetadata.DeviceType.ANDROID,
        using_secure_screenlock = screenlock,
        bluetooth_radio_supported = hasBt,
        ble_radio_supported = hasBle,
        mobile_data_supported = hasMobileData,
        feature_metadata = listOf(CryptAuthCrypto.authZenFeatureMetadata()),
        hardware_user_presence_supported = hasStrongBox,
        dedicated_secure_element_supported = hasStrongBox,
        droid_guard_response = droidGuardResponse,
        biometrics_enrolled = biometricsEnrolled,
        mandatory_biometrics = mandatoryBiometrics,
    )
}

private fun Context.isBiometricsEnrolled(): Boolean = runCatching {
    if (AndroidBuild.VERSION.SDK_INT >= 29) {
        val bm = getSystemService(android.hardware.biometrics.BiometricManager::class.java)
        if (AndroidBuild.VERSION.SDK_INT >= 30) {
            bm?.canAuthenticate(android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_WEAK) ==
                android.hardware.biometrics.BiometricManager.BIOMETRIC_SUCCESS
        } else {
            @Suppress("DEPRECATION")
            bm?.canAuthenticate() == android.hardware.biometrics.BiometricManager.BIOMETRIC_SUCCESS
        }
    } else {
        false
    }
}.getOrDefault(false)

private fun Context.cleanupRemovedAccountCryptAuthState(activeAccountNames: Set<String>) {
    // Only remove state files whose account hash is no longer in the visible account list.
    val activeHashes = activeAccountNames.map { CryptAuthCrypto.sha256Hex(it) }.toSet()
    val base = if (AndroidBuild.VERSION.SDK_INT >= 21) noBackupFilesDir else filesDir
    val stateDir = java.io.File(base, "cryptauth_state")
    if (stateDir.isDirectory) {
        stateDir.listFiles()?.forEach { file ->
            val hash = file.name.removePrefix("state-").removeSuffix(".json")
            if (file.name.startsWith("state-") && file.name.endsWith(".json") && hash !in activeHashes) {
                file.delete()
            }
        }
    }
}

private class ContextPublicKeyStore(private val context: Context) : CryptAuthPublicKeyStore {
    override fun get(accountName: String): CryptAuthUserKey? = context.getCryptAuthUserKey(accountName)
    override fun save(accountName: String, key: CryptAuthUserKey) = context.saveCryptAuthUserKey(accountName, key)
    override fun delete(accountName: String) = context.deleteCryptAuthUserKey(accountName)
}

private suspend fun Context.authenticateForCryptAuth(accountName: String): String? {
    val cryptAuthServiceOauth2 = AuthConstants.SCOPE_OAUTH2 + Scopes.CRYPTAUTH
    val authManager = AuthManager(this, accountName, Constants.GMS_PACKAGE_NAME, cryptAuthServiceOauth2)
    return withContext(Dispatchers.IO) { authManager.requestAuth(false).auth }
}

private suspend fun Context.invalidateCryptAuthToken(accountName: String, token: String) {
    val cryptAuthServiceOauth2 = AuthConstants.SCOPE_OAUTH2 + Scopes.CRYPTAUTH
    val authManager = AuthManager(this, accountName, Constants.GMS_PACKAGE_NAME, cryptAuthServiceOauth2)
    withContext(Dispatchers.IO) { runCatching { authManager.invalidateAuthToken(token) } }
}

/**
 * Generates an app / instance ID based on the hash of the public key of an RSA keypair.
 * Retained for legacy callers/tests; production CryptAuth uses the unified GMS Instance ID.
 */
fun generateAppId(): String {
    val rsaGenerator = KeyPairGenerator.getInstance("RSA")
    rsaGenerator.initialize(RSA_KEY_SIZE)
    val keyPair = rsaGenerator.generateKeyPair()

    val digest = MessageDigest.getInstance("SHA1").digest(keyPair.public.encoded)
    digest[0] = ((112 + (0xF and digest[0].toInt())) and 0xFF).toByte()
    return Base64.encodeToString(
        digest, 0, 8, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
    )
}

fun Context.isLockscreenConfigured(): Boolean {
    val service: KeyguardManager = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
    return if (AndroidBuild.VERSION.SDK_INT >= 23) {
        service.isDeviceSecure
    } else {
        service.isKeyguardSecure
    }
}
