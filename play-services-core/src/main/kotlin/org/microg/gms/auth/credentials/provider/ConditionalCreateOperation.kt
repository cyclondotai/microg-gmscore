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
import com.google.android.gms.fido.fido2.api.common.AuthenticationExtensionsClientOutputs
import com.google.android.gms.fido.fido2.api.common.AuthenticationExtensionsCredPropsOutputs
import com.google.android.gms.fido.fido2.api.common.AuthenticationExtensionsPrfOutputs
import com.google.android.gms.fido.fido2.api.common.AuthenticatorAttestationResponse
import com.google.android.gms.fido.fido2.api.common.BrowserPublicKeyCredentialCreationOptions
import com.google.android.gms.fido.fido2.api.common.EC2Algorithm
import com.google.android.gms.fido.fido2.api.common.PublicKeyCredential
import com.google.android.gms.fido.fido2.api.common.PublicKeyCredentialCreationOptions
import com.google.android.gms.fido.fido2.api.common.RequestOptions
import com.google.android.gms.fido.fido2.api.common.ResidentKeyRequirement
import com.google.android.gms.identitycredentials.CreateCredentialRequest
import com.google.android.gms.identitycredentials.CreateCredentialResponse
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import org.microg.gms.fido.core.checkIsValid
import org.microg.gms.fido.core.getApkKeyHashOrigin
import org.microg.gms.fido.core.getClientDataAndHash
import org.microg.gms.fido.core.protocol.AttestedCredentialData
import org.microg.gms.fido.core.protocol.AuthenticatorData
import org.microg.gms.fido.core.protocol.CoseKey
import org.microg.gms.fido.core.protocol.NoneAttestationObject
import org.microg.gms.fido.core.protocol.encodeCredBlobCreationExtension
import org.microg.gms.passwords.AccountCreationHistory
import org.microg.gms.passwords.ExcludedCredentialExistsException
import org.microg.gms.passwords.NetworkBudget
import org.microg.gms.passwords.PasskeyBlobCreateRequest
import org.microg.gms.passwords.PasskeyExclusions
import org.microg.gms.passwords.PasskeyPrfRequest
import org.microg.gms.passwords.PasskeySecret
import org.microg.gms.passwords.PasswordAffiliationMatcher
import org.microg.gms.passwords.PasswordAssetLinks
import org.microg.gms.passwords.PasswordCaller
import org.microg.gms.passwords.PasswordData
import org.microg.gms.passwords.PasswordRepository
import org.microg.gms.passwords.SyncedPasskey
import org.microg.gms.passwords.SyncedPasskeyManagerActivity
import org.microg.gms.passwords.SyncedPasskeyPrf
import org.microg.gms.passwords.SyncedPasskeyVault
import org.microg.gms.passwords.readLookupSnapshot
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.TimeUnit

private const val COND_OP_TAG = "GcpmCondCreate"

internal sealed class ConditionalCreateOutcome {
    data class Success(
        val response: CreateCredentialResponse,
        val onDelivered: () -> Unit = {},
    ) : ConditionalCreateOutcome()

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

internal sealed class ConditionalAccountLookup {
    data class Found(val candidate: ConditionalPasswordCandidate) : ConditionalAccountLookup()
    data class NotEligible(val gmsErrorCode: Int) : ConditionalAccountLookup()
}

/**
 * Centralized GMS 26.45.31 error mappings matching `apkf.java:482-494`, `apxu.java:94-199`,
 * `aooy.java:78-160`, `aopa.java`, and `cyzt.l`.
 */
internal object ConditionalCreateErrors {
    const val CODE_INTERNAL = 8
    const val CODE_INVALID_CALLING_PACKAGE = 28442
    const val CODE_RP_ID_VALIDATION_FAILED = 50152
    const val CODE_EXCLUDED_CREDENTIAL_EXISTS = 50157
    const val CODE_SCREEN_LOCK_MISSING = 50166
    const val CODE_INVALID_REQUEST = 50180
    const val CODE_UPGRADES_DISABLED = 50181
    const val CODE_NO_ACCOUNT = 50184
    const val CODE_NO_PASSWORDS = 50185
    const val CODE_NO_MATCHING_USERNAME = 50186
    const val CODE_NO_RECENT_PASSWORD = 50187
    const val CODE_VAULT_NOT_READY = 50188

