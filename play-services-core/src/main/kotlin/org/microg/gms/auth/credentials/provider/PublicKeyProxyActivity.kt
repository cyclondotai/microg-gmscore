/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.auth.credentials.provider

import android.content.Intent
import android.accounts.Account
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.view.MotionEvent
import android.app.KeyguardManager
import androidx.appcompat.app.AlertDialog
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.net.toUri
import androidx.credentials.CreatePublicKeyCredentialRequest
import androidx.credentials.CreatePublicKeyCredentialResponse
import androidx.credentials.GetCredentialResponse
import androidx.credentials.GetPublicKeyCredentialOption
import androidx.credentials.exceptions.CreateCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.domerrors.AbortError
import androidx.credentials.exceptions.domerrors.ConstraintError
import androidx.credentials.exceptions.domerrors.DataError
import androidx.credentials.exceptions.domerrors.DomError
import androidx.credentials.exceptions.domerrors.EncodingError
import androidx.credentials.exceptions.domerrors.InvalidStateError
import androidx.credentials.exceptions.domerrors.NetworkError
import androidx.credentials.exceptions.domerrors.NotAllowedError
import androidx.credentials.exceptions.domerrors.NotSupportedError
import androidx.credentials.exceptions.domerrors.SecurityError
import androidx.credentials.exceptions.domerrors.TimeoutError
import androidx.credentials.exceptions.domerrors.UnknownError
import androidx.credentials.exceptions.publickeycredential.CreatePublicKeyCredentialDomException
import androidx.credentials.exceptions.publickeycredential.GetPublicKeyCredentialDomException
import androidx.credentials.provider.ProviderCreateCredentialRequest
import androidx.credentials.provider.ProviderGetCredentialRequest
import com.google.android.gms.fido.Fido.FIDO2_KEY_CREDENTIAL_EXTRA
import com.google.android.gms.fido.fido2.api.common.*
import org.json.JSONObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.microg.gms.auth.folsom.ui.GenericActivity
import org.microg.gms.passwords.rejectsPasswordTouch
import org.microg.gms.auth.credentials.buildFidoAuthenticateIntent
import org.microg.gms.fido.core.ui.AuthenticatorActivity.Companion.KEY_CREDENTIAL_ID
import org.microg.gms.fido.core.ui.AuthenticatorActivity.Companion.SOURCE_APP
import org.microg.gms.fido.core.ui.AuthenticatorActivity.Companion.SOURCE_BROWSER
import org.microg.gms.fido.core.ui.AuthenticatorActivity.Companion.TYPE_REGISTER
import org.microg.gms.fido.core.ui.AuthenticatorActivity.Companion.TYPE_SIGN

private const val TAG = "PublicKeyProxyActivity"
private const val REQUEST_CODE_FIDO = 1001

fun String?.isHttpsUrl(): Boolean = this?.startsWith("https://") == true

@RequiresApi(34)
class PublicKeyProxyActivity : CredentialProviderActivity() {
    private var passkeyRecovery: CompletableDeferred<Boolean>? = null
    private var passkeyOwner: CompletableDeferred<Boolean>? = null
    private var fidoRequestPending = false

