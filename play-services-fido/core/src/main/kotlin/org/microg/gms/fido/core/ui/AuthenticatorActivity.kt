/*
 * SPDX-FileCopyrightText: 2022 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.fido.core.ui

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build.VERSION.SDK_INT
import android.os.Bundle
import android.os.ResultReceiver
import android.util.Base64
import android.util.Log
import android.util.TypedValue
import android.view.View
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toDrawable
import androidx.fragment.app.commit
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.NavHostFragment
import com.google.android.gms.fido.Fido.*
import com.google.android.gms.fido.fido2.api.common.*
import com.google.android.gms.fido.fido2.api.common.AuthenticationExtensionsPrfOutputs
import com.google.android.gms.fido.fido2.api.common.ErrorCode.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import org.microg.gms.common.GmsService
import org.microg.gms.fido.core.*
import org.microg.gms.fido.core.hybrid.HybridAccountRequests
import org.microg.gms.fido.core.transport.Transport
import org.microg.gms.fido.core.transport.Transport.*
import org.microg.gms.fido.core.transport.TransportHandler
import org.microg.gms.fido.core.transport.TransportHandlerCallback
import org.microg.gms.fido.core.transport.bluetooth.BluetoothTransportHandler
import org.microg.gms.fido.core.transport.hybrid.HybridTransportHandler
import org.microg.gms.fido.core.transport.nfc.NfcTransportHandler
import org.microg.gms.fido.core.transport.screenlock.ScreenLockTransportHandler
import org.microg.gms.fido.core.transport.usb.UsbTransportHandler
import org.microg.gms.utils.getApplicationLabel
import org.microg.gms.utils.getFirstSignatureDigest
import org.microg.gms.utils.toBase64

const val TAG = "FidoUi"
const val ACTION_FIDO_AUTHENTICATE = "org.microg.gms.fido.AUTHENTICATE"

/**
 * How a request may start. Android's "another device" entry (microG's RemoteService) asks for
 * [AuthenticatorActivity.KEY_HYBRID_ONLY]: such a request never offers the account passkey or starts instant screen
 * lock, and offers only the cross-device QR flow.
 */
internal class RequestRoute(val hybridOnly: Boolean) {
    val offersAccountPasskeys: Boolean
        get() = !hybridOnly
    val allowsInstantTransport: Boolean
        get() = !hybridOnly

    fun offeredTransports(supported: Set<Transport>): Set<Transport> =
        if (hybridOnly) supported.intersect(setOf(HYBRID)) else supported

    fun startDestination(requiresPrivilege: Boolean, hybridDestination: Int, fallback: () -> Int?): Int? = when {
        requiresPrivilege -> null
        hybridOnly -> hybridDestination
        else -> fallback()
    }
}

class AuthenticatorActivity : AppCompatActivity(), TransportHandlerCallback {
    val options: RequestOptions?
        get() = when (intent.getStringExtra(KEY_SOURCE) to intent.getStringExtra(KEY_TYPE)) {
            SOURCE_BROWSER to TYPE_REGISTER ->
                BrowserPublicKeyCredentialCreationOptions.deserializeFromBytes(intent.getByteArrayExtra(KEY_OPTIONS))
            SOURCE_BROWSER to TYPE_SIGN ->
                BrowserPublicKeyCredentialRequestOptions.deserializeFromBytes(intent.getByteArrayExtra(KEY_OPTIONS))
            SOURCE_HYBRID to TYPE_REGISTER ->
                BrowserPublicKeyCredentialCreationOptions.deserializeFromBytes(intent.getByteArrayExtra(KEY_OPTIONS))
            SOURCE_HYBRID to TYPE_SIGN ->
                BrowserPublicKeyCredentialRequestOptions.deserializeFromBytes(intent.getByteArrayExtra(KEY_OPTIONS))
            SOURCE_APP to TYPE_REGISTER ->
                PublicKeyCredentialCreationOptions.deserializeFromBytes(intent.getByteArrayExtra(KEY_OPTIONS))
            SOURCE_APP to TYPE_SIGN ->
                PublicKeyCredentialRequestOptions.deserializeFromBytes(intent.getByteArrayExtra(KEY_OPTIONS))
            else -> null
        }
    val source: String?
        get() = intent.getStringExtra(KEY_SOURCE)
    private val route: RequestRoute
        get() = RequestRoute(intent.getBooleanExtra(KEY_HYBRID_ONLY, false))
    @Suppress("DEPRECATION")
    private val resultReceiver: ResultReceiver?
        get() = intent.getParcelableExtra(KEY_RESULT_RECEIVER)
    private var resultDelivered = false

