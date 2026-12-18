/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.auth.credentials.provider

import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.SigningInfo
import android.credentials.CredentialOption as FrameworkCredentialOption
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.ResultReceiver
import android.service.credentials.CallingAppInfo as FrameworkCallingAppInfo
import android.service.credentials.CredentialProviderService
import android.service.credentials.GetCredentialRequest as FrameworkGetCredentialRequest
import androidx.credentials.GetPublicKeyCredentialOption
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.google.android.gms.common.api.Status
import com.google.android.gms.fido.Fido.FIDO2_KEY_CREDENTIAL_EXTRA
import com.google.android.gms.fido.fido2.api.common.AuthenticationExtensionsPrfOutputs
import com.google.android.gms.fido.fido2.api.common.AuthenticatorAssertionResponse
import com.google.android.gms.fido.fido2.api.common.AuthenticatorErrorResponse
import com.google.android.gms.fido.fido2.api.common.BrowserPublicKeyCredentialCreationOptions
import com.google.android.gms.fido.fido2.api.common.BrowserPublicKeyCredentialRequestOptions
import com.google.android.gms.fido.fido2.api.common.ErrorCode
import com.google.android.gms.fido.fido2.api.common.PublicKeyCredential
import com.google.android.gms.fido.fido2.api.common.PublicKeyCredentialCreationOptions
import com.google.android.gms.fido.fido2.api.common.PublicKeyCredentialParameters
import com.google.android.gms.fido.fido2.api.common.PublicKeyCredentialRequestOptions
import com.google.android.gms.fido.fido2.api.common.PublicKeyCredentialRpEntity
import com.google.android.gms.fido.fido2.api.common.PublicKeyCredentialUserEntity
import com.google.android.gms.fido.fido2.internal.privileged.IFido2PrivilegedCallbacks
import com.google.android.gms.fido.fido2.internal.regular.IFido2AppCallbacks
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.fido.core.ClientExtensionOutputs
import org.microg.gms.fido.core.WebAuthnJson
import org.microg.gms.fido.core.hybrid.HybridClientExtensions
import org.microg.gms.fido.core.privileged.Fido2PrivilegedServiceImpl
import org.microg.gms.fido.core.regular.Fido2AppServiceImpl
import org.microg.gms.fido.core.ui.AuthenticatorActivity
import org.microg.gms.fido.core.ui.AuthenticatorActivity.Companion.KEY_HYBRID_ONLY
import org.microg.gms.fido.core.ui.AuthenticatorActivity.Companion.KEY_OPTIONS
import org.microg.gms.fido.core.ui.AuthenticatorActivity.Companion.KEY_RESULT_RECEIVER
import org.microg.gms.fido.core.ui.AuthenticatorActivity.Companion.KEY_SOURCE
import org.microg.gms.fido.core.ui.AuthenticatorActivity.Companion.KEY_TYPE
import org.microg.gms.fido.core.ui.AuthenticatorActivity.Companion.SOURCE_BROWSER
import org.microg.gms.fido.core.ui.AuthenticatorActivity.Companion.TYPE_SIGN
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Verifies exact wire compatibility with Chromium's `Fido2Api.java` / `Fido2ApiCall.java`,
 * GMS 26.45.31 SafeParcel field IDs, `IFido2PrivilegedService` transaction 5
 * (`getBrowserHybridClientSignPendingIntent`), and Android CredMan `PublicKeyProxyActivity`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class FidoHybridWireParityTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    private val appleRequestJson = """{
        "challenge":"AAECAwQFBgcICQoLDA0ODw",
        "rpId":"apple.com",
        "allowCredentials":[],
        "userVerification":"preferred",
        "extensions":{
            "largeBlob":{"read":true},
            "prf":{"eval":{"first":"c2FsdC0x"}}
        }
    }""".trimIndent()

    @Before fun warmUpAppCompat() {
        runCatching { Robolectric.buildActivity(PublicKeyProxyActivity::class.java).create() }
    }

    // Mirrors Chromium Fido2Api.writeHeader / writeLength / readHeader SafeParcel wire format.
    private fun writeHeader(tag: Int, parcel: Parcel): Int {
        parcel.writeInt((0xffff shl 16) or tag)
        val pos = parcel.dataPosition()
        parcel.writeInt(0)
        return pos
    }

    private fun writeLength(pos: Int, parcel: Parcel) {
        val total = parcel.dataPosition()
        parcel.setDataPosition(pos)
        parcel.writeInt(total - pos - 4)
        parcel.setDataPosition(total)
    }

    private fun readHeader(parcel: Parcel): Pair<Int, Int> {
        val a = parcel.readInt()
        val tag = a and 0xffff
        var length = (a ushr 16) and 0xffff
        if (length == 0xffff) length = parcel.readInt()
        return tag to length
    }

    @Test fun chromeSafeParcelRequestOptionsField11AndResultReceiverRoundTripAndStripBinderOnSerialize() {
        val parcel = Parcel.obtain()
        try {
            val outer = writeHeader(20293, parcel)
            // 2: challenge
            var f = writeHeader(2, parcel); parcel.writeByteArray(byteArrayOf(1, 2, 3, 4)); writeLength(f, parcel)
            // 4: rpId
            f = writeHeader(4, parcel); parcel.writeString("apple.com"); writeLength(f, parcel)
            // 8: userVerification
            f = writeHeader(8, parcel); parcel.writeString("preferred"); writeLength(f, parcel)
            // 11: requestJson (Chrome Fido2Api.appendGetAssertionOptionsToParcel field 11)
            f = writeHeader(11, parcel); parcel.writeString(appleRequestJson); writeLength(f, parcel)
            // 12: resultReceiver (field 12 — holds an IBinder)
            f = writeHeader(12, parcel); ResultReceiver(null).writeToParcel(parcel, 0); writeLength(f, parcel)
            writeLength(outer, parcel)

            parcel.setDataPosition(0)
            val decoded = PublicKeyCredentialRequestOptions.CREATOR.createFromParcel(parcel)
            assertEquals("apple.com", decoded.rpId)
            assertEquals(appleRequestJson, decoded.requestJson)
            assertNotNull(decoded.resultReceiver)

            // Serializing to bytes for an Intent extra must strip ResultReceiver (no Binder marshall crash)
            // while preserving requestJson!
            val browserOptions = BrowserPublicKeyCredentialRequestOptions.Builder()
                .setPublicKeyCredentialRequestOptions(decoded)
                .setOrigin(Uri.parse("https://appleid.apple.com"))
                .build()
            val roundTripped = BrowserPublicKeyCredentialRequestOptions.deserializeFromBytes(browserOptions.serializeToBytes())
            assertEquals(appleRequestJson, roundTripped.requestJson)
            assertNull(roundTripped.publicKeyCredentialRequestOptions.resultReceiver)
        } finally {
            parcel.recycle()
        }
    }

    @Test fun chromeSafeParcelCreationOptionsField13AndBrowserOptionsField5RoundTrip() {
        val createJson = """{"rp":{"id":"example.com","name":"Example"},"user":{"id":"AQID","name":"a","displayName":"A"},"challenge":"BAUG","pubKeyCredParams":[{"type":"public-key","alg":-7}],"extensions":{"largeBlob":{"support":"preferred"}}}"""
        val creation = PublicKeyCredentialCreationOptions.Builder()
            .setRp(PublicKeyCredentialRpEntity("example.com", "Example", null))
            .setUser(PublicKeyCredentialUserEntity(byteArrayOf(1, 2, 3), "a", null, "A"))
            .setChallenge(byteArrayOf(4, 5, 6))
            .setParameters(listOf(PublicKeyCredentialParameters("public-key", -7)))
            .setRequestJson(createJson)
            .setResultReceiver(ResultReceiver(null))
            .setAttestationFormats(listOf("none"))
            .build()
        val browserCreation = BrowserPublicKeyCredentialCreationOptions.Builder()
            .setPublicKeyCredentialCreationOptions(creation)
            .setOrigin(Uri.parse("https://example.com"))
            .build()

        val bytes = browserCreation.serializeToBytes()
        val decoded = BrowserPublicKeyCredentialCreationOptions.deserializeFromBytes(bytes)
        assertEquals(createJson, decoded.requestJson)
        assertEquals(listOf("none"), decoded.publicKeyCredentialCreationOptions.attestationFormats)
        assertNull(decoded.publicKeyCredentialCreationOptions.resultReceiver)
    }

    @Test fun publicKeyCredentialField9CarriesWebAuthnJsonForChromeFido2Api() {
        val credId = byteArrayOf(1, 2, 3, 4)
        val clientData = """{"type":"webauthn.get","challenge":"AAECAwQFBgcICQoLDA0ODw","origin":"https://appleid.apple.com"}""".toByteArray()
        val authData = ByteArray(37) { 0x11 }
        val sig = byteArrayOf(0x30, 0x06, 0x02, 0x01, 0x01, 0x02, 0x01, 0x02)
        val assertion = AuthenticatorAssertionResponse(credId, clientData, authData, sig, byteArrayOf(7, 8))
        val appleBlob = """{"com.apple.gs.passkey.mid":"m1"}""".toByteArray()
        val prfFirst = ByteArray(32) { 0x77 }
        val extOutputs = ClientExtensionOutputs(
            prf = AuthenticationExtensionsPrfOutputs(false, prfFirst, null),
            largeBlobRead = appleBlob,
        )
        val jsonStr = WebAuthnJson.encode(
            id = credId.encodeBase64Url(),
            rawId = credId,
            response = assertion,
            authenticatorAttachment = "cross-platform",
            extensions = extOutputs,
        )
        val pkc = PublicKeyCredential.Builder()
            .setId(credId.encodeBase64Url())
            .setRawId(credId)
            .setResponse(assertion)
            .setAuthenticatorAttachment("cross-platform")
            .setJsonString(jsonStr)
            .build()

        val bytes = pkc.serializeToBytes()
        val parcel = Parcel.obtain()
        try {
            parcel.unmarshall(bytes, 0, bytes.size)
            parcel.setDataPosition(0)
            val (magic, totalLen) = readHeader(parcel)
            assertEquals(20293, magic)
            val end = parcel.dataPosition() + totalLen
            var sawSignResponse = false
            var sawJsonField9: String? = null
            while (parcel.dataPosition() < end) {
                val (tag, len) = readHeader(parcel)
                val next = parcel.dataPosition() + len
                when (tag) {
                    5 -> sawSignResponse = true
                    9 -> sawJsonField9 = parcel.readString()
                }
                parcel.setDataPosition(next)
            }
            assertTrue("Field 5 (signResponse) must be present for Chrome Fido2Api", sawSignResponse)
            assertNotNull("Field 9 (jsonString) must be present for Chrome Fido2Api", sawJsonField9)
            val parsed = JSONObject(sawJsonField9!!)
            assertArrayEquals(
                appleBlob,
                parsed.getJSONObject("clientExtensionResults").getJSONObject("largeBlob").getString("blob").decodeBase64Url(),
            )
            assertArrayEquals(
                prfFirst,
                parsed.getJSONObject("clientExtensionResults").getJSONObject("prf").getJSONObject("results").getString("first").decodeBase64Url(),
            )
        } finally {
            parcel.recycle()
        }
    }

    @Test fun fido2PrivilegedTransaction5RoutesBrowserHybridSignWithHybridOnlyAndRequestJson() {
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.STARTED }
            override val lifecycle: Lifecycle get() = registry
        }
        val service = Fido2PrivilegedServiceImpl(context, owner.lifecycle, context.packageName, Binder.getCallingUid())

        val reqOptions = PublicKeyCredentialRequestOptions.Builder()
            .setChallenge(byteArrayOf(1, 2, 3))
            .setRpId("apple.com")
            .setRequestJson(appleRequestJson)
            .build()
        val browserOptions = BrowserPublicKeyCredentialRequestOptions.Builder()
            .setPublicKeyCredentialRequestOptions(reqOptions)
            .setOrigin(Uri.parse("https://appleid.apple.com"))
            .build()

        var receivedStatus: Status? = null
        var receivedPendingIntent: PendingIntent? = null
        val cb = object : IFido2PrivilegedCallbacks.Stub() {
            override fun onPendingIntent(status: Status, pendingIntent: PendingIntent?) {
                receivedStatus = status
                receivedPendingIntent = pendingIntent
            }
        }

        // Exact Binder call Chrome makes: TRANSACTION_HYBRID_SIGN = FIRST_CALL_TRANSACTION + 4 (5).
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken("com.google.android.gms.fido.fido2.internal.privileged.IFido2PrivilegedService")
            data.writeStrongBinder(cb.asBinder())
            data.writeInt(1)
            browserOptions.writeToParcel(data, 0)
            data.setDataPosition(0)
            assertTrue(service.onTransact(IBinder.FIRST_CALL_TRANSACTION + 4, data, reply, 0))
            reply.setDataPosition(0)
            reply.readException()
        } finally {
            data.recycle()
            reply.recycle()
        }

        assertEquals(Status.SUCCESS, receivedStatus)
        val launched = shadowOf(requireNotNull(receivedPendingIntent)).savedIntent
        assertEquals(SOURCE_BROWSER, launched.getStringExtra(KEY_SOURCE))
        assertEquals(TYPE_SIGN, launched.getStringExtra(KEY_TYPE))
        assertTrue(launched.getBooleanExtra(KEY_HYBRID_ONLY, false))
        val forwarded = BrowserPublicKeyCredentialRequestOptions.deserializeFromBytes(launched.getByteArrayExtra(KEY_OPTIONS))
        assertEquals(appleRequestJson, forwarded.requestJson)
    }

    @Test fun credManProxyPreservesRequestJsonAndReturnsJsonStringWithLargeBlobAndPrf() {
        val option = GetPublicKeyCredentialOption(appleRequestJson)
        val fwOption = FrameworkCredentialOption.Builder(option.type, option.requestData, option.candidateQueryData)
            .setIsSystemProviderRequired(option.isSystemProviderRequired).build()
        val intent = Intent(RemoteService.ACTION_REMOTE_ENTRY)
            .setClass(context, PublicKeyProxyActivity::class.java)
            .putExtra(
                CredentialProviderService.EXTRA_GET_CREDENTIAL_REQUEST,
                FrameworkGetCredentialRequest(
                    FrameworkCallingAppInfo("com.android.chrome", SigningInfo(), "https://appleid.apple.com"),
                    listOf(fwOption),
                )
            )
        val controller = Robolectric.buildActivity(PublicKeyProxyActivity::class.java, intent).create()
        val fidoIntent = requireNotNull(shadowOf(controller.get()).nextStartedActivityForResult?.intent)
        val forwarded = BrowserPublicKeyCredentialRequestOptions.deserializeFromBytes(fidoIntent.getByteArrayExtra(KEY_OPTIONS))
        assertEquals(appleRequestJson, forwarded.requestJson)
        // Also verify JsonExtensions parsed PRF with single WebAuthn domain hash.
        val prfEntries = forwarded.authenticationExtensions?.prfExtension?.entries
        assertNotNull(prfEntries)
        assertArrayEquals(HybridClientExtensions.hashPrfInput("salt-1".toByteArray()), prfEntries!![1])

        // Deliver a PublicKeyCredential carrying jsonString with largeBlob + prf back to PublicKeyProxyActivity.
        val credId = byteArrayOf(5, 6, 7, 8)
        val appleBlob = """{"com.apple.gs.passkey.sharingkey":"xyz"}""".toByteArray()
        val prfFirst = ByteArray(32) { 0x33 }
        val assertion = AuthenticatorAssertionResponse(credId, "{}".toByteArray(), ByteArray(37) { 1 }, byteArrayOf(1, 2), null)
        val jsonStr = WebAuthnJson.encode(
            id = credId.encodeBase64Url(),
            rawId = credId,
            response = assertion,
            authenticatorAttachment = "cross-platform",
            extensions = ClientExtensionOutputs(
                prf = AuthenticationExtensionsPrfOutputs(false, prfFirst, null),
                largeBlobRead = appleBlob,
            ),
        )
        val pkc = PublicKeyCredential.Builder()
            .setId(credId.encodeBase64Url())
            .setRawId(credId)
            .setResponse(assertion)
            .setAuthenticatorAttachment("cross-platform")
            .setJsonString(jsonStr)
            .build()
        val resultData = Intent().putExtra(FIDO2_KEY_CREDENTIAL_EXTRA, pkc.serializeToBytes())
        shadowOf(controller.get()).receiveResult(fidoIntent, Activity.RESULT_OK, resultData)

        assertTrue(controller.get().isFinishing)
        val credResponse = shadowOf(controller.get()).resultIntent
            .getParcelableExtra(CredentialProviderService.EXTRA_GET_CREDENTIAL_RESPONSE, android.credentials.GetCredentialResponse::class.java)
        assertNotNull(credResponse)
        val returnedJson = JSONObject(credResponse!!.credential.data.getString("androidx.credentials.BUNDLE_KEY_AUTHENTICATION_RESPONSE_JSON")!!)
        assertArrayEquals(
            appleBlob,
            returnedJson.getJSONObject("clientExtensionResults").getJSONObject("largeBlob").getString("blob").decodeBase64Url(),
        )
        assertArrayEquals(
            prfFirst,
            returnedJson.getJSONObject("clientExtensionResults").getJSONObject("prf").getJSONObject("results").getString("first").decodeBase64Url(),
        )
    }

    @Test fun credManProxyPreservesFidoDomErrorCodesInsteadOfCollapsingToUnknown() {
        val option = GetPublicKeyCredentialOption(appleRequestJson)
        val fwOption = FrameworkCredentialOption.Builder(option.type, option.requestData, option.candidateQueryData)
            .setIsSystemProviderRequired(option.isSystemProviderRequired).build()
        val intent = Intent(RemoteService.ACTION_REMOTE_ENTRY)
            .setClass(context, PublicKeyProxyActivity::class.java)
            .putExtra(
                CredentialProviderService.EXTRA_GET_CREDENTIAL_REQUEST,
                FrameworkGetCredentialRequest(
                    FrameworkCallingAppInfo("com.android.chrome", SigningInfo(), "https://appleid.apple.com"),
                    listOf(fwOption),
                )
            )
        val controller = Robolectric.buildActivity(PublicKeyProxyActivity::class.java, intent).create()
        val fidoIntent = requireNotNull(shadowOf(controller.get()).nextStartedActivityForResult?.intent)

        val errPkc = PublicKeyCredential.Builder()
            .setResponse(AuthenticatorErrorResponse(ErrorCode.NOT_ALLOWED_ERR, "No passkey on device"))
            .build()
        val resultData = Intent().putExtra(FIDO2_KEY_CREDENTIAL_EXTRA, errPkc.serializeToBytes())
        shadowOf(controller.get()).receiveResult(fidoIntent, Activity.RESULT_OK, resultData)

        assertTrue(controller.get().isFinishing)
        val getError = shadowOf(controller.get()).resultIntent
            .getSerializableExtra(CredentialProviderService.EXTRA_GET_CREDENTIAL_EXCEPTION, android.credentials.GetCredentialException::class.java)
        assertNotNull(getError)
        assertEquals(
            "androidx.credentials.TYPE_GET_PUBLIC_KEY_CREDENTIAL_DOM_EXCEPTION/androidx.credentials.TYPE_NOT_ALLOWED_ERROR",
            getError!!.type,
        )
    }

    @Test fun fidoServicesForwardResultReceiverExtraAndStripFromSerializedOptions() {
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.STARTED }
            override val lifecycle: Lifecycle get() = registry
        }
        val receiver = ResultReceiver(null)

        val privService = Fido2PrivilegedServiceImpl(context, owner.lifecycle, context.packageName, Binder.getCallingUid())
        var browserGetPi: PendingIntent? = null
        var browserCreatePi: PendingIntent? = null
        val privCb = object : IFido2PrivilegedCallbacks.Stub() {
            override fun onPendingIntent(status: Status, pendingIntent: PendingIntent?) {
                if (browserGetPi == null) browserGetPi = pendingIntent else browserCreatePi = pendingIntent
            }
        }
        val browserReq = BrowserPublicKeyCredentialRequestOptions.Builder()
            .setPublicKeyCredentialRequestOptions(
                PublicKeyCredentialRequestOptions.Builder()
                    .setChallenge(byteArrayOf(1, 2, 3))
                    .setRpId("example.com")
                    .setResultReceiver(receiver)
                    .build()
            )
            .setOrigin(Uri.parse("https://example.com"))
            .build()
        privService.getSignPendingIntent(privCb, browserReq)
        val browserGetIntent = shadowOf(requireNotNull(browserGetPi)).savedIntent
        assertNotNull(browserGetIntent.getParcelableExtra(KEY_RESULT_RECEIVER, ResultReceiver::class.java))
        assertNull(BrowserPublicKeyCredentialRequestOptions.deserializeFromBytes(browserGetIntent.getByteArrayExtra(KEY_OPTIONS)).resultReceiver)

        val browserCreate = BrowserPublicKeyCredentialCreationOptions.Builder()
            .setPublicKeyCredentialCreationOptions(
                PublicKeyCredentialCreationOptions.Builder()
                    .setRp(PublicKeyCredentialRpEntity("example.com", "Example", null))
                    .setUser(PublicKeyCredentialUserEntity(byteArrayOf(1), "u", null, "U"))
                    .setChallenge(byteArrayOf(4, 5, 6))
                    .setParameters(listOf(PublicKeyCredentialParameters("public-key", -7)))
                    .setResultReceiver(receiver)
                    .build()
            )
            .setOrigin(Uri.parse("https://example.com"))
            .build()
        privService.getRegisterPendingIntent(privCb, browserCreate)
        val browserCreateIntent = shadowOf(requireNotNull(browserCreatePi)).savedIntent
        assertNotNull(browserCreateIntent.getParcelableExtra(KEY_RESULT_RECEIVER, ResultReceiver::class.java))
        assertNull(BrowserPublicKeyCredentialCreationOptions.deserializeFromBytes(browserCreateIntent.getByteArrayExtra(KEY_OPTIONS)).resultReceiver)

        val appService = Fido2AppServiceImpl(context, owner.lifecycle)
        var appGetPi: PendingIntent? = null
        var appCreatePi: PendingIntent? = null
        val appCb = object : IFido2AppCallbacks.Stub() {
            override fun onPendingIntent(status: Status, pendingIntent: PendingIntent?) {
                if (appGetPi == null) appGetPi = pendingIntent else appCreatePi = pendingIntent
            }
        }
        appService.getSignPendingIntent(appCb, browserReq.publicKeyCredentialRequestOptions)
        appService.getRegisterPendingIntent(appCb, browserCreate.publicKeyCredentialCreationOptions)
        assertNotNull(shadowOf(requireNotNull(appGetPi)).savedIntent.getParcelableExtra(KEY_RESULT_RECEIVER, ResultReceiver::class.java))
        assertNotNull(shadowOf(requireNotNull(appCreatePi)).savedIntent.getParcelableExtra(KEY_RESULT_RECEIVER, ResultReceiver::class.java))
    }

    @Test fun credManRejectsMalformedAndDualPrfInputsInsteadOfSilentlyDropping() {
        val bothJson = JSONObject("""{"prf":{"eval":{"first":"AQID"}},"prfAlreadyHashed":{"eval":{"first":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"}}}""")
        assertThrows(IllegalArgumentException::class.java) {
            bothJson.parseAuthenticationExtensions()
        }
        val badHashedLen = JSONObject("""{"prfAlreadyHashed":{"eval":{"first":"AQID"}}}""")
        assertThrows(IllegalArgumentException::class.java) {
            badHashedLen.parseAuthenticationExtensions()
        }
    }

    @Test fun authenticatorActivityDeliversCredentialAndCancelToResultReceiver() {
        var deliveredCode: Int? = null
        var deliveredBundle: Bundle? = null
        val receiver = object : ResultReceiver(null) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                deliveredCode = resultCode
                deliveredBundle = resultData
            }
        }
        val reqOptions = PublicKeyCredentialRequestOptions.Builder()
            .setChallenge(byteArrayOf(1, 2, 3))
            .setRpId("example.com")
            .build()
        val intent = Intent(context, AuthenticatorActivity::class.java)
            .putExtra(KEY_SOURCE, AuthenticatorActivity.SOURCE_APP)
            .putExtra(KEY_TYPE, TYPE_SIGN)
            .putExtra(KEY_OPTIONS, reqOptions.serializeToBytes())
            .putExtra(KEY_RESULT_RECEIVER, receiver)
        val controller = Robolectric.buildActivity(AuthenticatorActivity::class.java, intent).create()
        controller.get().finishWithError(ErrorCode.NOT_ALLOWED_ERR, "Cancelled on peer")
        assertEquals(Activity.RESULT_OK, deliveredCode)
        val raw = deliveredBundle?.getByteArray(FIDO2_KEY_CREDENTIAL_EXTRA)
        assertNotNull(raw)
        val pkc = PublicKeyCredential.deserializeFromBytes(raw!!)
        assertEquals(ErrorCode.NOT_ALLOWED_ERR, (pkc.response as AuthenticatorErrorResponse).errorCode)

        // Cancel path: finishing without delivering a credential notifies ResultReceiver with RESULT_CANCELED.
        var cancelCode: Int? = null
        val cancelReceiver = object : ResultReceiver(null) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                cancelCode = resultCode
            }
        }
        val cancelIntent = Intent(context, AuthenticatorActivity::class.java)
            .putExtra(KEY_SOURCE, AuthenticatorActivity.SOURCE_APP)
            .putExtra(KEY_TYPE, TYPE_SIGN)
            .putExtra(KEY_OPTIONS, reqOptions.serializeToBytes())
            .putExtra(KEY_RESULT_RECEIVER, cancelReceiver)
        val cancelController = Robolectric.buildActivity(AuthenticatorActivity::class.java, cancelIntent)
        cancelController.get().finish()
        assertEquals(Activity.RESULT_CANCELED, cancelCode)
    }
}
