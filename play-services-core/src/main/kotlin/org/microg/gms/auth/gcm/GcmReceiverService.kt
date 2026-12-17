// Modified by Cyclon in 2026: redacted route diagnostics kept in a private journal, a prompt notification with a full-screen
// intent and Google's page opened at once while the phone is in use, SecureGcm messages handed to the native AuthZen
// route, Google Play services' read states, expiry and remote dismissal.
/**
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.auth.gcm

import android.Manifest
import android.accounts.Account
import android.accounts.AccountManager
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.util.Base64
import android.util.DisplayMetrics
import android.util.Log
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.PendingIntentCompat
import androidx.core.content.ContextCompat
import androidx.legacy.content.WakefulBroadcastReceiver
import com.google.android.gms.R
import org.microg.gms.accountsettings.ui.EXTRA_ACCOUNT_NAME
import org.microg.gms.accountsettings.ui.EXTRA_URL
import org.microg.gms.accountsettings.ui.KEY_NOTIFICATION_ID
import org.microg.gms.accountsettings.ui.PromptPageActivity
import org.microg.gms.auth.AuthConstants
import org.microg.gms.auth.AuthPrefs
import org.microg.gms.auth.authzen.dispatchAuthZenMessage
import org.microg.gms.auth.authzen.isSecureGcmCandidate
import org.microg.gms.common.Constants
import org.microg.gms.common.ForegroundServiceContext
import org.microg.gms.cryptauth.dumpCryptAuthSummary
import org.microg.gms.cyclon.DeviceAccount
import org.microg.gms.gcm.AuthHeaderInterceptor
import org.microg.gms.gcm.DEFAULT_FLAGS
import org.microg.gms.gcm.DeviceInfo
import org.microg.gms.gcm.EXTRA_NOTIFICATION_ACCOUNT
import org.microg.gms.gcm.FetchByIdentifierRequest
import org.microg.gms.gcm.GMS_NOTS_BASE_URL
import org.microg.gms.gcm.GMS_NOTS_OAUTH_SERVICE
import org.microg.gms.gcm.GcmConstants
import org.microg.gms.gcm.GmsConfig
import org.microg.gms.gcm.GmsGnotsSetReadStatesRequest
import org.microg.gms.gcm.GunsGmscoreApiServiceClient
import org.microg.gms.gcm.NotificationChannelInfo
import org.microg.gms.gcm.NotificationData
import org.microg.gms.gcm.NotificationIdentifier
import org.microg.gms.gcm.NotificationIdentifierList
import org.microg.gms.gcm.ReadStateItem
import org.microg.gms.gcm.ReadStateList
import org.microg.gms.gcm.ReceiverService
import org.microg.gms.gcm.createGrpcClient
import org.microg.gms.profile.Build.VERSION.SDK_INT
import java.io.File
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "Gms2FA"
private const val CHANNEL_ID = "gcm_notification"
private const val NOTIFICATION_TAG = "two_step_verification"
/** Privileged; lets GmsCore open Google's page while another app is in front, like Google Play services. */
private const val PERMISSION_START_ACTIVITIES_FROM_BACKGROUND = "android.permission.START_ACTIVITIES_FROM_BACKGROUND"

const val ACTION_GCM_NOTIFY_COMPLETE = "org.microg.gms.gcm.NOTIFY_COMPLETE"
/** Sent by a prompt notification's delete intent when the owner swipes it away. */
const val ACTION_TWO_STEP_DISMISSED = "org.microg.gms.gcm.TWO_STEP_DISMISSED"
/** The prompt's GNOTS identifier (Base64 of the `NotificationIdentifier` proto), for read states without a lookup. */
const val EXTRA_GNOTS_IDENTIFIER = "org.microg.gms.gcm.GNOTS_IDENTIFIER"
/** The prompt's GNOTS unique id in the notification's extras, so a remote dismissal finds it after a restart. */
private const val EXTRA_GNOTS_UNIQUE_ID = "org.microg.gms.gcm.GNOTS_UNIQUE_ID"
/** The prompt's local account in the notification's extras, so a newer prompt for it can replace this one. */
private const val EXTRA_PROMPT_ACCOUNT = "org.microg.gms.gcm.PROMPT_ACCOUNT"
/** Set on a page GmsCore opened without the owner's tap, so the page can record that it really opened. */
const val EXTRA_PROMPT_OPENED_DIRECT = "org.microg.gms.gcm.PROMPT_OPENED_DIRECT"
/** Set when a GNOTS URL notification prefers an external browser, so PromptPageActivity reports opened before launching ACTION_VIEW. */
const val EXTRA_OPEN_EXTERNALLY = "org.microg.gms.gcm.OPEN_EXTERNALLY"

