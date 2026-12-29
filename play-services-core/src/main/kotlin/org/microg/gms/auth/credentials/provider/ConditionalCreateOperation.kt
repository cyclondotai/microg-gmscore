/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.auth.credentials.provider

import android.Manifest
import android.accounts.Account
import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.SigningInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.PendingIntentCompat
import androidx.core.content.ContextCompat
import androidx.core.os.BundleCompat
import androidx.credentials.provider.CallingAppInfo
import com.google.android.gms.R
import com.google.android.gms.credential.manager.EXTRA_KEY_ACCOUNT_NAME
import com.google.android.gms.credential.manager.PASSWORD_MANAGER_CLASS_NAME
import com.google.android.gms.fido.fido2.api.common.AuthenticationExtensionsClientOutputs
import com.google.android.gms.fido.fido2.api.common.AuthenticationExtensionsCredPropsOutputs
import com.google.android.gms.fido.fido2.api.common.AuthenticatorAttestationResponse
import com.google.android.gms.fido.fido2.api.common.BrowserPublicKeyCredentialCreationOptions
import com.google.android.gms.fido.fido2.api.common.EC2Algorithm
import com.google.android.gms.fido.fido2.api.common.PublicKeyCredential
import com.google.android.gms.fido.fido2.api.common.PublicKeyCredentialCreationOptions
import com.google.android.gms.fido.fido2.api.common.RequestOptions
import com.google.android.gms.fido.fido2.api.common.ResidentKeyRequirement
import com.google.android.gms.identitycredentials.CreateCredentialRequest
import com.google.android.gms.identitycredentials.CreateCredentialResponse
import org.json.JSONObject
import org.microg.gms.fido.core.checkIsValid
import org.microg.gms.fido.core.getApkKeyHashOrigin
import org.microg.gms.fido.core.getClientDataAndHash
import org.microg.gms.fido.core.protocol.AttestedCredentialData
import org.microg.gms.fido.core.protocol.AuthenticatorData
import org.microg.gms.fido.core.protocol.CoseKey
import org.microg.gms.fido.core.protocol.NoneAttestationObject
import org.microg.gms.fido.core.protocol.encodeCredBlobCreationExtension
import org.microg.gms.passwords.NetworkBudget
import org.microg.gms.passwords.PasskeyBlobCreateRequest
import org.microg.gms.passwords.PasskeyExclusions
import org.microg.gms.passwords.PasswordAffiliationMatcher
import org.microg.gms.passwords.PasswordAssetLinks
import org.microg.gms.passwords.PasswordCaller
import org.microg.gms.passwords.PasswordData
import org.microg.gms.passwords.PasswordRepository
import org.microg.gms.passwords.SyncedPasskey
import org.microg.gms.passwords.SyncedPasskeyPrf
import org.microg.gms.passwords.SyncedPasskeyVault
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.TimeUnit

private const val COND_OP_TAG = "GcpmCondCreate"

internal sealed class ConditionalCreateOutcome {
    data class Success(val response: CreateCredentialResponse) : ConditionalCreateOutcome()
    data class Failure(val errorType: String, val errorMessage: String) : ConditionalCreateOutcome()
}

internal data class ConditionalCallerContext(
    val packageName: String,
    val origin: String?,
    val realms: Set<String>,
    val isBrowser: Boolean,
)

internal data class ConditionalPasswordCandidate(
    val account: Account,
    val accountId: String,
    val automaticPasskeyUpgradesEnabled: Boolean,
    val recentPasswordTimestampMillis: Long,
)

internal interface ConditionalCreateBackend {
    fun resolveCaller(request: CreateCredentialRequest): ConditionalCallerContext
    fun findEligibleAccount(
        caller: ConditionalCallerContext,
        username: String,
        cutoffMillis: Long,
    ): ConditionalPasswordCandidate?
    fun isDeviceSecure(): Boolean
    suspend fun validateRpId(
        options: PublicKeyCredentialCreationOptions,
        caller: ConditionalCallerContext,
        clientDataHash: ByteArray?,
    ): RequestOptions
    fun hasExcludedCredential(
        candidate: ConditionalPasswordCandidate,
        options: PublicKeyCredentialCreationOptions,
    ): Boolean
    fun isVaultReady(candidate: ConditionalPasswordCandidate): Boolean
    fun createSyncedPasskey(
        candidate: ConditionalPasswordCandidate,
        base: PublicKeyCredentialCreationOptions,
        requestOptions: RequestOptions,
        requestJson: String,
        caller: ConditionalCallerContext,
    ): String
    fun notifyPasskeyCreated(
        candidate: ConditionalPasswordCandidate,
        rpId: String,
        caller: ConditionalCallerContext,
    )
}