    override fun onCreate(savedInstanceState: Bundle?) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.decorView.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        fidoRequestPending = savedInstanceState?.getBoolean(STATE_FIDO_REQUEST_PENDING, false) == true
        super.onCreate(savedInstanceState)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_FIDO_REQUEST_PENDING, fidoRequestPending)
    }

    override fun shouldDispatchOnRecreate(savedInstanceState: Bundle): Boolean =
        !savedInstanceState.getBoolean(STATE_FIDO_REQUEST_PENDING, false)

    /** Android's "another device" entry from [RemoteService]: only the cross-device QR flow, never a local passkey. */
    private val isRemoteEntry: Boolean
        get() = intent.action == RemoteService.ACTION_REMOTE_ENTRY

    override fun onProviderGetCredentialRequest(request: ProviderGetCredentialRequest) {
        val remote = isRemoteEntry
        if (!remote && SyncedPasskeyProvider.get(this, request)) return
        // Android gives the hybrid service's remote entry every option the caller asked for, in the caller's order,
        // so a password option can come before the passkey option.
        val option = request.credentialOptions.filterIsInstance<GetPublicKeyCredentialOption>().firstOrNull()
            ?: throw IllegalArgumentException("No passkey option in request")

        val isBrowserRequest = request.callingAppInfo.origin.isHttpsUrl()

        val options = JSONObject(option.requestJson).parsePublicKeyCredentialRequestOptions(option.requestJson)
        val credentialIdString = intent.getStringExtra(KEY_CREDENTIAL_ID)

        val (optionsBytes, source) = buildRequestOptions(options, isBrowserRequest, request.callingAppInfo.origin, option.clientDataHash)
        val fidoIntent = buildFidoAuthenticateIntent(source, optionsBytes, request.callingAppInfo.packageName, TYPE_SIGN, credentialIdString, hybridOnly = remote)
        fidoRequestPending = true
        startActivityForResult(fidoIntent, REQUEST_CODE_FIDO)
    }

    fun buildRequestOptions(
        baseOptions: PublicKeyCredentialRequestOptions, isBrowserRequest: Boolean, origin: String?, clientDataHash: ByteArray?
    ): Pair<ByteArray, String> = if (isBrowserRequest && origin != null) {
        BrowserPublicKeyCredentialRequestOptions.Builder().setPublicKeyCredentialRequestOptions(baseOptions).setOrigin(origin.toUri()).apply { clientDataHash?.let(::setClientDataHash) }.build()
            .serializeToBytes() to SOURCE_BROWSER
    } else {
        baseOptions.serializeToBytes() to SOURCE_APP
    }

    override fun onProviderCreateCredentialRequest(request: ProviderCreateCredentialRequest) {
        val remote = isRemoteEntry
        if (!remote && SyncedPasskeyProvider.create(this, request)) return
        val callingPackage = request.callingAppInfo.packageName
        val origin = request.callingAppInfo.origin
        val isBrowserRequest = origin.isHttpsUrl()
        val publicKeyRequest = request.callingRequest as CreatePublicKeyCredentialRequest

        Log.d(TAG, "Creating passkey for: $callingPackage, browser=$isBrowserRequest")

        val options = JSONObject(publicKeyRequest.requestJson).parsePublicKeyCredentialCreationOptions(publicKeyRequest.requestJson)


        val (optionsBytes, source) = buildCreationOptions(options, isBrowserRequest, origin, publicKeyRequest.clientDataHash)
        val fidoIntent = buildFidoAuthenticateIntent(source, optionsBytes, callingPackage, TYPE_REGISTER, hybridOnly = remote)
        fidoRequestPending = true
        startActivityForResult(fidoIntent, REQUEST_CODE_FIDO)
        Log.d(TAG, "Launched FIDO authenticator by PasskeyCreate")
    }

    fun buildCreationOptions(
        baseOptions: PublicKeyCredentialCreationOptions, isBrowserRequest: Boolean, origin: String?, clientDataHash: ByteArray?
    ): Pair<ByteArray, String> = if (isBrowserRequest && origin != null) {
        BrowserPublicKeyCredentialCreationOptions.Builder().setPublicKeyCredentialCreationOptions(baseOptions).setOrigin(origin.toUri()).apply { clientDataHash?.let(::setClientDataHash) }.build()
            .serializeToBytes() to SOURCE_BROWSER
    } else {
        baseOptions.serializeToBytes() to SOURCE_APP
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_CODE_PASSKEY_RECOVERY) {
            passkeyRecovery?.complete(resultCode == RESULT_OK)
            return
        }
        if (requestCode == REQUEST_CODE_PASSKEY_OWNER) { passkeyOwner?.complete(resultCode == RESULT_OK); return }

        if (requestCode != REQUEST_CODE_FIDO) return
        fidoRequestPending = false
        if (resultCode == RESULT_CANCELED) {
            // Back or Cancel in the authenticator (such as on the QR screen): the caller gets a cancellation, not an error.
            Log.w(TAG, "FIDO activity canceled")
            return finishWithException("Sign in canceled", { CreateCredentialCancellationException(it) }, { GetCredentialCancellationException(it) })
        }
        if (resultCode != RESULT_OK || data == null) {
            Log.w(TAG, "FIDO activity canceled or failed")
            return finishWithException("Sign in canceled")
        }

        runCatching {
            val credentialBytes = data.getByteArrayExtra(FIDO2_KEY_CREDENTIAL_EXTRA)
                ?: return@runCatching finishWithException("No credential data in FIDO result")

            val publicKeyCredential = PublicKeyCredential.deserializeFromBytes(credentialBytes)

            (publicKeyCredential.response as? AuthenticatorErrorResponse)?.let { error ->
                val domError = error.errorCode.toDomError()
                return@runCatching finishWithException(
                    error.errorMessage,
                    { CreatePublicKeyCredentialDomException(domError, it) },
                    { GetPublicKeyCredentialDomException(domError, it) },
                )
            }

            handleFidoSuccess(publicKeyCredential)
        }.onFailure { e ->
            finishWithException()
        }
    }

    private fun handleFidoSuccess(publicKeyCredential: PublicKeyCredential) = runCatching {
        when (val response = publicKeyCredential.response) {
            is AuthenticatorAttestationResponse -> {
                val responseJson = publicKeyCredential.toJson()
                finishWithSuccess(CreatePublicKeyCredentialResponse(responseJson))
            }
            is AuthenticatorAssertionResponse -> {
                val responseJson = publicKeyCredential.toJson()
                finishWithSuccess(GetCredentialResponse(androidx.credentials.PublicKeyCredential(responseJson)))
            }
            else -> {
                Log.e(TAG, "Unknown response type: ${response.javaClass.simpleName}")
                finishWithException()
            }
        }
    }.onFailure { e ->
        finishWithException()
    }
    internal suspend fun recoverSyncedPasskeys(account: Account, stableId: String): Boolean {
        if (passkeyRecovery != null) return false
        val result = CompletableDeferred<Boolean>()
        passkeyRecovery = result
        return try {
            startActivityForResult(Intent(this, GenericActivity::class.java)
                .putExtra(GenericActivity.EXTRA_ACCOUNT_NAME, account.name)
                .putExtra(GenericActivity.EXTRA_ACCOUNT_ID, stableId)
                .putExtra(GenericActivity.EXTRA_SECURITY_DOMAIN, "hw_protected")
                .putExtra(GenericActivity.EXTRA_OPERATION, 1)
                .putExtra(GenericActivity.EXTRA_SESSION_ID, java.util.UUID.randomUUID().toString())
                .putExtra(GenericActivity.EXTRA_OFFER_RESET, false), REQUEST_CODE_PASSKEY_RECOVERY)
            withTimeoutOrNull(120_000) { result.await() } == true
        } finally { passkeyRecovery = null }
    }
    internal suspend fun confirmSyncedPasskeyOwner(rp: String): Boolean {
        val keyguard = getSystemService(KeyguardManager::class.java)
        if (passkeyOwner != null || !keyguard.isDeviceSecure) return false
        val result = CompletableDeferred<Boolean>()
        passkeyOwner = result
        return try {
            @Suppress("DEPRECATION")
            val prompt = keyguard.createConfirmDeviceCredentialIntent(rp, getString(com.google.android.gms.R.string.passwords_unlock_description)) ?: return false
            startActivityForResult(prompt, REQUEST_CODE_PASSKEY_OWNER)
            withTimeoutOrNull(120_000) { result.await() } == true
        } finally { passkeyOwner = null }
    }
    internal suspend fun confirmAbandonSyncedPasskeyAttempt(): Boolean = suspendCancellableCoroutine { continuation ->
        val dialog = AlertDialog.Builder(this)
            .setTitle("Earlier passkey creation is unresolved")
            .setMessage("The previous attempt may have reached Google. Close that local attempt before creating another passkey? A passkey already stored by Google will be kept.")
            .setPositiveButton("Close earlier attempt") { _, _ -> if (continuation.isActive) continuation.resume(true) }
            .setNegativeButton(android.R.string.cancel) { _, _ -> if (continuation.isActive) continuation.resume(false) }
            .setOnCancelListener { if (continuation.isActive) continuation.resume(false) }.create()
        continuation.invokeOnCancellation { dialog.dismiss() }
        dialog.show()
    }
    override fun dispatchTouchEvent(event: MotionEvent): Boolean = if (rejectsPasswordTouch(event.flags)) false else super.dispatchTouchEvent(event)
    override fun onDestroy() { passkeyRecovery?.cancel(); passkeyRecovery = null; passkeyOwner?.cancel(); passkeyOwner = null; super.onDestroy() }
    companion object {
        private const val REQUEST_CODE_PASSKEY_RECOVERY = 1002
        private const val REQUEST_CODE_PASSKEY_OWNER = 1003
        private const val STATE_FIDO_REQUEST_PENDING = "fidoRequestPending"

        private fun ErrorCode.toDomError(): DomError = when (this) {
            ErrorCode.NOT_SUPPORTED_ERR -> NotSupportedError()
            ErrorCode.INVALID_STATE_ERR -> InvalidStateError()
            ErrorCode.SECURITY_ERR -> SecurityError()
            ErrorCode.NETWORK_ERR -> NetworkError()
            ErrorCode.ABORT_ERR -> AbortError()
            ErrorCode.TIMEOUT_ERR -> TimeoutError()
            ErrorCode.ENCODING_ERR -> EncodingError()
            ErrorCode.CONSTRAINT_ERR -> ConstraintError()
            ErrorCode.DATA_ERR -> DataError()
            ErrorCode.NOT_ALLOWED_ERR -> NotAllowedError()
            ErrorCode.UNKNOWN_ERR, ErrorCode.ATTESTATION_NOT_PRIVATE_ERR -> UnknownError()
        }
    }
}