/**
 * Google's page for a prompt, opened for the account the prompt was routed to, whatever the fetched extras name. All
 * prompt pages share one task (PromptPageActivity's own affinity), and each start clears it: a newer prompt's page
 * replaces the older one instead of piling up tasks, and the owner cannot answer a stale prompt first.
 */
internal fun Context.promptPageIntent(accountName: String, extras: List<Pair<String?, String?>>): Intent =
    Intent(this, PromptPageActivity::class.java).apply {
        `package` = Constants.GMS_PACKAGE_NAME
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        extras.forEach { (key, value) -> if (key != null) putExtra(key, value) }
        putExtra(EXTRA_ACCOUNT_NAME, accountName)
    }

@Volatile
private var twoStepJournalInstance: TwoStepJournal? = null

/** The process's diagnostics journal (see [TwoStepJournal]); diagnostics written before it exists go to logcat only. */
internal fun Context.twoStepJournal(): TwoStepJournal = twoStepJournalInstance ?: synchronized(TwoStepJournal::class.java) {
    twoStepJournalInstance ?: TwoStepJournal(File(ContextCompat.getNoBackupFilesDir(applicationContext ?: this), "two_step_journal.txt")).also { twoStepJournalInstance = it }
}

/** Prints the journal for `dumpsys` (McsService runs in the same persistent process); times are epoch milliseconds. */
internal fun Context.dumpTwoStepJournal(writer: java.io.PrintWriter) {
    runCatching { dumpCryptAuthSummary(writer) }
    writer.println("Google prompt route journal (Gms2FA), oldest first:")
    twoStepJournal().read().forEach { writer.println("  $it") }
}

internal val twoStepDiagnostics = TwoStepDiagnostics { line ->
    Log.i(TAG, line)
    twoStepJournalInstance?.append(line)
}

class GcmReceiver : WakefulBroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        context.twoStepJournal()
        // SecureGcm (`P`) messages belong to the native AuthZen route, which is off by default and only logs them.
        if (intent.isSecureGcmCandidate()) {
            val pending = goAsync()
            context.dispatchAuthZenMessage(intent) { pending.finish() }
            return
        }
        val prefOn = AuthPrefs.shouldReceiveTwoStepVerification(context)
        if (!admitTwoStepMessage(prefOn, intent.getStringExtra(GcmConstants.EXTRA_GCM_BODY), twoStepDiagnostics)) return
        val callIntent = Intent(context, GcmReceiverService::class.java)
        callIntent.action = intent.action
        intent.extras?.let { callIntent.putExtras(it) }
        ForegroundServiceContext(context).startService(callIntent)
    }
}

class GcmReceiverService : ReceiverService(TAG) {

    companion object {
        private val notificationIdGenerator = AtomicInteger(0)
    }

    override fun onCreate() {
        super.onCreate()
        twoStepJournal()
        registerTwoStepNotificationChannel()
    }

    override fun allowed(): Boolean = AuthPrefs.shouldReceiveTwoStepVerification(this)

