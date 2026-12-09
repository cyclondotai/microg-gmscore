/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.constellation

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.provider.Telephony
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import org.microg.gms.constellation.proto.CarrierIdChallenge
import org.microg.gms.constellation.proto.CarrierIdChallengeResponse
import org.microg.gms.constellation.proto.CarrierIdError
import org.microg.gms.constellation.proto.Challenge
import org.microg.gms.constellation.proto.ChallengeResponse
import org.microg.gms.constellation.proto.MoChallengeResponse
import org.microg.gms.constellation.proto.MoSmsStatus
import org.microg.gms.constellation.proto.MtChallengeResponse
import org.microg.gms.constellation.proto.Verification
import org.microg.gms.constellation.proto.VerificationState
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "ConstellationChallenge"

/** Play services' longest wait for an MT challenge SMS (`mt_verification_timeout_secs`). */
internal const val MT_MAX_WAIT_MILLIS = 1_800_000L

/** Shorter MT wait when only an app-specific SMS token is armed (no RECEIVE_SMS), so Messages falls back promptly. */
internal const val MT_TOKEN_ONLY_MAX_WAIT_MILLIS = 120_000L

/** Play services' default polling of an MO challenge after the SMS is sent (`mo_ping_intervals`). */
internal val DEFAULT_MO_PING_INTERVALS = listOf(4000L, 1000L, 1000L, 3000L, 5000L, 5000L, 5000L, 5000L, 30000L, 30000L, 30000L, 240000L, 600000L, 300000L)

/** How long an MO challenge waits for the radio's sent result. */
internal const val MO_SEND_TIMEOUT_MILLIS = 60_000L

/** Play services' attempts at one carrier ID challenge (`carrier_id_max_verification_attempt_count`). */
internal const val CARRIER_ID_MAX_ATTEMPTS = 2

/** The TS.43 marker of a carrier ID challenge; Play services 26.45 has TS.43 verification off by default. */
internal const val TS43_CHALLENGE_PREFIX = "[ts43]"

/** Per-SIM challenge state carried across iterations of one verification run so SMS sends and budgets never repeat. */
internal class ChallengeSessionState {
    val sentMoResults = mutableMapOf<String, MoChallengeResponse>()
    val carrierIdAttempts = mutableMapOf<String, Int>()
}

/** What a challenge handler works with; [proceed] sends one answer and returns the server's updated verification. */
internal class ChallengeContext(
    val sim: SimSnapshot,
    val verification: Verification,
    val challenge: Challenge,
    /** Local time after which the server no longer accepts an answer. */
    val deadlineMillis: Long,
    val state: ChallengeSessionState = ChallengeSessionState(),
    val proceed: suspend (ChallengeResponse) -> Verification,
)

/** Answers one challenge type; null when it cannot answer at all (the verification then ends unverified). */
internal fun interface ChallengeHandler {
    suspend fun run(context: ChallengeContext): Verification?
}

/** Whether [this] still waits on the same challenge as [challenge]. */
internal fun Verification.isPendingOn(challenge: Challenge): Boolean =
    state == VerificationState.VERIFICATION_STATE_PENDING && pending?.challenge?.challenge_id == challenge.challenge_id

/**
 * The local deadline of [challenge]: its expiry measured against the server's clock when the server sent one, capped
 * at [maxMillis] from now.
 */
internal fun challengeDeadline(challenge: Challenge, nowMillis: Long, maxMillis: Long = MT_MAX_WAIT_MILLIS): Long {
    val target = challenge.expiry?.target_time.toMillis() ?: return nowMillis + maxMillis
    val serverNow = challenge.expiry?.server_time.toMillis() ?: nowMillis
    return nowMillis + (target - serverNow).coerceIn(0L, maxMillis)
}

// ---------------------------------------------------------------------------------------------------------------------
// MT SMS

/** An SMS that reached Play services during a verification. Bodies hold one-time codes and are never logged. */
internal data class IncomingSms(val subscriptionId: Int, val body: String, val sender: String?, val viaAppToken: Boolean = false)

/**
 * Incoming SMS for one verification run. [open] runs before Sync, so a challenge SMS that arrives before its Proceed
 * is kept.
 */