    enum class AllowedInstantLevel {
        NONE, PRESELECT, INSTANT
    }

    private val service: GmsService
        get() = GmsService.byServiceId(intent.getIntExtra(KEY_SERVICE, GmsService.UNKNOWN.SERVICE_ID))
    private val database by lazy { Database(this) }
    private val transportHandlers by lazy {
        setOfNotNull(
            BluetoothTransportHandler(this, this),
            NfcTransportHandler(this, this),
            if (SDK_INT >= 21) HybridTransportHandler(this, this) else null,
            if (SDK_INT >= 21) UsbTransportHandler(this, this) else null,
            if (SDK_INT >= 23) ScreenLockTransportHandler(this, this) else null
        )
    }

    lateinit var callerPackage: String
    lateinit var callerSignature: String
    private lateinit var navHostFragment: NavHostFragment
    private var navGraphAttached = false
    private var navStartDestination: Int = 0
    private var preselectedCredentialId: String? = null
    private var preselectedTransport: Transport? = null
    private var accountChoiceOffered = false
    private var accountRequestPending = false

    private inline fun <reified T : TransportHandler> getTransportHandler(): T? =
        transportHandlers.filterIsInstance<T>().firstOrNull { it.isSupported }

    fun getTransportHandler(transport: Transport): TransportHandler? =
        transportHandlers.firstOrNull { it.transport == transport && it.isSupported }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        try {

            val callerPackage = (if (callingActivity?.packageName == packageName && intent.hasExtra(KEY_CALLER)) intent.getStringExtra(KEY_CALLER) else callingActivity?.packageName) ?: return finishWithError(UNKNOWN_ERR, "Unknown caller")
            if (source == SOURCE_HYBRID && callerPackage != packageName) {
                return finishWithError(UNKNOWN_ERR, "Hybrid source only available from internal intent")
            }
            if (!intent.extras?.keySet().orEmpty().containsAll(REQUIRED_EXTRAS)) {
                return finishWithError(UNKNOWN_ERR, "Extra missing from request")
            }
            if (SDK_INT < 24) {
                return finishWithError(NOT_SUPPORTED_ERR, "FIDO2 API is not supported on devices below N")
            }
            val options = options ?: return finishWithError(DATA_ERR, "The request options are not valid")
            if (source == SOURCE_HYBRID) HybridAccountRequests.verifyAuthenticator(this, options)
            this.callerPackage = callerPackage
            this.callerSignature = packageManager.getFirstSignatureDigest(callerPackage, "SHA-256")?.toBase64()
                ?: return finishWithError(UNKNOWN_ERR, "Could not determine signature of app")
            this.preselectedCredentialId = intent.getStringExtra(KEY_CREDENTIAL_ID)
            this.preselectedTransport = intent.getStringExtra(KEY_PRESELECTED_TRANSPORT)?.let {
                runCatching { Transport.valueOf(it) }.getOrNull()
            }

            Log.d(TAG, "FIDO request received")

            // By default, we allow instants. This extra may be used by app using fido-core library
            // To avoid instant.
            val allowInstant = AllowedInstantLevel.entries.getOrNull(
                intent.getIntExtra(KEY_ALLOW_INSTANT, AllowedInstantLevel.INSTANT.ordinal)
            ) ?: AllowedInstantLevel.INSTANT

            val requiresPrivilege =
                source == SOURCE_BROWSER && !database.isPrivileged(callerPackage, callerSignature)

            navGraphAttached = savedInstanceState?.getBoolean(STATE_NAV_GRAPH_ATTACHED, false) == true
            val restoredNavHost = if (savedInstanceState != null && navGraphAttached) {
                supportFragmentManager.findFragmentById(R.id.fragment_container) as? NavHostFragment
            } else {
                null
            }
            accountChoiceOffered = savedInstanceState?.getBoolean(STATE_ACCOUNT_CHOICE_OFFERED, false) == true
            accountRequestPending = savedInstanceState?.getBoolean(STATE_ACCOUNT_REQUEST_PENDING, false) == true
            navStartDestination = savedInstanceState?.getInt(STATE_NAV_START_DESTINATION, 0) ?: 0
            if (restoredNavHost != null) {
                navHostFragment = restoredNavHost
            }

            // Check if we can directly open screen lock handling
            if (restoredNavHost == null && !accountRequestPending && allowInstant == AllowedInstantLevel.INSTANT && !requiresPrivilege && route.allowsInstantTransport) {
                val instantTransport = transportHandlers.firstOrNull {
                    it.isSupported && it.shouldBeUsedInstantly(options, preselectedCredentialId)
                }
                if (instantTransport != null && instantTransport.transport in INSTANT_SUPPORTED_TRANSPORTS) {
                    window.setBackgroundDrawable(ColorDrawable(0))
                    window.statusBarColor = Color.TRANSPARENT
                    setTheme(org.microg.gms.base.core.R.style.Theme_Translucent)
                }
            }

            setTheme(androidx.appcompat.R.style.Theme_AppCompat_DayNight_NoActionBar)
            setContentView(R.layout.fido_authenticator_activity)

            if (restoredNavHost != null) {
                makeOpaque()
                runCatching { setAuthenticatorUiBackgroundOpaque() }
                if (runCatching { restoredNavHost.navController.graph }.isFailure) {
                    val navGraph = restoredNavHost.navController.navInflater.inflate(R.navigation.nav_fido_authenticator)
                    if (navStartDestination != 0) {
                        navGraph.setStartDestination(navStartDestination)
                    }
                    restoredNavHost.navController.setGraph(navGraph, null)
                }
            } else if (accountRequestPending) {
                makeOpaque()
                runCatching { setAuthenticatorUiBackgroundOpaque() }
            } else {
                lifecycleScope.launchWhenCreated {
                    handleRequest(options, allowInstant)
                }
            }
        } catch (e: RequestHandlingException) {
            finishWithError(e.errorCode, e.message ?: e.errorCode.name)
        } catch (e: Exception) {
            Log.w(TAG, "FIDO request failed")
            finishWithError(UNKNOWN_ERR, "FIDO request failed")
        }
    }

    @RequiresApi(24)
    suspend fun handleRequest(options: RequestOptions, allowInstantLevel: AllowedInstantLevel = AllowedInstantLevel.INSTANT) {
        try {
            val origin = getOrigin(this, options, callerPackage)
            val backend = (application as? AccountPasskeyBackendProvider)?.accountPasskeyBackend
            val delegatedPayment = source == SOURCE_BROWSER && backend?.delegatedBrowserRequest(this, options, callerPackage) == true
            if (source == SOURCE_HYBRID) HybridAccountRequests.verifyAuthenticator(this, options)
            else if (!delegatedPayment) options.checkIsValid(this, origin, callerPackage)
            val appName = getApplicationName(this, options, callerPackage)
            val callerName = packageManager.getApplicationLabel(callerPackage).toString()

            val requiresPrivilege =
                callerPackage != packageName && options is BrowserRequestOptions && !database.isPrivileged(callerPackage, callerSignature)

            Log.d(TAG, "FIDO caller validated")

            val route = route
            val offeredTransports = route.offeredTransports(transportHandlers.filter { it.isSupported }.map { it.transport }.toSet())
            if (route.hybridOnly && offeredTransports.isEmpty()) {
                finishWithError(NOT_SUPPORTED_ERR, "Cross-device passkeys are not supported on this device"); return
            }

            // The account backend independently verifies the browser's release signer and exact origin.
            // Its owner confirmation does not create a local remembered-browser fido.db record.
            if (route.offersAccountPasskeys && !accountChoiceOffered && backend != null &&
                backend.available(this, options, callerPackage, source.orEmpty())) {
                makeOpaque()
                val useAccountPasskey = chooseAccountPasskey()
                    ?: run { finishWithError(NOT_ALLOWED_ERR, "Passkey request cancelled"); return }
                accountChoiceOffered = true
                if (useAccountPasskey) {
                    accountRequestPending = true
                    startActivityForResult(backend.request(this, options, callerPackage, source.orEmpty()), REQUEST_ACCOUNT_PASSKEY)
                    return
                }
            }
            // Local transports have no PRF consumer. Never silently downgrade an advertised account PRF request.
            if (source == SOURCE_HYBRID && options.authenticationExtensions?.prfExtension != null) {
                finishWithError(NOT_SUPPORTED_ERR, "Account PRF passkey required"); return
            }
            // An SPC RP exception belongs exclusively to the account consumer, which rechecks stored opt-in.
            if (delegatedPayment) { finishWithError(NOT_ALLOWED_ERR, "No payment passkey selected"); return }

            val noLocalUserForSignInstantBlock = options.type == RequestOptionsType.SIGN && database.getKnownRegistrationInfo(options.rpId).isEmpty()

            // Check if we can directly open screen lock handling
            if (route.allowsInstantTransport && !requiresPrivilege && allowInstantLevel == AllowedInstantLevel.INSTANT && !noLocalUserForSignInstantBlock) {
                val instantTransport = transportHandlers.firstOrNull {
                    it.isSupported && it.shouldBeUsedInstantly(options, preselectedCredentialId)
                }
                if (instantTransport != null && instantTransport.transport in INSTANT_SUPPORTED_TRANSPORTS) {
                    startTransportHandling(instantTransport.transport, true, credentialIdString = preselectedCredentialId)
                    return
                }
            }

            makeOpaque()
            runCatching { setAuthenticatorUiBackgroundOpaque() }

            val arguments = AuthenticatorActivityFragmentData().apply {
                this.appName = appName
                this.isFirst = true
                this.privilegedCallerName = callerName.takeIf { options is BrowserRequestOptions }
                this.requiresPrivilege = requiresPrivilege
                this.supportedTransports = offeredTransports
                // To sign-in with screen-lock, there must be a local user.
                if (options.type == RequestOptionsType.SIGN && noLocalUserForSignInstantBlock) {
                    this.implementedTransports = this.implementedTransports.filter { it != SCREEN_LOCK }.toSet()
                }
            }.arguments
            // A browser that still needs privilege starts on the welcome screen; with a single offered transport,
            // its button then opens that transport (the QR screen for a hybrid-only request).
            val next = route.startDestination(requiresPrivilege, R.id.hybridFragment) {
                if (allowInstantLevel == AllowedInstantLevel.NONE) {
                    R.id.transportSelectionFragment
                } else {
                    val knownRegistrationTransports = mutableSetOf<Transport>()
                    val allowedTransports = mutableSetOf<Transport>()
                    if (options.type == RequestOptionsType.SIGN) {
                        if (preselectedCredentialId != null) {
                            val knownTransport = database.getKnownRegistrationTransport(options.rpId, preselectedCredentialId!!)
                            if (knownTransport != null && knownTransport in IMPLEMENTED_TRANSPORTS)
                                knownRegistrationTransports.add(knownTransport)
                        }
                        for (descriptor in options.signOptions.allowList.orEmpty()) {
                            val knownTransport = database.getKnownRegistrationTransport(options.rpId, descriptor.id.toBase64(Base64.URL_SAFE, Base64.NO_WRAP, Base64.NO_PADDING))
                            if (knownTransport != null && knownTransport in IMPLEMENTED_TRANSPORTS)
                                knownRegistrationTransports.add(knownTransport)
                            if (descriptor.transports.isNullOrEmpty()) {
                                allowedTransports.addAll(IMPLEMENTED_TRANSPORTS)
                            } else {
                                for (transport in descriptor.transports.orEmpty()) {
                                    val allowedTransport = when (transport) {
                                        com.google.android.gms.fido.common.Transport.BLUETOOTH_CLASSIC -> BLUETOOTH
                                        com.google.android.gms.fido.common.Transport.BLUETOOTH_LOW_ENERGY -> BLUETOOTH
                                        com.google.android.gms.fido.common.Transport.NFC -> NFC
                                        com.google.android.gms.fido.common.Transport.USB -> USB
                                        com.google.android.gms.fido.common.Transport.INTERNAL -> SCREEN_LOCK
                                        com.google.android.gms.fido.common.Transport.HYBRID -> HYBRID
                                        else -> null
                                    }
                                    if (allowedTransport != null && allowedTransport in IMPLEMENTED_TRANSPORTS)
                                        allowedTransports.add(allowedTransport)
                                }
                            }
                        }
                    }
                    // We do not control if preselectedTransport is in allowedTransports, or if
                    // allowedTransports is empty, as allowedTransports is a *hint*.
                    // This is particularly useful if the application sends a credential with
                    // transport=internal, but we login with another device (via hybrid connection)
                    val preselectedTransport = preselectedTransport
                        ?: knownRegistrationTransports.singleOrNull() ?: allowedTransports.singleOrNull()
                    if (database.wasUsed()) {
                        when (preselectedTransport) {
                            USB -> R.id.usbFragment
                            NFC -> R.id.nfcFragment
                            HYBRID -> R.id.hybridFragment
                            SCREEN_LOCK -> R.id.signInSelectionFragment
                            else -> R.id.transportSelectionFragment
                        }
                    } else {
                        null
                    }
                }
            }
            navStartDestination = next ?: 0
            navHostFragment = NavHostFragment()
            supportFragmentManager.commit {
                replace(R.id.fragment_container, navHostFragment)
                runOnCommit {
                    val navGraph = navHostFragment.navController.navInflater.inflate(R.navigation.nav_fido_authenticator)
                    if (next != null) {
                        navGraph.setStartDestination(next)
                    }
                    Log.d(TAG, "FIDO transport selection ready")
                    navHostFragment.navController.setGraph(navGraph, arguments)
                    navGraphAttached = true
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: RequestHandlingException) {
            finishWithError(e.errorCode, e.message ?: e.errorCode.name)
        } catch (e: Exception) {
            Log.w(TAG, "FIDO request failed")
            finishWithError(UNKNOWN_ERR, "FIDO request failed")
        }
    }

    fun finishWithError(errorCode: ErrorCode, errorMessage: String) {
        Log.d(TAG, "Finish with error code: $errorCode")
        finishWithCredential(
            PublicKeyCredential.Builder().setResponse(AuthenticatorErrorResponse(errorCode, errorMessage)).build()
        )
    }

    fun finishWithSuccessResponse(
        response: AuthenticatorResponse,
        transport: Transport,
        user: PublicKeyCredentialUserEntity? = null,
        extensionOutputs: ClientExtensionOutputs? = null,
    ) {
        Log.d(TAG, "Finish with success response")

        val shouldPersistRegistration = transport != HYBRID
        if (options is BrowserRequestOptions) {
            database.insertPrivileged(callerPackage, callerSignature)
        }

        val rpId = options?.rpId
        val rawId = when (response) {
            is AuthenticatorAttestationResponse -> response.keyHandle
            is AuthenticatorAssertionResponse -> response.keyHandle
            else -> null
        }
        val id = rawId?.toBase64(Base64.URL_SAFE, Base64.NO_WRAP, Base64.NO_PADDING)

        if (shouldPersistRegistration && rpId != null && id != null) {
            database.insertKnownRegistration(rpId, id, transport, user?.toJson())
        }

        val resolvedExtensions = when (response) {
            is AuthenticatorAttestationResponse -> {
                val base = extensionOutputs ?: ClientExtensionOutputs(credPropsRk = true)
                if (base.credPropsRk == null) base.copy(credPropsRk = true) else base
            }
            else -> extensionOutputs
        }
        val credPropsOutput = if (response is AuthenticatorAttestationResponse) {
            AuthenticationExtensionsCredPropsOutputs(resolvedExtensions?.credPropsRk ?: true)
        } else {
            null
        }
        val prfOutput = resolvedExtensions?.prf
        val clientExtResults = if (credPropsOutput != null || prfOutput != null) {
            AuthenticationExtensionsClientOutputs(
                null,
                null,
                credPropsOutput,
                prfOutput,
                null
            )
        } else {
            null
        }
        val attachment = if (transport == SCREEN_LOCK) "platform" else "cross-platform"
        val resolvedRawId = rawId ?: ByteArray(0).also { Log.w(TAG, "rawId was null") }
        val resolvedId = id ?: "".also { Log.w(TAG, "id was null") }
        val jsonString = runCatching {
            WebAuthnJson.encode(
                id = resolvedId,
                rawId = resolvedRawId,
                response = response,
                authenticatorAttachment = attachment,
                extensions = resolvedExtensions,
            )
        }.onFailure { Log.w(TAG, "Failed to serialize PublicKeyCredential JSON", it) }.getOrNull()

        val pkc = PublicKeyCredential.Builder()
            .setResponse(response)
            .setRawId(resolvedRawId)
            .setId(resolvedId)
            .setAuthenticatorAttachment(attachment)
            .setAuthenticationExtensionsClientOutputs(clientExtResults)
            .setJsonString(jsonString)
            .build()

        finishWithCredential(pkc, user)
    }

    private fun finishWithCredential(publicKeyCredential: PublicKeyCredential, user: PublicKeyCredentialUserEntity? = null) {
        if (source == SOURCE_HYBRID && runCatching { HybridAccountRequests.verifyAuthenticator(this, options ?: error("Missing options")) }.isFailure) {
            finishWithError(NOT_ALLOWED_ERR, "Hybrid session expired"); return
        }
        val credentialBytes = publicKeyCredential.serializeToBytes()
        val intent = Intent()
        intent.putExtra(FIDO2_KEY_CREDENTIAL_EXTRA, credentialBytes)
        if (source == SOURCE_HYBRID && user != null) {
            intent.putExtra(KEY_USER_JSON, user.toJson())
        }
        val response: AuthenticatorResponse = publicKeyCredential.response
        if (response is AuthenticatorErrorResponse) {
            intent.putExtra(FIDO2_KEY_ERROR_EXTRA, response.serializeToBytes())
        } else {
            intent.putExtra(FIDO2_KEY_RESPONSE_EXTRA, response.serializeToBytes())
        }
        resultDelivered = true
        resultReceiver?.send(RESULT_OK, Bundle().apply {
            putByteArray(FIDO2_KEY_CREDENTIAL_EXTRA, credentialBytes)
        })
        setResult(RESULT_OK, intent)
        finish()
    }

    private suspend fun chooseAccountPasskey(): Boolean? = suspendCancellableCoroutine { continuation ->
        val dialog = AlertDialog.Builder(this).setTitle(R.string.fido_account_passkey_title)
            .setPositiveButton(R.string.fido_account_passkey_use) { _, _ -> if (continuation.isActive) continuation.resume(true) }
            .setNegativeButton(R.string.fido_account_passkey_other) { _, _ -> if (continuation.isActive) continuation.resume(false) }
            .setOnCancelListener { if (continuation.isActive) continuation.resume(null) }.create()
        continuation.invokeOnCancellation { dialog.dismiss() }
        dialog.show()
    }

    @Deprecated("Legacy FIDO activity result ABI")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_ACCOUNT_PASSKEY) return
        if (!accountRequestPending) { finishWithError(NOT_ALLOWED_ERR, "Passkey request expired"); return }
        accountRequestPending = false
        val credential = if (resultCode == RESULT_OK) runCatching {
            PublicKeyCredential.deserializeFromBytes(data?.getByteArrayExtra(FIDO2_KEY_CREDENTIAL_EXTRA))
        }.getOrNull() else null
        if (credential == null) finishWithError(NOT_ALLOWED_ERR, "Passkey request cancelled")
        // Account results must bypass local transport bookkeeping and its unpartitioned fido.db.
        else finishWithCredential(credential)
    }

    fun shouldStartTransportInstantly(transport: Transport): Boolean {
        return getTransportHandler(transport)?.shouldBeUsedInstantly(options ?: return false) == true
    }

    fun isScreenLockSigner(): Boolean {
        return shouldStartTransportInstantly(SCREEN_LOCK)
    }

    private fun makeOpaque() {
        if (SDK_INT >= 30) {
            setTranslucent(false)
        } else {
            try {
                // Internal framework method present in SDK < 30
                val method = Activity::class.java.getDeclaredMethod("convertFromTranslucent")
                method.isAccessible = true
                method.invoke(this)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to make opaque", e)
            }
        }
    }

    @RequiresApi(21)
    private fun setAuthenticatorUiBackgroundOpaque() {
        // FIXME: When we migrate to bottom sheet, revisit all the theming matters
        val value = TypedValue()
        val backgroundColor = if (theme.resolveAttribute(android.R.attr.colorBackground, value, true)) {
            if (value.resourceId != 0) ContextCompat.getColor(this, value.resourceId) else value.data
        } else {
            Color.WHITE
        }
        window.setBackgroundDrawable(backgroundColor.toDrawable())
        window.statusBarColor = backgroundColor
        window.navigationBarColor = backgroundColor
        findViewById<View>(R.id.fragment_container)?.setBackgroundColor(backgroundColor)
    }

    @RequiresApi(24)
    fun startTransportHandling(transport: Transport, instant: Boolean = false, pinRequested: Boolean = false, authenticatorPin: String? = null, credentialIdString: String? = null): Job = lifecycleScope.launchWhenResumed {
        val options = options ?: return@launchWhenResumed
        try {
            val result = getTransportHandler(transport)!!
                .start(options, callerPackage, pinRequested, authenticatorPin, credentialIdString)
            finishWithSuccessResponse(result.response, transport, result.user, result.clientExtensionOutputs)
        } catch (e: SecurityException) {
            Log.w(TAG, "FIDO transport rejected")
            if (instant) {
                handleRequest(options, AllowedInstantLevel.PRESELECT)
            } else {
                finishWithError(SECURITY_ERR, e.message ?: e.javaClass.simpleName)
            }
        } catch (e: CancellationException) {
            Log.w(TAG, "FIDO transport cancelled")
            // Ignoring cancellation here
        } catch (e: RequestHandlingException) {
            Log.w(TAG, "FIDO transport refused")
            finishWithError(e.errorCode, e.message ?: e.errorCode.name)
        } catch (e: MissingPinException) {
            // Redirect the user to ask for a PIN code
            navHostFragment.navController.navigate(R.id.openPinFragment)
        } catch (e: WrongPinException) {
            // Redirect the user, and inform them that the pin was wrong
            Toast.makeText(baseContext, R.string.fido_wrong_pin, Toast.LENGTH_LONG).show()
            navHostFragment.navController.navigate(R.id.openPinFragment)
        } catch (e: Exception) {
            Log.w(TAG, "FIDO transport failed")
            finishWithError(UNKNOWN_ERR, "FIDO transport failed")
        }
    }

    override fun onStatusChanged(transport: Transport, status: String, extras: Bundle?) {
        Log.d(TAG, "FIDO transport status changed")
        try {
            for (callback in navHostFragment.childFragmentManager.fragments.filterIsInstance<TransportHandlerCallback>()) {
                try {
                    callback.onStatusChanged(transport, status, extras)
                } catch (e: Exception) {
                    // Ignoring
                }
            }
        } catch (e: Exception) {
            // Ignoring
        }
    }

    override fun onBackPressed() {
        try {
            if (navHostFragment.navController.popBackStack()) return
        } catch (e: Exception) {
            // Ignore
        }
        super.onBackPressed()
    }

    override fun onSupportNavigateUp(): Boolean {
        try {
            if (navHostFragment.navController.navigateUp()) return true
        } catch (e: Exception) {
            // Ignore
        }
        return super.onSupportNavigateUp()
    }

    override fun finish() {
        if (!resultDelivered) {
            resultDelivered = true
            resultReceiver?.send(RESULT_CANCELED, null)
        }
        super.finish()
    }

    override fun onDestroy() {
        if (isFinishing && !resultDelivered) {
            resultDelivered = true
            resultReceiver?.send(RESULT_CANCELED, null)
        }
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_ACCOUNT_CHOICE_OFFERED, accountChoiceOffered)
        outState.putBoolean(STATE_ACCOUNT_REQUEST_PENDING, accountRequestPending)
        outState.putBoolean(STATE_NAV_GRAPH_ATTACHED, navGraphAttached)
        outState.putInt(STATE_NAV_START_DESTINATION, navStartDestination)
    }

    companion object {
        private const val REQUEST_ACCOUNT_PASSKEY = 6801
        private const val STATE_ACCOUNT_CHOICE_OFFERED = "accountChoiceOffered"
        private const val STATE_ACCOUNT_REQUEST_PENDING = "accountRequestPending"
        private const val STATE_NAV_GRAPH_ATTACHED = "navGraphAttached"
        private const val STATE_NAV_START_DESTINATION = "navStartDestination"
        const val KEY_SERVICE = "service"
        const val KEY_SOURCE = "source"
        const val KEY_TYPE = "type"
        const val KEY_ALLOW_INSTANT = "allowInstant"
        const val KEY_OPTIONS = "options"
        const val KEY_USER_JSON = "userInfo"
        const val KEY_CREDENTIAL_ID = "credential"
        const val KEY_PRESELECTED_TRANSPORT = "transport"
        /** Boolean: offer only the cross-device QR flow, as for Android's "another device" entry. */
        const val KEY_HYBRID_ONLY = "hybridOnly"
        /** Optional [ResultReceiver] forwarded from [RequestOptions.getResultReceiver] for WebView callers. */
        const val KEY_RESULT_RECEIVER = "resultReceiver"
        val REQUIRED_EXTRAS = setOf(KEY_SOURCE, KEY_TYPE, KEY_OPTIONS)

        const val SOURCE_BROWSER = "browser"
        const val SOURCE_HYBRID = "hybrid"
        const val SOURCE_APP = "app"

        const val TYPE_REGISTER = "register"
        const val TYPE_SIGN = "sign"

        const val KEY_CALLER = "caller"

        val IMPLEMENTED_TRANSPORTS = setOf(USB, SCREEN_LOCK, NFC, HYBRID)
        val INSTANT_SUPPORTED_TRANSPORTS = setOf(SCREEN_LOCK)
    }
}