/**
 * Silent automatic passkey creation handler matching GMS SilentCreateChromeSyncKeyOperation (apkf).
 * Only creates a synced passkey when every GMS precondition holds; otherwise returns a clean
 * failure without ever displaying interactive UI.
 */
internal class ConditionalCreateOperation(
    private val backend: ConditionalCreateBackend,
    private val clockMillis: () -> Long = System::currentTimeMillis,
    private val passwordUsageValidDurationMs: Long = TimeUnit.MINUTES.toMillis(5),
) {
    suspend fun execute(request: CreateCredentialRequest): ConditionalCreateOutcome {
        if (request.type != TYPE_PUBLIC_KEY_CREDENTIAL) {
            return ConditionalCreateOutcome.Failure(TYPE_CREATE_UNKNOWN, "Request could not be constructed")
        }
        val subtype = request.credentialData.getString(BUNDLE_KEY_SUBTYPE)
        if (subtype != BUNDLE_VALUE_SUBTYPE_CREATE_PUBLIC_KEY_CREDENTIAL_REQUEST) {
            return ConditionalCreateOutcome.Failure(TYPE_CREATE_UNKNOWN, "Request could not be constructed")
        }
        val requestJson = request.credentialData.getString(BUNDLE_KEY_REQUEST_JSON) ?: request.requestJson
        if (requestJson.isNullOrBlank()) {
            return ConditionalCreateOutcome.Failure(TYPE_CREATE_UNKNOWN, "Request could not be constructed")
        }
        val clientDataHash = request.credentialData.getByteArray(BUNDLE_KEY_CLIENT_DATA_HASH)

        val options = runCatching {
            JSONObject(requestJson).parsePublicKeyCredentialCreationOptions(requestJson)
        }.getOrElse { e ->
            Log.w(COND_OP_TAG, "Failed to parse conditional create PublicKeyCredentialCreationOptions", e)
            return ConditionalCreateOutcome.Failure(TYPE_CREATE_UNKNOWN, "The request is not valid for creating passkey.")
        }

        if (!isEligibleForConditionalPasskey(options, requestJson)) {
            return ConditionalCreateOutcome.Failure(TYPE_CREATE_UNKNOWN, "The request is not valid for creating passkey.")
        }

        val caller = runCatching {
            backend.resolveCaller(request)
        }.getOrElse { e ->
            Log.w(COND_OP_TAG, "Calling app verification failed for conditional create", e)
            return ConditionalCreateOutcome.Failure(TYPE_CREATE_UNKNOWN, "Invalid calling package.")
        }

        val cutoffMillis = clockMillis() - passwordUsageValidDurationMs
        val candidate = runCatching {
            backend.findEligibleAccount(caller, options.user.name, cutoffMillis)
        }.getOrElse { e ->
            Log.w(COND_OP_TAG, "Failed to find eligible account for conditional create", e)
            null
        } ?: return ConditionalCreateOutcome.Failure(TYPE_CREATE_UNKNOWN, MSG_CONDITIONS_NOT_MET)

        if (!candidate.automaticPasskeyUpgradesEnabled) {
            return ConditionalCreateOutcome.Failure(TYPE_CREATE_UNKNOWN, MSG_CONDITIONS_NOT_MET)
        }

        val requestOptions = runCatching {
            backend.validateRpId(options, caller, clientDataHash)
        }.getOrElse { e ->
            Log.w(COND_OP_TAG, "RP ID validation failed for conditional create", e)
            return ConditionalCreateOutcome.Failure(TYPE_CREATE_DOM_SECURITY, "RP ID cannot be validated.")
        }

        if (!backend.isDeviceSecure()) {
            return ConditionalCreateOutcome.Failure(TYPE_CREATE_DOM_NOT_ALLOWED, "Screen lock is missing.")
        }

        val vaultReady = runCatching { backend.isVaultReady(candidate) }.getOrDefault(false)
        if (!vaultReady) {
            return ConditionalCreateOutcome.Failure(TYPE_CREATE_UNKNOWN, MSG_CONDITIONS_NOT_MET)
        }

        val excludedExists = runCatching {
            backend.hasExcludedCredential(candidate, options)
        }.getOrElse { e ->
            Log.w(COND_OP_TAG, "Failed to check excluded credentials for conditional create", e)
            return ConditionalCreateOutcome.Failure(TYPE_CREATE_UNKNOWN, e.message ?: "Failed to check existing passkeys.")
        }
        if (excludedExists) {
            return ConditionalCreateOutcome.Failure(
                TYPE_CREATE_DOM_INVALID_STATE,
                "One of the excluded credentials exists on the local device.",
            )
        }

        val registrationResponseJson = runCatching {
            backend.createSyncedPasskey(candidate, options, requestOptions, requestJson, caller)
        }.getOrElse { e ->
            Log.w(COND_OP_TAG, "Silent synced passkey creation failed", e)
            return ConditionalCreateOutcome.Failure(TYPE_CREATE_UNKNOWN, e.message ?: "Failed to create passkey.")
        }

        val responseBundle = Bundle().apply {
            putString(BUNDLE_KEY_REGISTRATION_RESPONSE_JSON, registrationResponseJson)
        }
        val response = CreateCredentialResponse(TYPE_PUBLIC_KEY_CREDENTIAL, responseBundle)
        runCatching { backend.notifyPasskeyCreated(candidate, options.rp.id, caller) }
            .onFailure { Log.w(COND_OP_TAG, "Failed to post passkey-created notification", it) }
        return ConditionalCreateOutcome.Success(response)
    }

    companion object {
        const val TYPE_PUBLIC_KEY_CREDENTIAL = "androidx.credentials.TYPE_PUBLIC_KEY_CREDENTIAL"
        const val BUNDLE_KEY_SUBTYPE = "androidx.credentials.BUNDLE_KEY_SUBTYPE"
        const val BUNDLE_VALUE_SUBTYPE_CREATE_PUBLIC_KEY_CREDENTIAL_REQUEST =
            "androidx.credentials.BUNDLE_VALUE_SUBTYPE_CREATE_PUBLIC_KEY_CREDENTIAL_REQUEST"
        const val BUNDLE_KEY_REQUEST_JSON = "androidx.credentials.BUNDLE_KEY_REQUEST_JSON"
        const val BUNDLE_KEY_CLIENT_DATA_HASH = "androidx.credentials.BUNDLE_KEY_CLIENT_DATA_HASH"
        const val BUNDLE_KEY_REGISTRATION_RESPONSE_JSON = "androidx.credentials.BUNDLE_KEY_REGISTRATION_RESPONSE_JSON"
        const val EXTRA_CALLING_APP_INFO = "androidx.credentials.providerevents.extra.CALLING_APP_INFO"
        const val EXTRA_CREDENTIAL_REQUEST_ORIGIN = "androidx.credentials.provider.extra.CREDENTIAL_REQUEST_ORIGIN"
        const val EXTRA_CREDENTIAL_REQUEST_PACKAGE_NAME = "androidx.credentials.provider.extra.CREDENTIAL_REQUEST_PACKAGE_NAME"
        const val EXTRA_CREDENTIAL_REQUEST_SIGNING_INFO = "androidx.credentials.provider.extra.CREDENTIAL_REQUEST_SIGNING_INFO"
        const val PREF_AUTOMATIC_PASSKEY_UPGRADES = "credentials_enable_automatic_passkey_upgrades"
        const val MSG_CONDITIONS_NOT_MET = "Conditions are not met to create a passkey."

        const val TYPE_CREATE_UNKNOWN = "android.credentials.CreateCredentialException.TYPE_UNKNOWN"
        const val TYPE_CREATE_DOM_SECURITY =
            "androidx.credentials.TYPE_CREATE_PUBLIC_KEY_CREDENTIAL_DOM_EXCEPTION/androidx.credentials.TYPE_SECURITY_ERROR"
        const val TYPE_CREATE_DOM_NOT_ALLOWED =
            "androidx.credentials.TYPE_CREATE_PUBLIC_KEY_CREDENTIAL_DOM_EXCEPTION/androidx.credentials.TYPE_NOT_ALLOWED_ERROR"
        const val TYPE_CREATE_DOM_INVALID_STATE =
            "androidx.credentials.TYPE_CREATE_PUBLIC_KEY_CREDENTIAL_DOM_EXCEPTION/androidx.credentials.TYPE_INVALID_STATE_ERROR"

        /** Matches GMS apcu.g: conditional passkey creation requires discoverable (resident) key selection. */
        internal fun isEligibleForConditionalPasskey(
            options: PublicKeyCredentialCreationOptions,
            requestJson: String,
        ): Boolean {
            val criteria = options.authenticatorSelection ?: return false
            val effectiveResidentKey = criteria.residentKeyRequirement
                ?: if (criteria.requireResidentKey == true) {
                    ResidentKeyRequirement.RESIDENT_KEY_REQUIRED
                } else {
                    ResidentKeyRequirement.RESIDENT_KEY_DISCOURAGED
                }
            if (effectiveResidentKey != ResidentKeyRequirement.RESIDENT_KEY_REQUIRED &&
                effectiveResidentKey != ResidentKeyRequirement.RESIDENT_KEY_PREFERRED
            ) {
                return false
            }
            return runCatching { SyncedPasskey.checkedRp(options.rp.id) }.isSuccess &&
                SyncedPasskeyRequestSupport.create(requestJson)
        }

        /**
         * GMS 26.45.31 `BuildRegistrationAuthenticatorDataOperation` (`aphs.java:58-63`) & WebAuthn L3 §5.1.3:
         * conditional passkey creation runs silently without a user presence or verification ceremony, so
         * UP (0x01) and UV (0x04) must stay clear while AT (0x40), BE (0x08), and BS (0x10) are set (0x58).
         */
        internal fun buildConditionalAuthenticatorData(
            rpId: String,
            credentialId: ByteArray,
            coseKeyBytes: ByteArray,
            extensions: ByteArray? = null,
        ): AuthenticatorData = AuthenticatorData(
            MessageDigest.getInstance("SHA-256").digest(rpId.toByteArray(Charsets.UTF_8)),
            false,
            false,
            0,
            AttestedCredentialData(ByteArray(16), credentialId, coseKeyBytes),
            extensions,
        ).apply {
            backupEligible = true
            backedUp = true
        }
    }
}

