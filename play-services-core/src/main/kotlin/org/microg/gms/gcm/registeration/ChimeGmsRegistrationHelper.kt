// Modified by Cyclon in 2026: no tokens, ids or account names in logs; failed registrations back off;
// GMS 26.45.31 parity (visible accounts only, notification channels & groups, userSerialNumber,
// representativeTargetId, internalTargetId, request fingerprint change detection).
/**
 * SPDX-FileCopyrightText: 2025 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.gcm.registeration

import android.accounts.Account
import android.accounts.AccountManager
import android.app.NotificationManager
import android.content.Context
import android.os.Build as AndroidBuild
import android.os.LocaleList
import android.os.Process
import android.os.UserManager
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.edit
import google.internal.notifications.v1.AppBlockState
import google.internal.notifications.v1.AppRegistration
import google.internal.notifications.v1.AppRegistrationContainer
import google.internal.notifications.v1.AuthWrapper
import google.internal.notifications.v1.Channel
import google.internal.notifications.v1.ChannelGroupStatus
import google.internal.notifications.v1.DeviceRequest
import google.internal.notifications.v1.DeviceType
import google.internal.notifications.v1.FeatureBitmapList
import google.internal.notifications.v1.GmsDeviceContext
import google.internal.notifications.v1.GmsDeviceProfile
import google.internal.notifications.v1.NotificationChannel
import google.internal.notifications.v1.NotificationChannelGroup
import google.internal.notifications.v1.NotificationImportance
import google.internal.notifications.v1.NotificationsApiServiceClient
import google.internal.notifications.v1.RegistrationPayload
import google.internal.notifications.v1.RegistrationReason
import google.internal.notifications.v1.RegistrationRequest
import google.internal.notifications.v1.RegistrationStatus
import google.internal.notifications.v1.SdkType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.microg.gms.checkin.LastCheckinInfo
import org.microg.gms.common.Constants
import org.microg.gms.common.Utils
import org.microg.gms.cryptauth.CryptAuthCrypto
import org.microg.gms.cyclon.DeviceAccount
import org.microg.gms.gcm.AuthHeaderInterceptor
import org.microg.gms.gcm.GMS_NOTS_BASE_URL
import org.microg.gms.gcm.GMS_NOTS_OAUTH_SERVICE
import org.microg.gms.gcm.createGrpcClient
import org.microg.gms.profile.Build
import org.microg.gms.profile.Build.VERSION.SDK_INT
import java.util.Locale
import java.util.TimeZone

private const val TAG = "ChimeGmsRegistration"
private const val DEFAULT_TTL = 15_552_000
private const val DEFAULT_CHANNEL_NUMBER = "-1"
private const val KEY_INTERNAL_TARGET_ID = "__internal_target_id"

internal fun mapNotificationImportance(importance: Int): NotificationImportance = when (importance) {
    NotificationManager.IMPORTANCE_NONE -> NotificationImportance.IMPORTANCE_NONE
    NotificationManager.IMPORTANCE_MIN -> NotificationImportance.IMPORTANCE_MIN
    NotificationManager.IMPORTANCE_LOW -> NotificationImportance.IMPORTANCE_LOW
    NotificationManager.IMPORTANCE_DEFAULT -> NotificationImportance.IMPORTANCE_DEFAULT
    NotificationManager.IMPORTANCE_HIGH -> NotificationImportance.IMPORTANCE_HIGH
    NotificationManager.IMPORTANCE_MAX -> NotificationImportance.IMPORTANCE_MAX
    else -> NotificationImportance.IMPORTANCE_UNSPECIFIED
}

internal fun computeChimeRequestFingerprint(
    regId: String,
    deviceContext: GmsDeviceContext,
    userSerialNumber: Long?,
): String {
    val profile = deviceContext.gmsDeviceProfile
    val channelDesc = profile?.channels.orEmpty()
        .sortedBy { it.channelId.orEmpty() }
        .joinToString(",") { "${it.channelId}:${it.groupId}:${it.importance?.value}" }
    val groupDesc = profile?.channel_groups.orEmpty()
        .sortedBy { it.groupId.orEmpty() }
        .joinToString(",") { "${it.groupId}:${it.channelGroupStatus?.value}" }
    val raw = listOf(
        regId,
        deviceContext.languageTag.orEmpty(),
        deviceContext.timeZoneId.orEmpty(),
        profile?.versionName.orEmpty(),
        profile?.appBlockState?.value?.toString().orEmpty(),
        channelDesc,
        groupDesc,
        userSerialNumber?.toString().orEmpty(),
    ).joinToString("|")
    return CryptAuthCrypto.sha256Hex(raw)
}

class ChimeGmsRegistrationHelper(val context: Context) {
    private val chimeAccountsStore = context.getSharedPreferences("chime_gms_accounts", Context.MODE_PRIVATE)

    /**
     * Registers the visible Google accounts that need it (see [needsChimeRegistration]) for notifications to [regId],
     * GmsCore's registration for Google's notification sender, and returns those tried. Logs carry counts only: no
     * account names, registration ids, tokens, requests or responses.
     */
    suspend fun handleRegistration(regId: String, reason: RegistrationReason = RegistrationReason.ACCOUNT_CHANGED, explicit: Boolean = false): List<Account> {
        clearDeletedAccountRegistration()
        val now = System.currentTimeMillis()
        val visibleAccounts = DeviceAccount.googleAccounts(context)
        val deviceContext = buildDeviceContext()
        val userSerial = readUserSerialNumber()
        val requestHash = computeChimeRequestFingerprint(regId, deviceContext, userSerial)
        val accounts = visibleAccounts.filter {
            needsChimeRegistration(getAccountRegistration(it.name), now, explicit, requestHash)
        }
        if (accounts.isEmpty()) return emptyList()
        Log.d(TAG, "handleRegistration: ${accounts.size} account(s) need registration")
        val authTokens = withContext(Dispatchers.IO) {
            accounts.mapNotNull {
                val authToken = runCatching { AccountManager.get(context).blockingGetAuthToken(it, GMS_NOTS_OAUTH_SERVICE, true) }.getOrNull()
                if (authToken != null) Pair(it.name, authToken) else null
            }
        }
        if (authTokens.size < accounts.size) Log.w(TAG, "handleRegistration: no notifications token for ${accounts.size - authTokens.size} account(s)")
        val response = if (authTokens.isEmpty()) null else withContext(Dispatchers.IO) {
            val request = buildRegistrationRequest(authTokens, reason, regId, deviceContext, userSerial)
            val api = createGrpcClient<NotificationsApiServiceClient>(
                baseUrl = GMS_NOTS_BASE_URL,
                interceptor = AuthHeaderInterceptor(authTokens.first().second)
            )
            runCatching { api.MultiLoginUpdate().executeBlocking(request) }.onFailure {
                Log.w(TAG, "handleRegistration: MultiLoginUpdate failed: ${it.javaClass.simpleName}")
            }.getOrNull()
        }
        response?.internalTargetId?.takeIf { it.isNotEmpty() }?.let { targetId ->
            chimeAccountsStore.edit { putString(KEY_INTERNAL_TARGET_ID, targetId) }
        }
        val registered = accounts.map {
            val accountId = it.name.hashCode().toString()
            val prev = getAccountRegistration(it.name)
            val result = response?.registrationResults?.find { data -> accountId == data.id }
            val ok = result?.success == true
            ChimeGmsAccount(
                id = accountId,
                accountName = it.name,
                representativeTargetId = result?.payload?.representativeTargetId?.takeIf { s -> s.isNotEmpty() } ?: prev?.representativeTargetId,
                registrationStatus = if (ok) RegistrationStatus.STATUS_REGISTERED else RegistrationStatus.STATUS_UNREGISTERED,
                obfuscatedGaiaId = result?.obfuscatedGaiaId?.takeIf { s -> s.isNotEmpty() } ?: prev?.obfuscatedGaiaId,
                updatedAt = now,
                requestHash = if (ok) requestHash else prev?.requestHash,
            )
        }.onEach { saveAccountRegistration(it) }.count { it.registrationStatus == RegistrationStatus.STATUS_REGISTERED }
        Log.i(TAG, "handleRegistration: $registered of ${accounts.size} account(s) registered")
        if (response == null) return emptyList()
        return accounts
    }

    /** How many current visible Google accounts have a successful notification registration. */
    fun registeredAccountCount(): Int =
        DeviceAccount.googleAccounts(context).count {
            getAccountRegistration(it.name)?.registrationStatus == RegistrationStatus.STATUS_REGISTERED
        }

    private fun buildRegistrationRequest(
        authTokens: List<Pair<String, String?>>,
        reason: RegistrationReason,
        gmsRegId: String,
        deviceContext: GmsDeviceContext,
        userSerial: Long?,
    ): RegistrationRequest {
        val devices = authTokens.map { (accountName, token) ->
            val storedTargetId = getAccountRegistration(accountName)?.representativeTargetId?.takeIf { it.isNotEmpty() }
            DeviceRequest.build {
                id = accountName.hashCode().toString()
                auth = AuthWrapper.build {
                    authTokenWrapper = AuthWrapper.AuthToken.build { authToken = token }
                }
                gmsDeviceContext = deviceContext
                ttl = DEFAULT_TTL
                if (storedTargetId != null) representativeTargetId = storedTargetId
            }
        }
        val storedInternalTargetId = chimeAccountsStore.getString(KEY_INTERNAL_TARGET_ID, null)?.takeIf { it.isNotEmpty() }
        return RegistrationRequest.Builder()
            .chimeGmsClientId("fcm")
            .reason(reason)
            .registrationPayload(buildRegistrationPayload(gmsRegId, userSerial))
            .devices(devices)
            .apply { if (storedInternalTargetId != null) internalTargetId(storedInternalTargetId) }
            .build()
    }

    private fun buildRegistrationPayload(gmsRegId: String, userSerial: Long?) =
        RegistrationPayload.build {
            channel = Channel.GCM_DEVICE_PUSH
            appRegistrationContainer = AppRegistrationContainer.build {
                appRegistration = AppRegistration.build {
                    packageName = Constants.GMS_PACKAGE_NAME
                    androidId = LastCheckinInfo.read(context).androidId
                    regId = gmsRegId
                    if (userSerial != null) userSerialNumber = userSerial
                }
            }
        }

    private fun buildDeviceContext(): GmsDeviceContext {
        val (channels, groups) = readNotificationChannelsAndGroups()
        return GmsDeviceContext.build {
            languageTag = if (SDK_INT >= 24) LocaleList.getDefault().get(0).toLanguageTag() else Locale.getDefault().language
            gmsDeviceProfile = GmsDeviceProfile.build {
                val packageInfo = context.packageManager.getPackageInfo(Constants.GMS_PACKAGE_NAME, 0)
                density = context.resources.displayMetrics.density
                versionName = packageInfo.versionName
                release = Build.VERSION.RELEASE
                id = Build.ID
                model = Build.MODEL
                sdkVersion = SDK_INT
                manufacturer = Build.MANUFACTURER
                sdkType = SdkType.RAW_FCM_GMSCORE
                channelNumber = DEFAULT_CHANNEL_NUMBER
                deviceModel = "${Build.BRAND} ${Build.MODEL}"
                this.channels = channels
                this.channel_groups = groups
                appBlockState = if (NotificationManagerCompat.from(context).areNotificationsEnabled()) {
                    AppBlockState.ALLOWED
                } else {
                    AppBlockState.BANNED
                }
                deviceCountry = Utils.getLocale(context).country.lowercase()
                featureBitmapList = FeatureBitmapList(listOf(0x40))
                deviceType = DeviceType.DEVICE_TYPE_DEFAULT
            }
            timeZoneId = TimeZone.getDefault().id
        }
    }

    private fun readNotificationChannelsAndGroups(): Pair<List<NotificationChannel>, List<NotificationChannelGroup>> {
        if (AndroidBuild.VERSION.SDK_INT < 26) return emptyList<NotificationChannel>() to emptyList()
        val manager = context.getSystemService(NotificationManager::class.java) ?: return emptyList<NotificationChannel>() to emptyList()
        val channels = runCatching {
            manager.notificationChannels.map { ch ->
                NotificationChannel(
                    channelId = ch.id,
                    groupId = ch.group?.takeIf { it.isNotEmpty() },
                    importance = mapNotificationImportance(ch.importance),
                )
            }
        }.getOrDefault(emptyList())
        val groups = runCatching {
            manager.notificationChannelGroups.map { grp ->
                val blocked = AndroidBuild.VERSION.SDK_INT >= 28 && grp.isBlocked
                NotificationChannelGroup(
                    groupId = grp.id,
                    channelGroupStatus = if (blocked) ChannelGroupStatus.CHANNEL_GROUP_BANNED else ChannelGroupStatus.CHANNEL_GROUP_ALLOWED,
                )
            }
        }.getOrDefault(emptyList())
        return channels to groups
    }

    private fun readUserSerialNumber(): Long? = runCatching {
        val um = context.getSystemService(Context.USER_SERVICE) as? UserManager ?: return null
        um.getSerialNumberForUser(Process.myUserHandle()).takeIf { it >= 0L }
    }.getOrNull()

    private fun saveAccountRegistration(chimeGmsAccount: ChimeGmsAccount) {
        chimeAccountsStore.edit {
            putString(chimeGmsAccount.accountName, chimeGmsAccount.toJson())
        }
    }

    private fun getAccountRegistration(accountName: String): ChimeGmsAccount? {
        val json = chimeAccountsStore.getString(accountName, null) ?: return null
        return runCatching { ChimeGmsAccount.parseJson(json) }.getOrNull()
    }

    private fun clearDeletedAccountRegistration() {
        val accounts = DeviceAccount.googleAccounts(context)
        if (chimeAccountsStore.all.isNullOrEmpty()) return
        chimeAccountsStore.all?.forEach {
            if (it.key != KEY_INTERNAL_TARGET_ID && accounts.none { account -> account.name == it.key }) {
                chimeAccountsStore.edit { remove(it.key) }
            }
        }
    }

    fun resetAllData() {
        chimeAccountsStore.edit { clear() }
    }
}