internal interface SmsInbox {
    fun open(sims: List<SimSnapshot>)
    fun close()

    /** The app-specific SMS token of [subscriptionId] for ClientCapabilities, when Android issued one. */
    fun appSmsToken(subscriptionId: Int): String?

    /** Whether an SMS to [subscriptionId] can reach Play services at all. */
    fun canReceive(subscriptionId: Int): Boolean

    /** Whether [subscriptionId] relies exclusively on the app-specific SMS token (no RECEIVE_SMS broadcast). */
    fun isTokenOnly(subscriptionId: Int): Boolean = false

    /** The first unconsumed SMS to [subscriptionId] (or of unknown subscription) matching [match]. */
    suspend fun await(subscriptionId: Int, match: String, timeoutMillis: Long): IncomingSms?
}

/** The MT challenge: wait for the server's SMS and send its body back. Play services answers empty on a timeout. */
internal class MtSmsChallengeHandler(private val inbox: SmsInbox, private val now: () -> Long = System::currentTimeMillis) : ChallengeHandler {
    override suspend fun run(context: ChallengeContext): Verification {
        val match = context.challenge.mt?.match_text.orEmpty()
        val subscriptionId = context.sim.subscriptionId
        val hasAppToken = inbox.appSmsToken(subscriptionId) != null
        val sms = when {
            !inbox.canReceive(subscriptionId) -> {
                Log.i(TAG, "No way to receive the challenge SMS on subscription $subscriptionId (no app SMS token, no RECEIVE_SMS)")
                null
            }
            match.isBlank() && !hasAppToken -> {
                Log.i(TAG, "MT challenge has blank match_text without an app SMS token; skipping ordinary SMS match")
                null
            }
            else -> {
                val maxWait = if (inbox.isTokenOnly(subscriptionId)) MT_TOKEN_ONLY_MAX_WAIT_MILLIS else MT_MAX_WAIT_MILLIS
                val waitMillis = (context.deadlineMillis - now()).coerceIn(0L, maxWait)
                inbox.await(subscriptionId, match, waitMillis)
            }
        }
        Log.i(TAG, if (sms != null) "Challenge SMS received" else "No challenge SMS before the deadline")
        return context.proceed(ChallengeResponse(mt = MtChallengeResponse(body = sms?.body, sender = sms?.sender)))
    }
}

/**
 * Receives SMS for a verification run: always through an app-specific SMS token per SIM (no permission needed; the
 * SMS goes to Play services instead of the SMS app), and through SMS_RECEIVED when Play services holds RECEIVE_SMS.
 */
internal class AndroidSmsInbox(private val context: Context) : SmsInbox {
    private val received = MutableStateFlow<List<IncomingSms>>(emptyList())
    private val tokens = mutableMapOf<Int, String>()
    private val pendingIntents = mutableListOf<PendingIntent>()
    private var receivers = emptyList<BroadcastReceiver>()
    private var noisy = false

    private fun onSmsIntent(intent: Intent, viaAppToken: Boolean) {
        val messages = runCatching { Telephony.Sms.Intents.getMessagesFromIntent(intent) }.getOrNull()?.filterNotNull().orEmpty()
        if (messages.isEmpty()) return
        val subscriptionId = intent.getIntExtra(EXTRA_SUBSCRIPTION, intent.getIntExtra(SubscriptionManager.EXTRA_SUBSCRIPTION_INDEX, -1))
        val sms = IncomingSms(subscriptionId, messages.joinToString("") { it.messageBody.orEmpty() }, messages.first().originatingAddress, viaAppToken)
        received.update { it + sms }
    }