@RequiresApi(34)
internal class AndroidConditionalCreateBackend(context: Context) : ConditionalCreateBackend {
    private val context = context.applicationContext

    override fun resolveCaller(request: CreateCredentialRequest): ConditionalCallerContext {
        val callingBundle = request.candidateQueryData.getBundle(ConditionalCreateOperation.EXTRA_CALLING_APP_INFO)
            ?: throw SecurityException("Missing CALLING_APP_INFO bundle")
        val packageName = callingBundle.getString(ConditionalCreateOperation.EXTRA_CREDENTIAL_REQUEST_PACKAGE_NAME)
            ?.takeIf { it.isNotBlank() } ?: throw SecurityException("Missing calling package")
        val origin = callingBundle.getString(ConditionalCreateOperation.EXTRA_CREDENTIAL_REQUEST_ORIGIN)
        val claimedSigningInfo = BundleCompat.getParcelable(
            callingBundle,
            ConditionalCreateOperation.EXTRA_CREDENTIAL_REQUEST_SIGNING_INFO,
            SigningInfo::class.java,
        ) ?: throw SecurityException("Missing signing info")

        val actualSigningInfo = context.packageManager
            .getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            ?.signingInfo ?: throw SecurityException("Installed package signing info missing")

        val actualSigner = actualSigningInfo.apkContentsSigners?.singleOrNull()?.toByteArray()
            ?: throw SecurityException("Unsupported signer configuration")
        val claimedSigner = claimedSigningInfo.apkContentsSigners?.singleOrNull()?.toByteArray()
            ?: throw SecurityException("Unsupported claimed signer configuration")
        if (!MessageDigest.isEqual(actualSigner, claimedSigner)) {
            throw SecurityException("Signing info mismatch")
        }

        val callingAppInfo = CallingAppInfo(packageName, claimedSigningInfo, origin)
        val caller = PasswordCaller.from(callingAppInfo)
        val isBrowser = caller.realms.single().startsWith("https://")
        return ConditionalCallerContext(
            packageName = packageName,
            origin = if (isBrowser) caller.realms.single().removeSuffix("/") else null,
            realms = caller.realms,
            isBrowser = isBrowser,
        )
    }

