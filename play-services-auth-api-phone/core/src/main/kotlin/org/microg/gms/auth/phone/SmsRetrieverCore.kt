// Modified by Cyclon in 2026: Process-wide SmsRetrieverCore singleton, GMS-parity SmsCodeBrowser/SmsCodeAutofill, inbox lookback, and timeout fixes (CYC-4427).
/*
 * SPDX-FileCopyrightText: 2023 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.auth.phone

import android.Manifest.permission.READ_CONTACTS
import android.Manifest.permission.READ_SMS
import android.Manifest.permission.RECEIVE_SMS
import android.annotation.TargetApi
import android.app.Activity
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.database.Cursor
import android.net.Uri
import android.os.*
import android.os.Build.VERSION.SDK_INT
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.Telephony
import android.text.TextUtils
import android.util.Base64
import android.util.Log
import androidx.core.app.PendingIntentCompat
import androidx.core.content.ContextCompat
import androidx.core.os.bundleOf
import com.google.android.gms.auth.api.phone.SmsCodeRetriever
import com.google.android.gms.auth.api.phone.SmsRetriever
import com.google.android.gms.auth.api.phone.SmsRetrieverStatusCodes
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.microg.gms.auth.phone.SmsRetrieverRequestType.RETRIEVER
import org.microg.gms.auth.phone.SmsRetrieverRequestType.SMS_CODE_AUTOFILL
import org.microg.gms.auth.phone.SmsRetrieverRequestType.SMS_CODE_BROWSER
import org.microg.gms.auth.phone.SmsRetrieverRequestType.USER_CONSENT
import org.microg.gms.common.Constants
import org.microg.gms.utils.getSignatures
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger


private const val TAG = "SmsRetrieverCore"

private const val ACTION_SMS_RETRIEVE_TIMEOUT = "org.microg.gms.auth.phone.ACTION_SMS_RETRIEVE_TIMEOUT"
private const val EXTRA_REQUEST_ID = "requestId"
private val SMS_INBOX_URI = Uri.parse("content://sms/inbox")

internal data class InboxSmsMessage(
    val dateMs: Long,
    val address: String?,
    val body: String?,
)

class SmsRetrieverCore internal constructor(
    context: Context,
    private val eligibility: SmsCodeEligibility = AndroidSmsCodeEligibility(context.applicationContext),
    private val clock: () -> Long = System::currentTimeMillis,
    private val inboxReader: ((sinceMs: Long) -> List<InboxSmsMessage>)? = null,
    private val permissionChecker: ((Array<String>) -> Boolean)? = null,
    private val broadcastSender: ((Intent) -> Unit)? = null,
    private val registerPlatformReceivers: Boolean = true,
) {
    private val context: Context = context.applicationContext
    private val lock = Any()
    private val requests: HashMap<Int, SmsRetrieverRequest> = hashMapOf()
    private val requestIdCounter = AtomicInteger(0)
    private var timeoutBroadcastReceiver: BroadcastReceiver? = null
    private var smsBroadcastReceiver: BroadcastReceiver? = null
    private val alarmManager: AlarmManager?
        get() = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager

    @TargetApi(19)
    private fun registerReceiversLocked() {
        if (!registerPlatformReceivers) return
        if (timeoutBroadcastReceiver == null) {
            val intentFilter = IntentFilter(ACTION_SMS_RETRIEVE_TIMEOUT)
            val receiver = TimeoutReceiver()
            ContextCompat.registerReceiver(context, receiver, intentFilter, ContextCompat.RECEIVER_NOT_EXPORTED)
            timeoutBroadcastReceiver = receiver
        }
        if (smsBroadcastReceiver == null) {
            val intentFilter = IntentFilter(Telephony.Sms.Intents.SMS_RECEIVED_ACTION)
            intentFilter.priority = 999
            val receiver = SmsReceiver()
            ContextCompat.registerReceiver(context, receiver, intentFilter, ContextCompat.RECEIVER_EXPORTED)
            smsBroadcastReceiver = receiver
        }
    }

    private fun unregisterReceiversIfIdleLocked() {
        if (!registerPlatformReceivers || requests.isNotEmpty()) return
        smsBroadcastReceiver?.let {
            runCatching { context.unregisterReceiver(it) }
            smsBroadcastReceiver = null
        }
        timeoutBroadcastReceiver?.let {
            runCatching { context.unregisterReceiver(it) }
            timeoutBroadcastReceiver = null
        }
    }

    private suspend fun ensureReady(permissions: Array<String>): Boolean {
        if (SDK_INT < 19) throw RuntimeException("Version not supported")
        val granted = permissionChecker?.invoke(permissions) ?: ensurePermission(permissions)
        if (!granted) return false
        return true
    }

    suspend fun startSmsRetriever(packageName: String) {
        val appHashString = getHashString(packageName)

        if (!ensureReady(arrayOf(RECEIVE_SMS)))
            throw RuntimeException("Initialization failed")
        if (anyOtherPackageHasHashString(packageName, appHashString))
            throw RuntimeException("Collision in hash string, can't use SMS Retriever API")

        val now = clock()
        synchronized(lock) {
            purgeExpiredLocked(now)
            if (requests.values.any { it.packageName == packageName && it.appHashString == appHashString && it.type == RETRIEVER })
                throw RuntimeException("App already listening")

            val id = requestIdCounter.incrementAndGet()
            val request = SmsRetrieverRequest(
                id = id,
                type = RETRIEVER,
                packageName = packageName,
                appHashString = appHashString,
                creation = now,
                timeoutPendingIntent = getTimeoutPendingIntent(id),
            )
            addRequestLocked(request)
        }
    }

    suspend fun startWithConsentPrompt(packageName: String, senderPhoneNumber: String?) {
        if (!ensureReady(arrayOf(RECEIVE_SMS, READ_CONTACTS)))
            throw RuntimeException("Initialization failed")

        val now = clock()
        synchronized(lock) {
            purgeExpiredLocked(now)
            if (requests.values.any { it.packageName == packageName && it.senderPhoneNumber == senderPhoneNumber && it.type == USER_CONSENT })
                throw RuntimeException("App already listening")

            val id = requestIdCounter.incrementAndGet()
            val request = SmsRetrieverRequest(
                id = id,
                type = USER_CONSENT,
                packageName = packageName,
                senderPhoneNumber = senderPhoneNumber,
                creation = now,
                timeoutPendingIntent = getTimeoutPendingIntent(id),
            )
            addRequestLocked(request)
        }
    }

    /**
     * Starts an origin-bound WebOTP SMS listener for the eligible browser [packageName].
     * Checks `content://sms/inbox` for messages received within the last 60 seconds first;
     * otherwise listens for incoming SMSes up to 5 minutes. Repeated calls extend the timeout.
     */
    suspend fun startSmsCodeBrowser(packageName: String): Status {
        if (!eligibility.isEligibleBrowser(packageName)) {
            return Status(SmsRetrieverStatusCodes.API_NOT_AVAILABLE)
        }
        if (!ensureReady(arrayOf(RECEIVE_SMS))) {
            return Status(CommonStatusCodes.INTERNAL_ERROR, "RECEIVE_SMS permission not granted")
        }

        val now = clock()
        val recentLine = findRecentInboxMatch(now) { SmsCodeDetectors.extractWebOtpLine(it.body) }
        synchronized(lock) {
            purgeExpiredLocked(now)
            if (recentLine != null) {
                cancelExistingRequestsLocked(packageName, SMS_CODE_BROWSER)
                sendSmsCodeBroadcast(
                    packageName,
                    Status.SUCCESS,
                    bundleOf(SmsCodeRetriever.EXTRA_SMS_CODE_LINE to recentLine),
                )
                unregisterReceiversIfIdleLocked()
                return Status.SUCCESS
            }

            cancelExistingRequestsLocked(packageName, SMS_CODE_BROWSER)
            val id = requestIdCounter.incrementAndGet()
            val request = SmsRetrieverRequest(
                id = id,
                type = SMS_CODE_BROWSER,
                packageName = packageName,
                creation = now,
                timeoutPendingIntent = getTimeoutPendingIntent(id),
            )
            addRequestLocked(request)
        }
        return Status.SUCCESS
    }

    /**
     * Starts an SMS verification code listener for the active user-designated autofill service [packageName].
     * Checks `content://sms/inbox` for messages received within the last 60 seconds first;
     * otherwise listens for incoming SMSes up to 5 minutes. Repeated calls extend the timeout.
     */
    suspend fun startSmsCodeAutofill(packageName: String): Status {
        if (!eligibility.isAutofillPlatformSupported()) {
            return Status(SmsRetrieverStatusCodes.PLATFORM_NOT_SUPPORTED)
        }
        if (!eligibility.isEligibleAutofillService(packageName)) {
            return Status(SmsRetrieverStatusCodes.API_NOT_AVAILABLE)
        }
        if (!ensureReady(arrayOf(RECEIVE_SMS))) {
            return Status(CommonStatusCodes.INTERNAL_ERROR, "RECEIVE_SMS permission not granted")
        }

        val now = clock()
        val recentCode = findRecentInboxMatch(now) { SmsCodeDetectors.extractAutofillOtp(it.body) }
        synchronized(lock) {
            purgeExpiredLocked(now)
            if (recentCode != null) {
                cancelExistingRequestsLocked(packageName, SMS_CODE_AUTOFILL)
                sendSmsCodeBroadcast(
                    packageName,
                    Status.SUCCESS,
                    bundleOf(SmsCodeRetriever.EXTRA_SMS_CODE to recentCode),
                )
                unregisterReceiversIfIdleLocked()
                return Status.SUCCESS
            }

            cancelExistingRequestsLocked(packageName, SMS_CODE_AUTOFILL)
            val id = requestIdCounter.incrementAndGet()
            val request = SmsRetrieverRequest(
                id = id,
                type = SMS_CODE_AUTOFILL,
                packageName = packageName,
                creation = now,
                timeoutPendingIntent = getTimeoutPendingIntent(id),
            )
            addRequestLocked(request)
        }
        return Status.SUCCESS
    }

    fun isEligibleAutofillService(packageName: String): Boolean = eligibility.isEligibleAutofillService(packageName)

    fun isAutofillPlatformSupported(): Boolean = eligibility.isAutofillPlatformSupported()

    /**
     * Returns true when [targetPackageName] has an active SMS Retriever or User Consent request
     * (excluding `SmsCodeAutofillClient` and `SmsCodeBrowserClient` requests, matching GMS).
     */
    fun hasOngoingSmsRequest(targetPackageName: String?): Boolean {
        if (targetPackageName.isNullOrEmpty()) return false
        val now = clock()
        synchronized(lock) {
            purgeExpiredLocked(now)
            return requests.values.any {
                it.packageName == targetPackageName && (it.type == RETRIEVER || it.type == USER_CONSENT)
            }
        }
    }

    private fun addRequestLocked(request: SmsRetrieverRequest) {
        registerReceiversLocked()
        requests[request.id] = request
        alarmManager?.set(AlarmManager.RTC, request.creation + SmsCodeDetectors.REQUEST_TIMEOUT_MS, request.timeoutPendingIntent)
    }

    private fun cancelExistingRequestsLocked(packageName: String, type: SmsRetrieverRequestType) {
        val matching = requests.values.filter { it.packageName == packageName && it.type == type }
        for (req in matching) {
            finishRequestLocked(req)
        }
    }

    private fun purgeExpiredLocked(now: Long) {
        val expired = requests.values.filter { now - it.creation >= SmsCodeDetectors.REQUEST_TIMEOUT_MS }
        for (request in expired) {
            sendTimeoutReplyLocked(request)
        }
        unregisterReceiversIfIdleLocked()
    }

    private fun findRecentInboxMatch(now: Long, extract: (InboxSmsMessage) -> String?): String? {
        val sinceMs = now - SmsCodeDetectors.INBOX_LOOKBACK_MS
        val messages = readRecentInbox(sinceMs)
        for (message in messages) {
            if (message.dateMs <= sinceMs) continue
            val match = extract(message)
            if (!match.isNullOrEmpty()) return match
        }
        return null
    }

    private fun readRecentInbox(sinceMs: Long): List<InboxSmsMessage> {
        inboxReader?.let { return it(sinceMs) }
        if (ContextCompat.checkSelfPermission(context, READ_SMS) != PERMISSION_GRANTED) {
            return emptyList()
        }
        val results = ArrayList<InboxSmsMessage>()
        var cursor: Cursor? = null
        try {
            cursor = context.contentResolver.query(
                SMS_INBOX_URI,
                arrayOf("date", "address", "body"),
                "date > ?",
                arrayOf(sinceMs.toString()),
                "date DESC",
            )
            if (cursor != null && cursor.moveToFirst()) {
                val dateCol = cursor.getColumnIndex("date")
                val addrCol = cursor.getColumnIndex("address")
                val bodyCol = cursor.getColumnIndex("body")
                if (dateCol >= 0 && addrCol >= 0 && bodyCol >= 0) {
                    do {
                        results.add(
                            InboxSmsMessage(
                                dateMs = cursor.getLong(dateCol),
                                address = cursor.getString(addrCol),
                                body = cursor.getString(bodyCol),
                            )
                        )
                    } while (cursor.moveToNext())
                }
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "READ_SMS denied while querying recent inbox", e)
        } catch (e: Exception) {
            Log.w(TAG, "Failed querying recent SMS inbox", e)
        } finally {
            cursor?.close()
        }
        return results
    }

    private fun sendRetrieverBroadcastLocked(request: SmsRetrieverRequest, messageBody: String) {
        sendLegacyReplyLocked(request, Status.SUCCESS, bundleOf(SmsRetriever.EXTRA_SMS_MESSAGE to messageBody))
    }

    private fun sendUserConsentBroadcastLocked(request: SmsRetrieverRequest, messageBody: String) {
        val userConsentIntent = Intent(context, UserConsentPromptActivity::class.java)
        userConsentIntent.setPackage(Constants.GMS_PACKAGE_NAME)
        userConsentIntent.putExtra(EXTRA_MESSENGER, Messenger(object : Handler(Looper.getMainLooper()) {
            override fun handleMessage(msg: Message) {
                if (Binder.getCallingUid() == Process.myUid()) {
                    if (msg.what == MSG_REQUEST_MESSAGE_BODY) {
                        msg.replyTo?.send(Message.obtain().apply {
                            what = 1
                            data = bundleOf("message" to messageBody)
                        })
                    } else if (msg.what == MSG_CONSUME_MESSAGE) {
                        synchronized(lock) {
                            finishRequestLocked(request)
                            unregisterReceiversIfIdleLocked()
                        }
                    }
                }
            }
        }))

        sendLegacyReplyLocked(request, Status.SUCCESS, bundleOf(SmsRetriever.EXTRA_CONSENT_INTENT to userConsentIntent), false)
    }

    private fun getTimeoutPendingIntent(requestId: Int): PendingIntent {
        val intent = Intent(ACTION_SMS_RETRIEVE_TIMEOUT)
            .setPackage(context.packageName)
            .putExtra(EXTRA_REQUEST_ID, requestId)
        return PendingIntentCompat.getBroadcast(
            context,
            requestId,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT,
            false,
        )!!
    }

    private fun handleAutofillRequestsLocked(messageBody: String) {
        val pending = requests.values.filter { it.type == SMS_CODE_AUTOFILL }
        if (pending.isEmpty()) return
        val code = SmsCodeDetectors.extractAutofillOtp(messageBody) ?: return
        for (request in pending) {
            finishRequestLocked(request)
            if (eligibility.isEligibleAutofillService(request.packageName)) {
                sendSmsCodeBroadcast(
                    request.packageName,
                    Status.SUCCESS,
                    bundleOf(SmsCodeRetriever.EXTRA_SMS_CODE to code),
                )
            } else {
                sendSmsCodeBroadcast(request.packageName, Status(SmsRetrieverStatusCodes.API_NOT_AVAILABLE))
            }
        }
    }

    private fun handleBrowserRequestsLocked(messageBody: String) {
        val pending = requests.values.filter { it.type == SMS_CODE_BROWSER }
        if (pending.isEmpty()) return
        val codeLine = SmsCodeDetectors.extractWebOtpLine(messageBody) ?: return
        for (request in pending) {
            finishRequestLocked(request)
            if (eligibility.isEligibleBrowser(request.packageName)) {
                sendSmsCodeBroadcast(
                    request.packageName,
                    Status.SUCCESS,
                    bundleOf(SmsCodeRetriever.EXTRA_SMS_CODE_LINE to codeLine),
                )
            } else {
                sendSmsCodeBroadcast(request.packageName, Status(SmsRetrieverStatusCodes.API_NOT_AVAILABLE))
            }
        }
    }

    private fun handleRetrieverRequestsLocked(messageBody: String) {
        val pending = requests.values.filter { it.type == RETRIEVER }
        for (request in pending) {
            if (request.appHashString.isNullOrBlank() || !messageBody.contains(request.appHashString)) continue
            sendRetrieverBroadcastLocked(request, messageBody)
        }
    }

    private fun handleUserConsentRequestsLocked(senderPhoneNumber: String?, messageBody: String) {
        val pending = requests.values.filter { it.type == USER_CONSENT }
        if (pending.isEmpty()) return
        val sender = senderPhoneNumber ?: return

        // 4-10 digit alphanumeric code containing at least one number
        if (messageBody.split("[^A-Za-z0-9]".toRegex()).none { it.length in 4..10 && it.any(Char::isDigit) }) return

        // Sender cannot be in the user's Contacts list
        if (isPhoneNumberInContacts(context, sender)) return

        for (request in pending) {
            if (!request.senderPhoneNumber.isNullOrBlank() && request.senderPhoneNumber != sender) continue
            sendUserConsentBroadcastLocked(request, messageBody)
            return
        }
    }

    internal fun handleIncomingSmsMessage(senderPhoneNumber: String?, messageBody: String) {
        Log.d(TAG, "handleIncomingSmsMessage: len=${messageBody.length}")
        if (messageBody.isBlank()) return

        val now = clock()
        synchronized(lock) {
            purgeExpiredLocked(now)
            handleAutofillRequestsLocked(messageBody)
            handleBrowserRequestsLocked(messageBody)
            handleRetrieverRequestsLocked(messageBody)
            handleUserConsentRequestsLocked(senderPhoneNumber, messageBody)
            unregisterReceiversIfIdleLocked()
        }
    }

    internal fun handleTimeout(requestId: Int) {
        synchronized(lock) {
            val request = requests[requestId] ?: return
            sendTimeoutReplyLocked(request)
            unregisterReceiversIfIdleLocked()
        }
    }

    private fun sendTimeoutReplyLocked(request: SmsRetrieverRequest) {
        when (request.type) {
            SMS_CODE_BROWSER, SMS_CODE_AUTOFILL -> {
                finishRequestLocked(request)
                sendSmsCodeBroadcast(request.packageName, Status(CommonStatusCodes.TIMEOUT))
            }
            RETRIEVER, USER_CONSENT -> {
                sendLegacyReplyLocked(request, Status(CommonStatusCodes.TIMEOUT))
            }
        }
    }

    private fun sendSmsCodeBroadcast(packageName: String, status: Status, extras: Bundle = Bundle.EMPTY) {
        Log.d(TAG, "Send SMS_CODE_RETRIEVED to $packageName ${CommonStatusCodes.getStatusCodeString(status.statusCode)}")
        val intent = Intent(SmsCodeRetriever.SMS_CODE_RETRIEVED_ACTION)
            .setPackage(packageName)
            .putExtras(extras)
            .putExtra(SmsCodeRetriever.EXTRA_STATUS, status)
        deliverBroadcast(intent)
    }

    private fun sendLegacyReplyLocked(request: SmsRetrieverRequest, status: Status, extras: Bundle = Bundle.EMPTY, finish: Boolean = true) {
        Log.d(TAG, "Send reply to ${request.packageName} ${CommonStatusCodes.getStatusCodeString(status.statusCode)}")

        val intent = Intent(SmsRetriever.SMS_RETRIEVED_ACTION)
            .setPackage(request.packageName)
            .putExtras(extras)
            .putExtra(SmsRetriever.EXTRA_STATUS, status)
        deliverBroadcast(intent)

        if (finish) finishRequestLocked(request)
    }

    private fun deliverBroadcast(intent: Intent) {
        broadcastSender?.invoke(intent) ?: context.sendBroadcast(intent)
    }

    private fun finishRequestLocked(request: SmsRetrieverRequest) {
        alarmManager?.cancel(request.timeoutPendingIntent)
        requests.remove(request.id)
    }

    internal fun activeRequestCount(): Int = synchronized(lock) { requests.size }

    @TargetApi(19)
    private inner class SmsReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (Telephony.Sms.Intents.SMS_RECEIVED_ACTION == intent.action) {
                val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
                val messageBodyBuilder = StringBuilder()
                var senderPhoneNumber: String? = null
                for (message in messages) {
                    messageBodyBuilder.append(message.displayMessageBody ?: message.messageBody ?: "")
                    if (senderPhoneNumber == null) senderPhoneNumber = message.originatingAddress
                }
                try {
                    handleIncomingSmsMessage(senderPhoneNumber, messageBodyBuilder.toString())
                } catch (e: Exception) {
                    Log.w(TAG, "Error handling incoming SMS", e)
                }
            }
        }
    }

    private inner class TimeoutReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val requestId = intent.getIntExtra(EXTRA_REQUEST_ID, -1)
            if (requestId != -1) {
                handleTimeout(requestId)
            }
        }
    }

    @TargetApi(19)
    fun getHashString(packageName: String): String {
        val signature =
            context.packageManager.getSignatures(packageName).firstOrNull()?.toCharsString() ?: throw RuntimeException("No signature found for $packageName")
        val appInfo = "$packageName $signature"
        val messageDigest = MessageDigest.getInstance("SHA-256")
        messageDigest.update(appInfo.toByteArray(StandardCharsets.UTF_8))
        return Base64.encodeToString(messageDigest.digest(), Base64.NO_PADDING or Base64.NO_WRAP).substring(0, 11)
    }

    private fun anyOtherPackageHasHashString(packageName: String, hashString: String): Boolean {
        val collision = context.packageManager.getInstalledPackages(0)
            .firstOrNull { it.packageName != packageName && runCatching { getHashString(it.packageName) }.getOrNull() == hashString }
            ?: return false

        Log.w(TAG, "Hash string collision between $packageName and ${collision.packageName} (both are $hashString)")
        return true
    }

    private fun isPhoneNumberInContacts(context: Context, phoneNumber: String): Boolean {
        fun normalizePhoneNumber(input: String): String {
            var output = ""
            if (!TextUtils.isEmpty(input)) {
                val temp = input.replace("[^0-9]".toRegex(), "")
                output = temp.replaceFirst("^0*".toRegex(), "")
            }
            return output
        }

        val normalizePhoneNumber = normalizePhoneNumber(phoneNumber)
        var cursor: Cursor? = null
        try {
            cursor = context.contentResolver.query(Phone.CONTENT_URI, arrayOf(Phone.NUMBER), null, null, null) ?: return false
            while (cursor.moveToNext()) {
                val addressIndex = cursor.getColumnIndex(Phone.NUMBER)
                val contactPhoneNumber = normalizePhoneNumber(cursor.getString(addressIndex))
                if (!TextUtils.isEmpty(normalizePhoneNumber) && !TextUtils.isEmpty(contactPhoneNumber) && normalizePhoneNumber == contactPhoneNumber) {
                    return true
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, e)
        } finally {
            cursor?.close()
        }
        return false
    }

    private val activePermissionRequestLock = Mutex()
    private var activePermissionRequest: Deferred<Boolean>? = null

    private suspend fun ensurePermission(permissions: Array<String>): Boolean {
        if (SDK_INT < 23)
            return true

        if (permissions.all { ContextCompat.checkSelfPermission(context, it) == PERMISSION_GRANTED })
            return true

        val (completable, deferred) = activePermissionRequestLock.withLock {
            if (activePermissionRequest == null) {
                val completable = CompletableDeferred<Boolean>()
                activePermissionRequest = completable
                completable to activePermissionRequest!!
            } else {
                null to activePermissionRequest!!
            }
        }
        if (completable != null) {
            val intent = Intent(context, AskPermissionActivity::class.java)
            intent.putExtra(EXTRA_MESSENGER, Messenger(object : Handler(Looper.getMainLooper()) {
                override fun handleMessage(msg: Message) {
                    if (msg.what == Activity.RESULT_OK) {
                        val grantResults = msg.data?.getIntArray(EXTRA_GRANT_RESULTS) ?: IntArray(0)
                        completable.complete(grantResults.size == permissions.size && grantResults.all { it == PERMISSION_GRANTED })
                    } else {
                        completable.complete(false)
                    }
                }
            }))
            intent.putExtra(EXTRA_PERMISSIONS, permissions)
            intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK
            context.startActivity(intent)
        }
        val granted = deferred.await()
        activePermissionRequestLock.withLock {
            if (activePermissionRequest === deferred) activePermissionRequest = null
        }
        return granted
    }

    companion object {
        @Volatile
        private var instance: SmsRetrieverCore? = null

        fun getInstance(context: Context): SmsRetrieverCore =
            instance ?: synchronized(this) {
                instance ?: SmsRetrieverCore(context.applicationContext).also { instance = it }
            }
    }
}