    private val silentReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = onSmsIntent(intent, viaAppToken = true)
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    override fun open(sims: List<SimSnapshot>) {
        close()
        received.value = emptyList()
        val registered = mutableListOf<BroadcastReceiver>()
        context.registerReceiver(silentReceiver, IntentFilter(ACTION_SILENT_SMS), Context.RECEIVER_NOT_EXPORTED)
        registered += silentReceiver
        noisy = context.checkSelfPermission(Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED
        if (noisy) {
            // SMS_RECEIVED is a protected broadcast: only the system sends it.
            val noisyReceiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) = onSmsIntent(intent, viaAppToken = false)
            }
            context.registerReceiver(noisyReceiver, IntentFilter(Telephony.Sms.Intents.SMS_RECEIVED_ACTION), Context.RECEIVER_EXPORTED)
            registered += noisyReceiver
        }
        receivers = registered
        for (sim in sims) {
            val intent = Intent(ACTION_SILENT_SMS).setPackage(context.packageName).putExtra(EXTRA_SUBSCRIPTION, sim.subscriptionId)
            val pendingIntent = PendingIntent.getBroadcast(
                context, REQUEST_CODES.incrementAndGet(), intent, PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_MUTABLE
            )
            pendingIntents += pendingIntent
            runCatching { smsManager(context, sim.subscriptionId).createAppSpecificSmsToken(pendingIntent) }
                .onFailure { Log.w(TAG, "No app SMS token for subscription ${sim.subscriptionId}: ${it.javaClass.simpleName}") }
                .getOrNull()?.takeIf { it.isNotEmpty() }?.let { tokens[sim.subscriptionId] = it }
        }
    }

    override fun close() {
        receivers.forEach { runCatching { context.unregisterReceiver(it) } }
        receivers = emptyList()
        pendingIntents.forEach { runCatching { it.cancel() } }
        pendingIntents.clear()
        tokens.clear()
        received.value = emptyList()
    }

    override fun appSmsToken(subscriptionId: Int): String? = tokens[subscriptionId]

    override fun canReceive(subscriptionId: Int): Boolean = noisy || tokens.containsKey(subscriptionId)

    override fun isTokenOnly(subscriptionId: Int): Boolean = !noisy && tokens.containsKey(subscriptionId)

    override suspend fun await(subscriptionId: Int, match: String, timeoutMillis: Long): IncomingSms? = withTimeoutOrNull(timeoutMillis) {
        var matched: IncomingSms? = null
        while (matched == null) {
            received.first { list -> list.any { it.matches(subscriptionId, match) } }
            received.update { list ->
                val index = list.indexOfFirst { it.matches(subscriptionId, match) }
                if (index >= 0 && matched == null) {
                    matched = list[index]
                    list.filterIndexed { i, _ -> i != index }
                } else list
            }
        }
        matched
    }

    private fun IncomingSms.matches(subscription: Int, match: String): Boolean {
        if (this.subscriptionId != subscription && this.subscriptionId >= 0) return false
        if (match.isBlank()) return viaAppToken
        return body.contains(match)
    }

    companion object {
        const val ACTION_SILENT_SMS = "org.microg.gms.constellation.SILENT_SMS_RECEIVED"
        private const val EXTRA_SUBSCRIPTION = "org.microg.gms.constellation.SUBSCRIPTION_ID"
        private val REQUEST_CODES = AtomicInteger(0x5c10)
    }
}

@Suppress("DEPRECATION")
private fun smsManager(context: Context, subscriptionId: Int): SmsManager =
    context.getSystemService(SmsManager::class.java)?.createForSubscriptionId(subscriptionId)
        ?: SmsManager.getSmsManagerForSubscriptionId(subscriptionId)

// ---------------------------------------------------------------------------------------------------------------------
// MO SMS

/** Sends the MO challenge SMS and reports the radio's result as Play services does. */
internal fun interface SmsSender {
    suspend fun send(subscriptionId: Int, destination: String, port: Int?, body: String, timeoutMillis: Long): MoChallengeResponse
}

/** Parses `mo_ping_intervals` ("4000,1000,…"); the default list when it is empty or unreadable. */
internal fun moPingIntervals(value: String?): List<Long> =
    value?.split(',')?.mapNotNull { it.trim().toLongOrNull()?.takeIf { ms -> ms > 0 } }?.takeIf { it.isNotEmpty() } ?: DEFAULT_MO_PING_INTERVALS

/**
 * The MO challenge: send the server's SMS from the SIM, then poll Proceed with the send result until the server
 * decides or the challenge expires. A failed send is reported once, so the server can pick another method.
 */