    override fun findEligibleAccount(
        caller: ConditionalCallerContext,
        username: String,
        cutoffMillis: Long,
    ): ConditionalPasswordCandidate? {
        val vaults = SyncedPasskeyVault.accounts(context)
        if (vaults.isEmpty()) return null
        val budget = NetworkBudget(elapsedRealtime = SystemClock::elapsedRealtime)
        val links = PasswordAssetLinks(context)

        var best: ConditionalPasswordCandidate? = null
        for (vault in vaults) {
            val candidate = runCatching {
                val repo = PasswordRepository(context, vault.account)
                if (!repo.enabled) return@runCatching null
                val lookup = repo.readLookupSnapshot()
                val matcher = PasswordAffiliationMatcher(context, repo, lookup.snapshot, budget, links)
                val mostRecent = lookup.entries.asSequence()
                    .map { it.second }
                    .filter { data ->
                        data.username == username &&
                            caller.realms.any { realm -> matcher.canFill(data, realm) }
                    }
                    .map { data -> maxOf(data.lastUsedMillis, data.lastFilledMillis) }
                    .filter { ts -> ts > cutoffMillis }
                    .maxOrNull() ?: return@runCatching null

                val pref = runCatching {
                    repo.cachedPreference(ConditionalCreateOperation.PREF_AUTOMATIC_PASSKEY_UPGRADES)
                }.getOrNull()
                val enabled = pref == null || pref.equals("true", ignoreCase = true)
                ConditionalPasswordCandidate(
                    account = vault.account,
                    accountId = vault.accountId,
                    automaticPasskeyUpgradesEnabled = enabled,
                    recentPasswordTimestampMillis = mostRecent,
                )
            }.getOrNull() ?: continue

            if (best == null || candidate.recentPasswordTimestampMillis > best.recentPasswordTimestampMillis) {
                best = candidate
            }
        }
        return best
    }