    override fun receiver(intent: Intent) {
        val accountManager = getSystemService(ACCOUNT_SERVICE) as AccountManager? ?: return run { Log.w(TAG, "receiver: accountManager is null") }
        // The owner opened a prompt (Google's page reports it) or swiped it away (the delete intent).
        val ownerAction = when (intent.action) {
            ACTION_GCM_NOTIFY_COMPLETE -> NOTIFICATION_STATUS_OPENED to TwoStepEvent.OPENED
            ACTION_TWO_STEP_DISMISSED -> NOTIFICATION_STATUS_DISMISSED to TwoStepEvent.DISMISSED
            else -> null
        }
        if (ownerAction != null) {
            val (status, event) = ownerAction
            val notificationId = intent.getIntExtra(KEY_NOTIFICATION_ID, -1)
            if (notificationId != -1) NotificationManagerCompat.from(this).cancel(NOTIFICATION_TAG, notificationId)
            val accountName = intent.getStringExtra(EXTRA_NOTIFICATION_ACCOUNT)
            val identifier = intent.getStringExtra(EXTRA_GNOTS_IDENTIFIER)?.let {
                runCatching { NotificationIdentifier.ADAPTER.decode(Base64.decode(it, DEFAULT_FLAGS)) }.getOrNull()
            }
            val account = accountManager.getAccountsByType(AuthConstants.DEFAULT_ACCOUNT_TYPE).find { it.name == accountName }
            if (account != null && identifier != null) {
                try {
                    sendReadState(accountManager, account, identifier, status)
                } catch (e: Exception) {
                    twoStepDiagnostics.event(TwoStepEvent.READ_STATE_FAILED, null, "status" to status)
                }
            }
            twoStepDiagnostics.event(event, null, "reported" to (account != null && identifier != null))
            return
        }
        TwoStepRoute<Account>(
            diagnostics = twoStepDiagnostics,
            enabled = { AuthPrefs.shouldReceiveTwoStepVerification(this) },
            accounts = {
                DeviceAccount.googleAccounts(this).map { it to accountManager.getUserData(it, AuthConstants.GOOGLE_USER_ID) }
            },
            fetch = { account, tickle ->
                val list = requestNotificationInfo(accountManager, account, tickle).notifications
                GnotsFetch(list?.notificationDataList.orEmpty(), list?.serverTime?.takeIf { it > 0 }?.div(1000))
            },
            setReadState = { account, notification, status -> notification.identifier?.let { sendReadState(accountManager, account, it, status) } },
            show = { account, notification, timeoutMillis -> showNotification(account, notification, timeoutMillis) },
            dismiss = { uniqueId -> cancelPrompts(uniqueId) },
            retireOlder = { account -> retireOlderPrompts(account) },
            decodeBase64 = { Base64.decode(it, DEFAULT_FLAGS) },
        ).route(
            intent.getStringExtra(GcmConstants.EXTRA_GCM_BODY),
            intent.getStringExtra(GcmConstants.EXTRA_GMS_GNOTS_PAYLOAD),
            intent.getLongExtra(GcmConstants.EXTRA_SENT_TIME, 0L).takeIf { it > 0 },
        )
    }