internal class MoSmsChallengeHandler(
    private val sender: SmsSender,
    private val now: () -> Long = System::currentTimeMillis,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) : ChallengeHandler {
    override suspend fun run(context: ChallengeContext): Verification? {
        val mo = context.challenge.mo ?: return null
        val destination = mo.destination?.takeIf { it.isNotEmpty() } ?: return null
        val body = mo.body?.takeIf { it.isNotEmpty() } ?: mo.body_without_persisting.orEmpty()
        val challengeKey = context.challenge.challenge_id?.id.orEmpty()
        // Never re-send an MO SMS for a challenge we already attempted (including UNKNOWN send timeout).
        val prior = context.state.sentMoResults[challengeKey]
        if (prior != null) {
            Log.i(TAG, "MO challenge $challengeKey already attempted (${prior.status}); not re-sending SMS")
            return null
        }
        val timeout = (context.deadlineMillis - now()).coerceIn(0L, MO_SEND_TIMEOUT_MILLIS)
        val result = sender.send(context.sim.subscriptionId, destination, mo.data_port?.port, body, timeout)
        context.state.sentMoResults[challengeKey] = result
        Log.i(TAG, "Challenge SMS send result: ${result.status}")
        val response = ChallengeResponse(mo = result)
        if (result.status != MoSmsStatus.MO_SMS_STATUS_SENT) {
            val answer = context.proceed(response)
            return if (answer.isPendingOn(context.challenge)) null else answer
        }
        var latest = context.verification
        for (interval in moPingIntervals(mo.ping_intervals)) {
            val remaining = context.deadlineMillis - now()
            if (remaining <= 0) break
            sleep(minOf(interval, remaining))
            latest = context.proceed(response)
            if (!latest.isPendingOn(context.challenge)) return latest
        }
        // Polling schedule ended while still pending on the same challenge; return null so the outer loop stops instead of re-sending.
        return null
    }
}

/** Sends through SmsManager with a sent PendingIntent; needs SEND_SMS. */
internal class AndroidSmsSender(private val context: Context) : SmsSender {
    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    override suspend fun send(subscriptionId: Int, destination: String, port: Int?, body: String, timeoutMillis: Long): MoChallengeResponse {
        if (context.checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "Cannot answer an MO challenge without SEND_SMS")
            return MoChallengeResponse(status = MoSmsStatus.MO_SMS_STATUS_FAILED)
        }
        val manager = runCatching { smsManager(context, subscriptionId) }.getOrNull()
            ?: return MoChallengeResponse(status = MoSmsStatus.MO_SMS_STATUS_NO_SMS_MANAGER)
        val action = "$ACTION_SENT.${REQUEST_CODES.incrementAndGet()}"
        val sent = CompletableDeferred<Pair<Int, Int>>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                sent.complete(resultCode to intent.getIntExtra("errorCode", 0))
            }
        }
        context.registerReceiver(receiver, IntentFilter(action), Context.RECEIVER_NOT_EXPORTED)
        try {
            val sentIntent = PendingIntent.getBroadcast(
                context, 0, Intent(action).setPackage(context.packageName), PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_MUTABLE
            )
            try {
                if (port != null && port > 0) {
                    manager.sendDataMessage(destination, null, port.toShort(), body.toByteArray(Charsets.UTF_8), sentIntent, null)
                } else {
                    manager.sendTextMessage(destination, null, body, sentIntent, null)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Sending the challenge SMS failed: ${e.javaClass.simpleName}")
                return MoChallengeResponse(status = MoSmsStatus.MO_SMS_STATUS_FAILED)
            }
            val (resultCode, errorCode) = withTimeoutOrNull(timeoutMillis) { sent.await() }
                ?: return MoChallengeResponse(status = MoSmsStatus.MO_SMS_STATUS_UNKNOWN)
            return MoChallengeResponse(
                status = if (resultCode == Activity.RESULT_OK) MoSmsStatus.MO_SMS_STATUS_SENT else MoSmsStatus.MO_SMS_STATUS_FAILED,
                result_code = resultCode.toLong(),
                error_code = errorCode.toLong(),
            )
        } finally {
            runCatching { context.unregisterReceiver(receiver) }
        }
    }

    companion object {
        private const val ACTION_SENT = "org.microg.gms.constellation.MO_SMS_SENT"
        private val REQUEST_CODES = AtomicInteger(0)
    }
}