    override fun isDeviceSecure(): Boolean {
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        return keyguard?.isDeviceSecure == true
    }

    override suspend fun validateRpId(
        options: PublicKeyCredentialCreationOptions,
        caller: ConditionalCallerContext,
        clientDataHash: ByteArray?,
    ): RequestOptions {
        val resolvedOrigin = caller.origin ?: getApkKeyHashOrigin(context, caller.packageName)
        val requestOptions: RequestOptions = if (caller.isBrowser) {
            BrowserPublicKeyCredentialCreationOptions.Builder()
                .setPublicKeyCredentialCreationOptions(options)
                .setOrigin(Uri.parse(resolvedOrigin))
                .apply { clientDataHash?.let(::setClientDataHash) }
                .build()
        } else {
            options
        }
        requestOptions.checkIsValid(context, resolvedOrigin, caller.packageName)
        return requestOptions
    }

    override fun isVaultReady(candidate: ConditionalPasswordCandidate): Boolean {
        val vault = SyncedPasskeyVault(context, candidate.account, candidate.accountId)
        return vault.hasDomainKeys() && !vault.hasPendingCreate()
    }

    override fun hasExcludedCredential(
        candidate: ConditionalPasswordCandidate,
        options: PublicKeyCredentialCreationOptions,
    ): Boolean {
        val excluded = options.excludeList.orEmpty().map { it.id }
        if (excluded.isEmpty()) return false
        val vault = SyncedPasskeyVault(context, candidate.account, candidate.accountId)
        val existing = vault.list(refresh = true)
        return PasskeyExclusions.contains(options.rp.id, excluded, existing)
    }