    const val TYPE_CREATE_UNKNOWN = "android.credentials.CreateCredentialException.TYPE_UNKNOWN"
    const val TYPE_CREATE_GPM_CUSTOM = "Google Password Manager"
    const val TYPE_CREATE_DOM_DATA =
        "androidx.credentials.TYPE_CREATE_PUBLIC_KEY_CREDENTIAL_DOM_EXCEPTION/androidx.credentials.TYPE_DATA_ERROR"
    const val TYPE_CREATE_DOM_CONSTRAINT =
        "androidx.credentials.TYPE_CREATE_PUBLIC_KEY_CREDENTIAL_DOM_EXCEPTION/androidx.credentials.TYPE_CONSTRAINT_ERROR"
    const val TYPE_CREATE_DOM_NOT_ALLOWED =
        "androidx.credentials.TYPE_CREATE_PUBLIC_KEY_CREDENTIAL_DOM_EXCEPTION/androidx.credentials.TYPE_NOT_ALLOWED_ERROR"
    const val TYPE_CREATE_DOM_INVALID_STATE =
        "androidx.credentials.TYPE_CREATE_PUBLIC_KEY_CREDENTIAL_DOM_EXCEPTION/androidx.credentials.TYPE_INVALID_STATE_ERROR"
    const val TYPE_CREATE_DOM_UNKNOWN =
        "androidx.credentials.TYPE_CREATE_PUBLIC_KEY_CREDENTIAL_DOM_EXCEPTION/androidx.credentials.TYPE_UNKNOWN_ERROR"

    const val MSG_REQUEST_NOT_CONSTRUCTED = "Request could not be constructed"
    const val MSG_INVALID_REQUEST = "The request is not valid for creating passkey."
    const val MSG_INVALID_CALLING_PACKAGE = "Invalid calling package."
    const val MSG_CONDITIONS_NOT_MET = "Conditions are not met to create a passkey."
    const val MSG_RP_ID_VALIDATION_FAILED = "RP ID cannot be validated."
    const val MSG_SCREEN_LOCK_MISSING = "Screen lock is missing."
    const val MSG_EXCLUDED_CREDENTIAL_EXISTS = "One of the excluded credentials exists on the local device."

    fun formatMessage(code: Int, rawMessage: String?): String {
        val normalized = if (code == CODE_UPGRADES_DISABLED || code in CODE_NO_ACCOUNT..CODE_VAULT_NOT_READY) {
            MSG_CONDITIONS_NOT_MET
        } else {
            rawMessage
        }
        return if (normalized == null) "[$code]" else "[$code] $normalized"
    }

    fun errorTypeFor(code: Int): String = when (code) {
        CODE_RP_ID_VALIDATION_FAILED -> TYPE_CREATE_DOM_DATA
        CODE_SCREEN_LOCK_MISSING -> TYPE_CREATE_DOM_CONSTRAINT
        CODE_INVALID_REQUEST,
        CODE_UPGRADES_DISABLED,
        CODE_NO_ACCOUNT,
        CODE_NO_PASSWORDS,
        CODE_NO_MATCHING_USERNAME,
        CODE_NO_RECENT_PASSWORD,
        -> TYPE_CREATE_DOM_NOT_ALLOWED
        CODE_EXCLUDED_CREDENTIAL_EXISTS,
        CODE_VAULT_NOT_READY,
        -> TYPE_CREATE_DOM_INVALID_STATE
        in 50100..50499 -> TYPE_CREATE_DOM_UNKNOWN
        else -> TYPE_CREATE_GPM_CUSTOM
    }