// ---------------------------------------------------------------------------------------------------------------------
// Carrier ID (EAP-AKA)

/** TelephonyManager.getIccAuthentication for one subscription; may throw SecurityException. */
internal fun interface IccAuthenticator {
    fun authenticate(subscriptionId: Int, appType: Int, authType: Int, data: String): String?
}

/** Needs READ_PRIVILEGED_PHONE_STATE (the image's privapp allowlist). */
internal class AndroidIccAuthenticator(private val context: Context) : IccAuthenticator {
    @SuppressLint("MissingPermission")
    override fun authenticate(subscriptionId: Int, appType: Int, authType: Int, data: String): String? =
        context.getSystemService(TelephonyManager::class.java)!!.createForSubscriptionId(subscriptionId).getIccAuthentication(appType, authType, data)
}

/**
 * The carrier ID challenge: the SIM answers an EAP-AKA challenge, Proceed sends the answer. A repeated challenge (the
 * server asks again with the same ID) is answered up to [CARRIER_ID_MAX_ATTEMPTS] times.
 */
internal class CarrierIdChallengeHandler(private val authenticator: IccAuthenticator) : ChallengeHandler {
    override suspend fun run(context: ChallengeContext): Verification? {
        var challenge = context.challenge
        var latest = context.verification
        val challengeKey = challenge.challenge_id?.id.orEmpty()
        var used = context.state.carrierIdAttempts[challengeKey] ?: 0
        if (used >= CARRIER_ID_MAX_ATTEMPTS) return null
        while (used < CARRIER_ID_MAX_ATTEMPTS) {
            used++
            context.state.carrierIdAttempts[challengeKey] = used
            val response = respond(context.sim, challenge.carrier_id)
            latest = context.proceed(ChallengeResponse(carrier_id = response))
            if (response.error != null || !latest.isPendingOn(challenge)) return latest
            challenge = latest.pending?.challenge ?: return latest
        }
        val exhausted = context.proceed(ChallengeResponse(carrier_id = CarrierIdChallengeResponse(error = CarrierIdError.CARRIER_ID_ERROR_MAX_ATTEMPTS)))
        return if (exhausted.isPendingOn(challenge)) null else exhausted
    }

    private fun respond(sim: SimSnapshot, challenge: CarrierIdChallenge?): CarrierIdChallengeResponse {
        val data = challenge?.challenge?.takeIf { it.isNotEmpty() }
            ?: return CarrierIdChallengeResponse(error = CarrierIdError.CARRIER_ID_ERROR_NOT_SUPPORTED)
        if (data.startsWith(TS43_CHALLENGE_PREFIX)) {
            Log.i(TAG, "TS.43 carrier challenge is not supported")
            return CarrierIdChallengeResponse(error = CarrierIdError.CARRIER_ID_ERROR_NOT_SUPPORTED)
        }
        val answer = try {
            authenticator.authenticate(
                sim.subscriptionId,
                challenge.app_type?.takeIf { it > 0 } ?: TelephonyManager.APPTYPE_USIM,
                challenge.auth_type?.takeIf { it > 0 } ?: TelephonyManager.AUTHTYPE_EAP_AKA,
                data,
            )
        } catch (e: SecurityException) {
            Log.w(TAG, "SIM authentication refused (READ_PRIVILEGED_PHONE_STATE missing?)")
            return CarrierIdChallengeResponse(error = CarrierIdError.CARRIER_ID_ERROR_OTHER)
        } catch (e: Exception) {
            Log.w(TAG, "SIM authentication failed: ${e.javaClass.simpleName}")
            return CarrierIdChallengeResponse(error = CarrierIdError.CARRIER_ID_ERROR_OTHER)
        }
        return if (answer.isNullOrEmpty()) CarrierIdChallengeResponse(error = CarrierIdError.CARRIER_ID_ERROR_NULL_RESPONSE)
        else CarrierIdChallengeResponse(response = answer)
    }
}