    override fun createSyncedPasskey(
        candidate: ConditionalPasswordCandidate,
        base: PublicKeyCredentialCreationOptions,
        requestOptions: RequestOptions,
        requestJson: String,
        caller: ConditionalCallerContext,
    ): String {
        val vault = SyncedPasskeyVault(context, candidate.account, candidate.accountId)
        val verifySilent = { vault.check() }
        val prf = SyncedPasskeyRequestSupport.prf(requestJson, true)
        val blobCreate: PasskeyBlobCreateRequest? = SyncedPasskeyBlobReads.create(requestJson)
        try {
            val keyPair = KeyPairGenerator.getInstance("EC").run {
                initialize(ECGenParameterSpec("secp256r1"))
                generateKeyPair()
            }
            val pkcs8 = keyPair.private.encoded ?: throw IllegalStateException("Missing private key encoding")
            val (specifics, attestationResponse) = try {
                val specifics = vault.createSpecifics(
                    rp = base.rp.id,
                    user = base.user.id,
                    username = base.user.name,
                    display = base.user.displayName.orEmpty(),
                    pkcs8 = pkcs8,
                    verifyOwner = verifySilent,
                    secretDecorator = blobCreate?.let { blob -> { raw -> blob.apply(raw) } },
                )
                val (clientData, hash) = getClientDataAndHash(context, requestOptions, caller.packageName)
                if (hash.size != 32) throw SecurityException("Invalid clientDataHash")
                val pub = keyPair.public as ECPublicKey
                val cose = CoseKey(EC2Algorithm.ES256, pub.w.affineX, pub.w.affineY, 1, 32)
                val auth = ConditionalCreateOperation.buildConditionalAuthenticatorData(
                    rpId = base.rp.id,
                    credentialId = specifics.credentialId,
                    coseKeyBytes = cose.encode(),
                    extensions = blobCreate?.takeIf { it.credBlobRequested }?.let { encodeCredBlobCreationExtension(it.credBlobStored) },
                )
                vault.create(specifics, verifySilent, base.excludeList.orEmpty().map { it.id })
                specifics to AuthenticatorAttestationResponse(
                    specifics.credentialId,
                    clientData,
                    NoneAttestationObject(auth).encode(),
                    arrayOf("internal", "hybrid"),
                )
            } finally {
                pkcs8.fill(0)
                runCatching { keyPair.private.destroy() }
            }

            val prfOutput = prf?.let { request ->
                vault.withSecret(specifics.tag, base.rp.id, listOf(specifics.credentialId), verifySilent) { item, secret ->
                    secret.prf(request, item.credentialId).use(SyncedPasskeyPrf::output)
                }
            }
            val credProps = if (SyncedPasskeyRequestSupport.credProps(requestJson)) {
                AuthenticationExtensionsCredPropsOutputs(true)
            } else {
                null
            }
            val extensions = if (prfOutput == null && credProps == null) {
                null
            } else {
                AuthenticationExtensionsClientOutputs(null, null, credProps, prfOutput, null)
            }
            val credential = PublicKeyCredential.Builder()
                .setId(specifics.credentialId.encodeBase64Url())
                .setRawId(specifics.credentialId)
                .setResponse(attestationResponse)
                .setAuthenticatorAttachment("platform")
                .setAuthenticationExtensionsClientOutputs(extensions)
                .build()
            return SyncedPasskeyBlobReads.creationOutput(credential.toJson(), blobCreate)
        } finally {
            blobCreate?.close()
        }
    }

    override fun notifyPasskeyCreated(
        candidate: ConditionalPasswordCandidate,
        rpId: String,
        caller: ConditionalCallerContext,
    ) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val displayTarget = if (caller.isBrowser) {
            rpId
        } else {
            runCatching {
                val appInfo = context.packageManager.getApplicationInfo(caller.packageName, 0)
                context.packageManager.getApplicationLabel(appInfo)?.toString()?.takeIf { it.isNotBlank() }
            }.getOrNull() ?: rpId
        }
        val signOnRealm = if (rpId.contains(':')) rpId else "https://$rpId/"
        val intent = Intent().setClassName(context, PASSWORD_MANAGER_CLASS_NAME).apply {
            putExtra(EXTRA_KEY_ACCOUNT_NAME, candidate.account.name)
            putExtra("pwm.DataFieldNames.accountName", candidate.account.name)
            putExtra("pwm.DataFieldNames.detailsScreenAsStartScreen", true)
            putExtra("pwm.DataFieldNames.suggestionsSignOnRealm", signOnRealm)
            putExtra("pwm.DataFieldNames.deepLinkToSignonRealm", signOnRealm)
        }
        val managePendingIntent = PendingIntentCompat.getActivity(
            context,
            (candidate.account.name + ":" + rpId).hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT,
            false,
        )
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                context.getString(R.string.passwords_conditional_create_notification_channel),
                NotificationManager.IMPORTANCE_DEFAULT,
            )
            (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)
                ?.createNotificationChannel(channel)
        }
        val notificationId = candidate.account.name.hashCode() + NOTIFICATION_ID_SALT + displayTarget.hashCode()
        val notification = NotificationCompat.Builder(context, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_manage_accounts)
            .setContentTitle(context.getString(R.string.passwords_conditional_create_notification_title))
            .setContentText(
                context.getString(
                    R.string.passwords_conditional_create_notification_body,
                    displayTarget,
                    candidate.account.name,
                ),
            )
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .apply {
                if (managePendingIntent != null) {
                    setContentIntent(managePendingIntent)
                    addAction(
                        0,
                        context.getString(R.string.passwords_conditional_create_notification_manage),
                        managePendingIntent,
                    )
                }
            }
            .build()
        NotificationManagerCompat.from(context).notify(NOTIFICATION_TAG, notificationId, notification)
    }

    private companion object {
        const val NOTIFICATION_CHANNEL_ID = "passkey_created_notification_channel_id"
        const val NOTIFICATION_TAG = "passkey_created_notification_tag"
        const val NOTIFICATION_ID_SALT = 736188125
    }
}