    /**
     * Shows a prompt the way Google Play services does: Google's confirmation page opens at once, and a high-importance
     * notification keeps the prompt findable in the shade. While the owner uses the unlocked phone (and the prompt
     * channel and Do Not Disturb let it interrupt), the page is started directly; GmsCore is privileged and holds
     * START_ACTIVITIES_FROM_BACKGROUND (the Cyclon image grants it in privapp-permissions-cyclon-gmscore.xml), since
     * Android blocks other background activity starts. Otherwise, locked or dark, the notification's full-screen intent
     * wakes the screen; the page is not shown over the lock screen, so the owner unlocks first and the lock screen only
     * shows the generic public version. With notifications blocked, nothing is shown or opened.
     *
     * All prompt pages share one task ([promptPageIntent]); a newer prompt's page replaces the older one.
     *
     * Nothing here approves the sign-in; the owner decides on Google's page. A page opened without the owner's tap
     * (directly or by the full-screen intent) does not report the prompt as opened and leaves the notification up;
     * only a tap on the notification does, as before.
     */
    private fun showNotification(account: Account, notificationData: NotificationData, timeoutMillis: Long): ShowOutcome {
        val content = notificationData.content ?: return ShowOutcome(ShowResult.NOT_SHOWABLE)
        val target = resolveGnotsTarget(notificationData) ?: return ShowOutcome(ShowResult.NOT_SHOWABLE)
        if (!twoStepNotificationsAllowed()) return ShowOutcome(ShowResult.NOTIFICATIONS_BLOCKED)
        val notificationId = promptNotificationId(notificationData.identifier?.uniqueId) { notificationIdGenerator.incrementAndGet() }
        val identifier = notificationData.identifier?.let { Base64.encodeToString(it.encode(), DEFAULT_FLAGS) }

        val (tapIntent, directOpenIntent, autoOpen) = when (target) {
            is GnotsTarget.PromptIntent -> {
                val baseTap = promptPageIntent(account.name, target.extras).apply {
                    putExtra(KEY_NOTIFICATION_ID, notificationId)
                    putExtra(EXTRA_GNOTS_IDENTIFIER, identifier)
                }
                val baseDirect = promptPageIntent(account.name, target.extras)
                Triple(baseTap, baseDirect, target.autoOpen)
            }
            is GnotsTarget.Url -> {
                if (target.useWebView) {
                    val extras = listOf(EXTRA_URL to target.url)
                    val baseTap = promptPageIntent(account.name, extras).apply {
                        putExtra(KEY_NOTIFICATION_ID, notificationId)
                        putExtra(EXTRA_GNOTS_IDENTIFIER, identifier)
                    }
                    Triple(baseTap, promptPageIntent(account.name, extras), false)
                } else {
                    val extras = listOf(EXTRA_URL to target.url)
                    val baseTap = promptPageIntent(account.name, extras).apply {
                        putExtra(KEY_NOTIFICATION_ID, notificationId)
                        putExtra(EXTRA_GNOTS_IDENTIFIER, identifier)
                        putExtra(EXTRA_OPEN_EXTERNALLY, true)
                    }
                    val viewIntent = Intent(Intent.ACTION_VIEW, Uri.parse(target.url)).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    }
                    Triple(baseTap, viewIntent, false)
                }
            }
        }
        val pendingIntent = PendingIntentCompat.getActivity(this, notificationId, tapIntent, PendingIntent.FLAG_UPDATE_CURRENT, false)
        val dismissIntent = Intent(ACTION_TWO_STEP_DISMISSED).apply {
            setClass(this@GcmReceiverService, GcmReceiver::class.java)
            putExtra(KEY_NOTIFICATION_ID, notificationId)
            putExtra(EXTRA_NOTIFICATION_ACCOUNT, account.name)
            putExtra(EXTRA_GNOTS_IDENTIFIER, identifier)
        }
        val deletePendingIntent = PendingIntentCompat.getBroadcast(this, notificationId, dismissIntent, PendingIntent.FLAG_UPDATE_CURRENT, false)
        val notificationManager = getSystemService(NotificationManager::class.java)
        val presentation = if (autoOpen) {
            promptPresentation(
                interactive = getSystemService(PowerManager::class.java)?.isInteractive == true,
                keyguardLocked = getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false,
                fullScreenAllowed = fullScreenIntentAllowed(),
                backgroundStartAllowed = checkSelfPermission(PERMISSION_START_ACTIVITIES_FROM_BACKGROUND) == PackageManager.PERMISSION_GRANTED,
                channelAlerts = Build.VERSION.SDK_INT < 26 ||
                    (notificationManager?.getNotificationChannel(CHANNEL_ID)?.importance ?: 0) >= NotificationManager.IMPORTANCE_HIGH,
                interruptionsAllowed = notificationManager?.currentInterruptionFilter.let {
                    it == NotificationManager.INTERRUPTION_FILTER_ALL || it == NotificationManager.INTERRUPTION_FILTER_UNKNOWN
                },
            )
        } else {
            PromptPresentation(fullScreen = false, openNow = false)
        }
        val (notifTitle, notifText) = resolveNotificationText(content)
        val publicVersion = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.cyclon_two_step_notification_public_title))
            .setContentText(getString(R.string.cyclon_two_step_notification_public_text))
            .setSmallIcon(R.drawable.ic_google_logo)
            .build()
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(notifTitle)
            .setContentText(notifText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(notifText))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .setLocalOnly(true)
            .setContentIntent(pendingIntent)
            .setDeleteIntent(deletePendingIntent)
            .addExtras(Bundle().apply {
                putString(EXTRA_GNOTS_UNIQUE_ID, notificationData.identifier?.uniqueId)
                putString(EXTRA_PROMPT_ACCOUNT, account.name)
            })
            .setAutoCancel(true)
            .setTimeoutAfter(timeoutMillis)
            .setSmallIcon(R.drawable.ic_google_logo)
        if (presentation.fullScreen) {
            // Its own request code (negative ids), so it does not replace the tap intent's extras.
            val fullScreenIntent = PendingIntentCompat.getActivity(this, -notificationId, directOpenIntent, PendingIntent.FLAG_UPDATE_CURRENT, false)
            builder.setFullScreenIntent(fullScreenIntent, true)
        }
        try {
            NotificationManagerCompat.from(this).notify(NOTIFICATION_TAG, notificationId, builder.build())
        } catch (e: SecurityException) {
            return ShowOutcome(ShowResult.NOTIFICATIONS_BLOCKED)
        }
        // Android may still refuse the start without an error; the page records `opened_direct` when it really opens.
        val openAttempted = presentation.openNow && try {
            startActivity(Intent(directOpenIntent).putExtra(EXTRA_PROMPT_OPENED_DIRECT, true))
            true
        } catch (e: Exception) {
            false
        }
        return ShowOutcome(ShowResult.SHOWN, fullScreen = presentation.fullScreen, openAttempted = openAttempted)
    }

    /**
     * Takes down the shown prompts for [account], before a newer one for it is posted. Cancelling does not run their
     * delete intents, so nothing is reported to Google for them.
     */
    private fun retireOlderPrompts(account: Account): Int {
        val manager = getSystemService(NotificationManager::class.java) ?: return 0
        val matches = manager.activeNotifications.filter {
            it.tag == NOTIFICATION_TAG && it.notification.extras.getString(EXTRA_PROMPT_ACCOUNT) == account.name
        }
        matches.forEach { manager.cancel(it.tag, it.id) }
        return matches.size
    }

    /** Takes down the shown prompts with this GNOTS unique id, found by their extras so it works after a restart. */
    private fun cancelPrompts(uniqueId: String): Int {
        if (SDK_INT < 23) return 0
        val manager = getSystemService(NotificationManager::class.java) ?: return 0
        val matches = manager.activeNotifications.filter {
            it.tag == NOTIFICATION_TAG && it.notification.extras.getString(EXTRA_GNOTS_UNIQUE_ID) == uniqueId
        }
        matches.forEach { manager.cancel(it.tag, it.id) }
        return matches.size
    }

    private fun getCurrentLanguageTag(): String {
        return runCatching {
            if (SDK_INT >= 24) {
                resources.configuration.locales[0].toLanguageTag()
            } else {
                val locale = resources.configuration.locale
                locale.language + (if (locale.country.isEmpty()) "" else "-" + locale.country)
            }
        }.getOrDefault(Locale.getDefault().language)
    }

    private fun getDensityQualifier(): DeviceInfo.DensityQualifier {
        val dpi = resources.displayMetrics.densityDpi
        return when {
            dpi >= DisplayMetrics.DENSITY_XXHIGH -> DeviceInfo.DensityQualifier.XXHDPI
            dpi >= DisplayMetrics.DENSITY_XHIGH -> DeviceInfo.DensityQualifier.XHDPI
            dpi >= DisplayMetrics.DENSITY_HIGH -> DeviceInfo.DensityQualifier.HDPI
            dpi >= DisplayMetrics.DENSITY_TV -> DeviceInfo.DensityQualifier.TVDPI
            dpi >= DisplayMetrics.DENSITY_MEDIUM -> DeviceInfo.DensityQualifier.MDPI
            else -> DeviceInfo.DensityQualifier.LDPI
        }
    }

    private fun requestNotificationInfo(accountManager: AccountManager, account: Account, notificationData: NotificationData) =
        getGunsApiServiceClient(account, accountManager).GmsGnotsFetchByIdentifier().executeBlocking(FetchByIdentifierRequest.Builder().apply {
            config(GmsConfig.Builder().apply {
                versionInfo(GmsConfig.GmsVersionInfo(Constants.GMS_VERSION_CODE))
            }.build())
            identifiers(NotificationIdentifierList.Builder().apply {
                deviceInfo(DeviceInfo.Builder().apply {
                    densityQualifier(getDensityQualifier())
                    localeTag(getCurrentLanguageTag())
                    sdkVersion(SDK_INT)
                    density(resources.displayMetrics.density)
                    timeZoneId(TimeZone.getDefault().id)
                    if (Build.VERSION.SDK_INT >= 26) {
                        val channels = runCatching {
                            getSystemService(NotificationManager::class.java)?.notificationChannels.orEmpty().map { ch ->
                                NotificationChannelInfo(
                                    id = ch.id,
                                    description = ch.description,
                                    groupId = ch.group,
                                    importance = ch.importance,
                                    name = ch.name?.toString(),
                                )
                            }
                        }.getOrDefault(emptyList())
                        notificationChannels(channels)
                    }
                }.build())
                notifications(notificationData.identifier?.let { listOf(it) } ?: emptyList())
            }.build())
        }.build())

    private fun sendReadState(accountManager: AccountManager, account: Account, identifier: NotificationIdentifier, readState: Int) {
        val readStateList = readStateItems(identifier, readState) ?: return
        getGunsApiServiceClient(account, accountManager).GmsGnotsSetReadStates().executeBlocking(
            GmsGnotsSetReadStatesRequest.Builder().apply {
                config = GmsConfig.Builder().apply {
                    versionInfo(GmsConfig.GmsVersionInfo(Constants.GMS_VERSION_CODE))
                }.build()
                readStates = ReadStateList.Builder().apply { items = readStateList }.build()
            }.build()
        )
    }

    private fun getGunsApiServiceClient(account: Account, accountManager: AccountManager): GunsGmscoreApiServiceClient {
        val oauthToken = accountManager.blockingGetAuthToken(account, GMS_NOTS_OAUTH_SERVICE, true)
        return createGrpcClient<GunsGmscoreApiServiceClient>(baseUrl = GMS_NOTS_BASE_URL, interceptor = AuthHeaderInterceptor(oauthToken))
    }
}

