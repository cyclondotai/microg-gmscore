/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.auth.folsom

import android.accounts.Account
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.PendingIntentCompat
import com.google.android.gms.R
import com.google.android.gms.auth.folsom.SharedKey
import com.google.android.gms.common.api.Status
import okio.ByteString.Companion.toByteString
import org.microg.gms.auth.folsom.ui.FolsomConsentActivity
import org.microg.gms.auth.folsom.utils.FolsomDomainPolicy
import org.microg.gms.auth.folsom.utils.LocalKeyManager
import org.microg.gms.auth.folsom.utils.SecureBox
import org.microg.gms.passwords.DomainLifecycleKind
import org.microg.gms.passwords.DomainLifecyclePhase
import org.microg.gms.passwords.PasswordRepository
import org.microg.gms.passwords.VersionedTrustedVaultKey
import org.microg.gms.phenotype.FolsomPhenotypeConfiguration
import java.security.MessageDigest
import java.util.UUID

private const val TAG = "FolsomDirect"
private const val LSKF_CHANNEL = "folsom_screen_lock_recovery"

/**
 * Folsom operations that GMS 26.45.31 performs directly for an admitted caller: storing delivered shared keys
 * (setKeyMaterial), joining a security domain (joinSecurityDomain), and the LSKF consent prompt. Shared by
 * KeyRetrievalService and the recovery WebView's `window.mm` bridge.
 */
internal object FolsomDirect {
    /** Persists [keys] for [domain]; `chromesync` keys are also handed to the account's password vault. */
    fun saveSharedKeys(context: Context, fence: FolsomAccountFence, domain: String, keys: List<SharedKey>) {
        if (!FolsomDomainPolicy.valid(domain)) throw IllegalArgumentException("Invalid security domain")
        fence.check()
        val converted = keys.map { key ->
            Keys(keyVersion = key.key, keyMaterial = (key.keyMaterial ?: throw IllegalArgumentException("Missing key material")).toByteString())
        }
        LocalKeyManager.getInstance(context).saveKeysForDomain(fence.name, domain, converted, expectedUserId = fence.userId)
        fence.check()
        if (domain == "chromesync") try { adoptPasswordKeys(context, fence, keys) }
        catch (e: Exception) { Log.w(TAG, "Password vault did not adopt recovered keys: ${e::class.simpleName}") }
    }

    /** The vault reads LocalKeyManager when it unlocks; this also keeps the versioned keys enrollment needs. */
    private fun adoptPasswordKeys(context: Context, fence: FolsomAccountFence, keys: List<SharedKey>) {
        val account = Account(fence.name, "com.google")
        val repository = PasswordRepository(context, account)
        repository.enableForFirstParty()
        val parent = repository.trustedVaultRecoveryParent(fence.userId)
        val versioned = ArrayList<VersionedTrustedVaultKey>()
        try {
            keys.forEach { versioned.add(VersionedTrustedVaultKey(it.key, it.keyMaterial ?: throw IllegalArgumentException())) }
            PasswordRepository(context, account, parent).acceptVersionedTrustedVaultKeys(versioned, parent, fence.userId,
                scheduleRefresh = true, authorize = fence::check)
        } finally { versioned.forEach { it.destroy() } }
    }

    fun markKeysStale(context: Context, fence: FolsomAccountFence, domain: String) {
        fence.check()
        LocalKeyManager.getInstance(context).markKeysStale(fence.name, domain, expectedUserId = fence.userId)
    }

    fun setConsent(context: Context, fence: FolsomAccountFence, domain: String, consent: Boolean): Boolean {
        val client = FolsomConsentClient(context, Account(fence.name, "com.google"), fence.userId, fence::check)
        return try { client.set(domain, consent) } finally { client.cancel() }
    }

    /** Adds the member whose SecureBox [publicKey] is given to [domain], wrapping the account's current keys for it. */
    fun joinSecurityDomain(context: Context, fence: FolsomAccountFence, domain: String, publicKey: ByteArray, type: Int) {
        SecureBox.deserializePublicKey(publicKey)
        val client = DomainLifecycleClient(context, Account(fence.name, "com.google"), fence.userId, domain, null, fence::check)
        try {
            val reviewed = client.perform()
            val result = client.perform(DomainLifecycleKind.ADD_MEMBER, reviewed.digest, externalPublic = publicKey, joinOptions = type)
            if (result.operation != DomainLifecycleKind.ADD_MEMBER || result.phase != DomainLifecyclePhase.COMMITTED)
                throw IllegalStateException("Security domain join not confirmed")
        } finally { client.cancel() }
    }