    fun failure(code: Int, message: String? = null): ConditionalCreateOutcome.Failure {
        val fallback = when (code) {
            CODE_INVALID_CALLING_PACKAGE -> MSG_INVALID_CALLING_PACKAGE
            CODE_RP_ID_VALIDATION_FAILED -> MSG_RP_ID_VALIDATION_FAILED
            CODE_EXCLUDED_CREDENTIAL_EXISTS -> MSG_EXCLUDED_CREDENTIAL_EXISTS
            CODE_SCREEN_LOCK_MISSING -> MSG_SCREEN_LOCK_MISSING
            CODE_INVALID_REQUEST -> MSG_INVALID_REQUEST
            CODE_UPGRADES_DISABLED,
            in CODE_NO_ACCOUNT..CODE_VAULT_NOT_READY,
            -> MSG_CONDITIONS_NOT_MET
            else -> "Internal error."
        }
        return ConditionalCreateOutcome.Failure(
            errorType = errorTypeFor(code),
            errorMessage = formatMessage(code, message ?: fallback),
        )
    }
}

internal interface ConditionalCreateBackend {
    fun resolveCaller(request: CreateCredentialRequest): ConditionalCallerContext
    fun findEligibleAccount(
        caller: ConditionalCallerContext,
        username: String,
        cutoffMillis: Long,
    ): ConditionalAccountLookup
    fun isDeviceSecure(): Boolean
    suspend fun validateRpId(
        options: PublicKeyCredentialCreationOptions,
        caller: ConditionalCallerContext,
        clientDataHash: ByteArray?,
    ): RequestOptions
    fun hasExcludedCredential(
        candidate: ConditionalPasswordCandidate,
        options: PublicKeyCredentialCreationOptions,
        checkActive: () -> Unit = {},
        remainingMillis: () -> Long? = { null },
    ): Boolean
    fun isVaultReady(candidate: ConditionalPasswordCandidate): Boolean
    fun createSyncedPasskey(
        candidate: ConditionalPasswordCandidate,
        base: PublicKeyCredentialCreationOptions,
        requestOptions: RequestOptions,
        requestJson: String,
        caller: ConditionalCallerContext,
        checkActive: () -> Unit = {},
        remainingMillis: () -> Long? = { null },
    ): String
    fun recordPasskeyCreated(candidate: ConditionalPasswordCandidate, nowMillis: Long) = Unit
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
    suspend fun execute(
        request: CreateCredentialRequest,
        checkActive: () -> Unit = {},
        remainingMillis: () -> Long? = { null },
    ): ConditionalCreateOutcome {
        checkActive()
        if (request.type != TYPE_PUBLIC_KEY_CREDENTIAL) {
            return ConditionalCreateOutcome.Failure(TYPE_CREATE_UNKNOWN, ConditionalCreateErrors.MSG_REQUEST_NOT_CONSTRUCTED)
        }
        val subtype = request.credentialData.getString(BUNDLE_KEY_SUBTYPE)
        if (subtype != BUNDLE_VALUE_SUBTYPE_CREATE_PUBLIC_KEY_CREDENTIAL_REQUEST) {
            return ConditionalCreateOutcome.Failure(TYPE_CREATE_UNKNOWN, ConditionalCreateErrors.MSG_REQUEST_NOT_CONSTRUCTED)
        }
        val requestJson = request.credentialData.getString(BUNDLE_KEY_REQUEST_JSON) ?: request.requestJson
        if (requestJson.isNullOrBlank()) {
            return ConditionalCreateOutcome.Failure(TYPE_CREATE_UNKNOWN, ConditionalCreateErrors.MSG_REQUEST_NOT_CONSTRUCTED)
        }
        val clientDataHash = request.credentialData.getByteArray(BUNDLE_KEY_CLIENT_DATA_HASH)

        val options = runCatching {
            JSONObject(requestJson).parsePublicKeyCredentialCreationOptions(requestJson)
        }.getOrElse { e ->
            Log.w(COND_OP_TAG, "Failed to parse conditional create PublicKeyCredentialCreationOptions", e)
            return ConditionalCreateErrors.failure(ConditionalCreateErrors.CODE_INVALID_REQUEST)
        }

        if (!isEligibleForConditionalPasskey(options, requestJson)) {
            return ConditionalCreateErrors.failure(ConditionalCreateErrors.CODE_INVALID_REQUEST)
        }

        checkActive()
        val caller = try {
            backend.resolveCaller(request)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(COND_OP_TAG, "Calling app verification failed for conditional create", e)
            return ConditionalCreateErrors.failure(ConditionalCreateErrors.CODE_INVALID_CALLING_PACKAGE)
        }

        checkActive()
        val cutoffMillis = clockMillis() - passwordUsageValidDurationMs
        val candidate = when (val lookup = try {
            backend.findEligibleAccount(caller, options.user.name, cutoffMillis)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(COND_OP_TAG, "Failed to find eligible account for conditional create", e)
            ConditionalAccountLookup.NotEligible(ConditionalCreateErrors.CODE_NO_RECENT_PASSWORD)
        }) {
            is ConditionalAccountLookup.Found -> lookup.candidate
            is ConditionalAccountLookup.NotEligible -> return ConditionalCreateErrors.failure(lookup.gmsErrorCode)
        }

        if (!candidate.automaticPasskeyUpgradesEnabled) {
            return ConditionalCreateErrors.failure(ConditionalCreateErrors.CODE_UPGRADES_DISABLED)
        }

        checkActive()
        val requestOptions = try {
            backend.validateRpId(options, caller, clientDataHash)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(COND_OP_TAG, "RP ID validation failed for conditional create", e)
            return ConditionalCreateErrors.failure(ConditionalCreateErrors.CODE_RP_ID_VALIDATION_FAILED)
        }

        checkActive()
        if (!backend.isDeviceSecure()) {
            return ConditionalCreateErrors.failure(ConditionalCreateErrors.CODE_SCREEN_LOCK_MISSING)
        }

        checkActive()
        val vaultReady = try {
            backend.isVaultReady(candidate)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(COND_OP_TAG, "Failed to check vault readiness for conditional create", e)
            false
        }
        if (!vaultReady) {
            return ConditionalCreateErrors.failure(ConditionalCreateErrors.CODE_VAULT_NOT_READY)
        }

        checkActive()
        val excludedExists = try {
            backend.hasExcludedCredential(candidate, options, checkActive, remainingMillis)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(COND_OP_TAG, "Failed to check excluded credentials for conditional create", e)
            return ConditionalCreateErrors.failure(
                ConditionalCreateErrors.CODE_INTERNAL,
                e.message ?: "Failed to check existing passkeys.",
            )
        }
        if (excludedExists) {
            return ConditionalCreateErrors.failure(ConditionalCreateErrors.CODE_EXCLUDED_CREDENTIAL_EXISTS)
        }

        checkActive()
        val registrationResponseJson = try {
            backend.createSyncedPasskey(
                candidate = candidate,
                base = options,
                requestOptions = requestOptions,
                requestJson = requestJson,
                caller = caller,
                checkActive = checkActive,
                remainingMillis = remainingMillis,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: ExcludedCredentialExistsException) {
            return ConditionalCreateErrors.failure(ConditionalCreateErrors.CODE_EXCLUDED_CREDENTIAL_EXISTS)
        } catch (e: Exception) {
            Log.w(COND_OP_TAG, "Silent synced passkey creation failed", e)
            return ConditionalCreateErrors.failure(
                ConditionalCreateErrors.CODE_INTERNAL,
                e.message ?: "Failed to create passkey.",
            )
        }

        checkActive()
        val responseBundle = Bundle().apply {
            putString(BUNDLE_KEY_REGISTRATION_RESPONSE_JSON, registrationResponseJson)
        }
        val response = CreateCredentialResponse(TYPE_PUBLIC_KEY_CREDENTIAL, responseBundle)
        val deliveredAtMillis = clockMillis()
        return ConditionalCreateOutcome.Success(
            response = response,
            onDelivered = {
                runCatching { backend.recordPasskeyCreated(candidate, deliveredAtMillis) }
                    .onFailure { Log.w(COND_OP_TAG, "Failed to record account creation history", it) }
                runCatching { backend.notifyPasskeyCreated(candidate, options.rp.id, caller) }
                    .onFailure { Log.w(COND_OP_TAG, "Failed to post passkey-created notification", it) }
            },
        )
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
        const val MSG_CONDITIONS_NOT_MET = ConditionalCreateErrors.MSG_CONDITIONS_NOT_MET

        const val TYPE_CREATE_UNKNOWN = ConditionalCreateErrors.TYPE_CREATE_UNKNOWN
        const val TYPE_CREATE_GPM_CUSTOM = ConditionalCreateErrors.TYPE_CREATE_GPM_CUSTOM
        const val TYPE_CREATE_DOM_DATA = ConditionalCreateErrors.TYPE_CREATE_DOM_DATA
        const val TYPE_CREATE_DOM_CONSTRAINT = ConditionalCreateErrors.TYPE_CREATE_DOM_CONSTRAINT
        const val TYPE_CREATE_DOM_NOT_ALLOWED = ConditionalCreateErrors.TYPE_CREATE_DOM_NOT_ALLOWED
        const val TYPE_CREATE_DOM_INVALID_STATE = ConditionalCreateErrors.TYPE_CREATE_DOM_INVALID_STATE

        /**
         * Matches GMS `apkf.java:151-152`: a password satisfies the 5-minute recency condition iff
         * `lastUsedMillis > cutoffMillis || lastFilledMillis > cutoffMillis` (strict inequality).
         */
        internal fun recentEligibleTimestampMillis(data: PasswordData, cutoffMillis: Long): Long? {
            val latest = maxOf(data.lastUsedMillis, data.lastFilledMillis)
            return latest.takeIf { it > cutoffMillis }
        }

        /**
         * Matches GMS `apzv.java:110` / `aqas.java:18`: among accounts with a matching password used/filled
         * strictly after the 5-minute cutoff, rank strictly by most-recent password/passkey creation timestamp
         * descending, preserving input order on equal timestamps (matching Guava's stable descending sort).
         */
        internal fun selectPreferredCandidate(
            candidates: List<ConditionalPasswordCandidate>,
            creationTimestampMillis: (Account) -> Long,
        ): ConditionalPasswordCandidate? = candidates.maxByOrNull { creationTimestampMillis(it.account) }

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

        /**
         * Builds and serializes the complete WebAuthn registration response JSON (including PRF, credProps,
         * and credBlob/largeBlob extensions) from the prepared credential material before remote persistence.
         */
        internal fun buildConditionalRegistrationResponseJson(
            rpId: String,
            credentialId: ByteArray,
            publicKey: ECPublicKey,
            clientDataJson: ByteArray,
            requestJson: String,
            prfRequest: PasskeyPrfRequest?,
            passkeySecret: PasskeySecret?,
            blobCreate: PasskeyBlobCreateRequest?,
        ): String {
            val cose = CoseKey(EC2Algorithm.ES256, publicKey.w.affineX, publicKey.w.affineY, 1, 32)
            val auth = buildConditionalAuthenticatorData(
                rpId = rpId,
                credentialId = credentialId,
                coseKeyBytes = cose.encode(),
                extensions = blobCreate?.takeIf { it.credBlobRequested }?.let { encodeCredBlobCreationExtension(it.credBlobStored) },
            )
            val attestationResponse = AuthenticatorAttestationResponse(
                credentialId,
                clientDataJson,
                NoneAttestationObject(auth).encode(),
                arrayOf("internal", "hybrid"),
            )
            val prfOutput: AuthenticationExtensionsPrfOutputs? = prfRequest?.let { req ->
                val secret = passkeySecret ?: throw IllegalStateException("Missing passkey secret for PRF evaluation")
                secret.prf(req, credentialId).use(SyncedPasskeyPrf::output)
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
                .setId(credentialId.encodeBase64Url())
                .setRawId(credentialId)
                .setResponse(attestationResponse)
                .setAuthenticatorAttachment("platform")
                .setAuthenticationExtensionsClientOutputs(extensions)
                .build()
            return SyncedPasskeyBlobReads.creationOutput(credential.toJson(), blobCreate)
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
    ): ConditionalAccountLookup {
        val vaults = SyncedPasskeyVault.accounts(context)
        if (vaults.isEmpty()) return ConditionalAccountLookup.NotEligible(ConditionalCreateErrors.CODE_NO_ACCOUNT)
        val budget = NetworkBudget(elapsedRealtime = SystemClock::elapsedRealtime)
        val links = PasswordAssetLinks(context)

        var sawAnyRealmPassword = false
        var sawMatchingUsername = false
        val eligible = ArrayList<ConditionalPasswordCandidate>()
        for (vault in vaults) {
            runCatching {
                val repo = PasswordRepository(context, vault.account)
                if (!repo.enabled) return@runCatching
                val lookup = repo.readLookupSnapshot()
                val matcher = PasswordAffiliationMatcher(context, repo, lookup.snapshot, budget, links)
                val realmMatches = lookup.entries.asSequence()
                    .map { it.second }
                    .filter { data -> caller.realms.any { realm -> matcher.canFill(data, realm) } }
                    .toList()
                if (realmMatches.isEmpty()) return@runCatching
                sawAnyRealmPassword = true
                val usernameMatches = realmMatches.filter { it.username == username }
                if (usernameMatches.isEmpty()) return@runCatching
                sawMatchingUsername = true
                val mostRecent = usernameMatches.asSequence()
                    .mapNotNull { data -> ConditionalCreateOperation.recentEligibleTimestampMillis(data, cutoffMillis) }
                    .maxOrNull() ?: return@runCatching

                val pref = runCatching {
                    repo.cachedPreference(ConditionalCreateOperation.PREF_AUTOMATIC_PASSKEY_UPGRADES)
                }.getOrNull()
                val enabled = pref == null || pref.equals("true", ignoreCase = true)
                eligible.add(
                    ConditionalPasswordCandidate(
                        account = vault.account,
                        accountId = vault.accountId,
                        automaticPasskeyUpgradesEnabled = enabled,
                        recentPasswordTimestampMillis = mostRecent,
                    ),
                )
            }
        }
        val preferred = ConditionalCreateOperation.selectPreferredCandidate(eligible) { account ->
            AccountCreationHistory.getTimestamp(context, account.name)
        }
        if (preferred != null) return ConditionalAccountLookup.Found(preferred)
        return ConditionalAccountLookup.NotEligible(
            when {
                !sawAnyRealmPassword -> ConditionalCreateErrors.CODE_NO_PASSWORDS
                !sawMatchingUsername -> ConditionalCreateErrors.CODE_NO_MATCHING_USERNAME
                else -> ConditionalCreateErrors.CODE_NO_RECENT_PASSWORD
            },
        )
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
        checkActive: () -> Unit,
        remainingMillis: () -> Long?,
    ): Boolean {
        val excluded = options.excludeList.orEmpty().map { it.id }
        if (excluded.isEmpty()) return false
        checkActive()
        val vault = SyncedPasskeyVault(context, candidate.account, candidate.accountId)
        val existing = vault.list(
            refresh = true,
            beforeAttempt = {
                checkActive()
                vault.check()
            },
            remainingMillis = remainingMillis,
        )
        checkActive()
        return PasskeyExclusions.contains(options.rp.id, excluded, existing) ||
            PasskeyExclusions.hasVisibleSameUser(options.rp.id, options.user.id, existing)
    }

    override fun createSyncedPasskey(
        candidate: ConditionalPasswordCandidate,
        base: PublicKeyCredentialCreationOptions,
        requestOptions: RequestOptions,
        requestJson: String,
        caller: ConditionalCallerContext,
        checkActive: () -> Unit,
        remainingMillis: () -> Long?,
    ): String {
        val vault = SyncedPasskeyVault(context, candidate.account, candidate.accountId)
        val verifyBeforeLaunch = {
            checkActive()
            vault.check()
        }
        val prf = SyncedPasskeyRequestSupport.prf(requestJson, true)
        val blobCreate: PasskeyBlobCreateRequest? = SyncedPasskeyBlobReads.create(requestJson)
        try {
            checkActive()
            val (clientData, hash) = getClientDataAndHash(context, requestOptions, caller.packageName)
            if (hash.size != 32) throw SecurityException("Invalid clientDataHash")
            val keyPair = KeyPairGenerator.getInstance("EC").run {
                initialize(ECGenParameterSpec("secp256r1"))
                generateKeyPair()
            }
            val pkcs8 = keyPair.private.encoded ?: throw IllegalStateException("Missing private key encoding")
            val (specifics, registrationResponseJson) = try {
                val pub = keyPair.public as ECPublicKey
                vault.createSpecificsWithSecret(
                    rp = base.rp.id,
                    user = base.user.id,
                    username = base.user.name,
                    display = base.user.displayName.orEmpty(),
                    pkcs8 = pkcs8,
                    verifyOwner = verifyBeforeLaunch,
                    secretDecorator = blobCreate?.let { blob -> { raw -> blob.apply(raw) } },
                    remainingMillis = remainingMillis,
                ) { preparedSpecifics, passkeySecret ->
                    checkActive()
                    ConditionalCreateOperation.buildConditionalRegistrationResponseJson(
                        rpId = base.rp.id,
                        credentialId = preparedSpecifics.credentialId,
                        publicKey = pub,
                        clientDataJson = clientData,
                        requestJson = requestJson,
                        prfRequest = prf,
                        passkeySecret = passkeySecret,
                        blobCreate = blobCreate,
                    )
                }
            } finally {
                pkcs8.fill(0)
                runCatching { keyPair.private.destroy() }
            }

            // Persist only after the full registration response (including PRF/extensions) is prepared.
            // Pre-launch checks and remainingMillis propagate into every network attempt and 401 retry;
            // post-launch writes with unknown outcome still retain pending state for reconciliation.
            vault.create(
                specifics = specifics,
                verifyOwner = { vault.check() },
                excluded = base.excludeList.orEmpty().map { it.id },
                checkBeforeLaunch = verifyBeforeLaunch,
                remainingMillis = remainingMillis,
                rejectExistingSameUser = true,
            )
            checkActive()
            return registrationResponseJson
        } finally {
            blobCreate?.close()
        }
    }

    override fun recordPasskeyCreated(candidate: ConditionalPasswordCandidate, nowMillis: Long) {
        AccountCreationHistory.recordCreation(context, candidate.account.name, nowMillis)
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
        val intent = Intent(context, SyncedPasskeyManagerActivity::class.java).apply {
            putExtra("account", candidate.account.name)
            putExtra("google_user_id", candidate.accountId)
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