/**
 * The read-state item for [readState]: like Google Play services, one item naming the notification, without a state
 * string (Google adds one only for action buttons, which this route does not show). Null without an identifier.
 */
internal fun readStateItems(identifier: NotificationIdentifier?, readState: Int): List<ReadStateItem>? {
    if (identifier?.uniqueId.isNullOrEmpty()) return null
    return listOf(ReadStateItem.Builder().apply {
        this.notification = identifier
        this.status = readState
    }.build())
}

/** The channel for Google sign-in prompts; it keeps upstream's id so an owner's existing channel choices stay. */
internal fun Context.registerTwoStepNotificationChannel() {
    if (Build.VERSION.SDK_INT >= 26) {
        val channel = NotificationChannel(CHANNEL_ID, getString(R.string.cyclon_two_step_channel_name), NotificationManager.IMPORTANCE_HIGH).apply {
            description = getString(R.string.cyclon_two_step_channel_description)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }
}

/** Whether a sign-in prompt notification can appear: app notifications allowed, permission held, channel not off. */
internal fun Context.twoStepNotificationsAllowed(): Boolean {
    if (ActivityCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false
    if (!NotificationManagerCompat.from(this).areNotificationsEnabled()) return false
    return twoStepChannelAllowed() != false
}

/** Whether a prompt notification may carry a full-screen intent (Android 14+ lets the owner revoke it per app). */
internal fun Context.fullScreenIntentAllowed(): Boolean {
    if (Build.VERSION.SDK_INT < 34) return true
    return getSystemService(NotificationManager::class.java)?.canUseFullScreenIntent() == true
}

/** Whether the prompt channel is on, or null when it does not exist yet (or before Android 8). */
internal fun Context.twoStepChannelAllowed(): Boolean? {
    if (Build.VERSION.SDK_INT < 26) return null
    val channel = getSystemService(NotificationManager::class.java).getNotificationChannel(CHANNEL_ID) ?: return null
    return channel.importance != NotificationManager.IMPORTANCE_NONE
}