    /**
     * GMS `promptForLskfConsent`: SUCCESS without a prompt when consent is already effective, prompting is off or
     * the cooldown has not passed; otherwise a notification opening the consent screen (or its PendingIntent).
     */
    fun promptForLskfConsent(context: Context, fence: FolsomAccountFence, domain: String,
        caller: FolsomCallerIdentity?, authorize: () -> Unit): Status {
        val client = FolsomConsentClient(context, Account(fence.name, "com.google"), fence.userId, authorize)
        try {
            if (!client.needsConsentPrompt(domain)) return Status.SUCCESS
            val flags = FolsomPhenotypeConfiguration.read(context)
            if (!flags.promptEnabled || !LocalKeyManager.getInstance(context).consentNotificationEligible(
                    fence.name, fence.userId, domain, cooldownMillis = flags.notificationDelayMillis)) return Status.SUCCESS
            return postConsentNotification(context, fence, domain, consentResolution(context, fence, client.prepare(domain, true), caller, authorize), authorize)
        } finally { client.cancel() }
    }

    fun consentResolution(context: Context, fence: FolsomAccountFence, current: FolsomConsentOwnerStatus,
        caller: FolsomCallerIdentity?, authorize: () -> Unit): Status {
        val id = current.id ?: throw IllegalStateException("Recovery consent unavailable")
        val domain = current.domain ?: throw IllegalStateException("Recovery consent unavailable")
        val value = current.value ?: throw IllegalStateException("Recovery consent unavailable")
        authorize()
        val intent = Intent(context, FolsomConsentActivity::class.java).apply {
            data = android.net.Uri.Builder().scheme("microg-folsom").authority("consent").appendPath(UUID.randomUUID().toString()).build()
            putExtra("account", fence.name); putExtra("google_user_id", fence.userId); putExtra("domain", domain)
            putExtra("consent_expected_id", id); putExtra("consent_expected_value", value)
            if (caller != null) {
                putExtra("lifecycle_caller", caller.packageName); putExtra("lifecycle_uid", caller.uid); putExtra("lifecycle_signer", caller.certificate)
                putExtra("lifecycle_expires", SystemClock.elapsedRealtime() + 120_000L)
                putExtra("lifecycle_boot", Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -2))
            }
        }
        val pending = PendingIntentCompat.getActivity(context, 0, intent, PendingIntent.FLAG_ONE_SHOT, false) ?: throw SecurityException()
        authorize()
        return Status(ERROR_CODE_NO_KEYS, "Review recovery on this phone", pending)
    }

    private fun postConsentNotification(context: Context, fence: FolsomAccountFence, domain: String, fallback: Status, authorize: () -> Unit): Status {
        authorize()
        val resolution = fallback.resolution ?: throw SecurityException("Recovery approval unavailable")
        val notifications = NotificationManagerCompat.from(context)
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val permission = Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission("android.permission.POST_NOTIFICATIONS") == PackageManager.PERMISSION_GRANTED
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(NotificationChannel(LSKF_CHANNEL,
            context.getString(R.string.passwords_recoverable_vault_title), NotificationManager.IMPORTANCE_DEFAULT))
        val channelEnabled = Build.VERSION.SDK_INT < 26 || manager.getNotificationChannel(LSKF_CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
        if (!permission || !notifications.areNotificationsEnabled() || !channelEnabled) { authorize(); return fallback }
        val notification = NotificationCompat.Builder(context, LSKF_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle(context.getString(R.string.passwords_recoverable_vault_title))
            .setContentText(context.getString(R.string.passwords_recoverable_vault_confirm))
            .setContentIntent(resolution).setAutoCancel(true).setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setLocalOnly(true).setTimeoutAfter(120_000).build()
        val tag = "folsom-lskf-" + MessageDigest.getInstance("SHA-256")
            .digest((fence.userId + ":" + domain).toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }
        authorize()
        try { notifications.notify(tag, 1, notification) }
        catch (_: SecurityException) { authorize(); return fallback }
        LocalKeyManager.getInstance(context).recordConsentNotificationPosted(fence.name, fence.userId, domain, authorize = authorize)
        authorize()
        // SUCCESS means the owner notification was posted; the PREPARED attempt has not granted consent.
        return Status.SUCCESS
    }

}
