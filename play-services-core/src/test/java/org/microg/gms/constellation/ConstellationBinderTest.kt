/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.constellation

import android.os.Binder
import android.os.Bundle
import android.os.Parcel
import com.google.android.gms.asterism.GetAsterismConsentRequest
import com.google.android.gms.asterism.GetAsterismConsentResponse
import com.google.android.gms.asterism.SetAsterismConsentRequest
import com.google.android.gms.asterism.SetAsterismConsentResponse
import com.google.android.gms.asterism.internal.IAsterismApiService
import com.google.android.gms.asterism.internal.IAsterismCallbacks
import com.google.android.gms.common.api.ApiMetadata
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.internal.safeparcel.SafeParcelWriter
import com.google.android.gms.constellation.GetIidTokenRequest
import com.google.android.gms.constellation.GetIidTokenResponse
import com.google.android.gms.constellation.GetPnvCapabilitiesRequest
import com.google.android.gms.constellation.GetPnvCapabilitiesResponse
import com.google.android.gms.constellation.PhoneNumberInfo
import com.google.android.gms.constellation.VerifyPhoneNumberRequest
import com.google.android.gms.constellation.VerifyPhoneNumberResponse
import com.google.android.gms.constellation.internal.IConstellationApiService
import com.google.android.gms.constellation.internal.IConstellationCallbacks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Constellation 155 and Asterism 199 binder contracts (CYC-3310): the transaction codes and argument order Google
 * Messages' clients send, and the callback codes Play services 26.45 answers with.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class ConstellationBinderTest {

    private class RecordingConstellation : IConstellationApiService.Stub() {
        val calls = mutableListOf<String>()
        var iidRequest: GetIidTokenRequest? = null
        var verifyRequest: VerifyPhoneNumberRequest? = null
        var pnvRequest: GetPnvCapabilitiesRequest? = null
        var extras: Bundle? = null
        override fun verifyPhoneNumberV1(callbacks: IConstellationCallbacks?, extras: Bundle?, apiMetadata: ApiMetadata?) {
            calls += "verifyPhoneNumberV1"; this.extras = extras
        }
        override fun verifyPhoneNumberSingleUse(callbacks: IConstellationCallbacks?, extras: Bundle?, apiMetadata: ApiMetadata?) {
            calls += "verifyPhoneNumberSingleUse"; this.extras = extras
        }
        override fun verifyPhoneNumber(callbacks: IConstellationCallbacks?, request: VerifyPhoneNumberRequest?, apiMetadata: ApiMetadata?) {
            calls += "verifyPhoneNumber"; verifyRequest = request
        }
        override fun getIidToken(callbacks: IConstellationCallbacks?, request: GetIidTokenRequest?, apiMetadata: ApiMetadata?) {
            calls += "getIidToken"; iidRequest = request
        }
        override fun getPnvCapabilities(callbacks: IConstellationCallbacks?, request: GetPnvCapabilitiesRequest?, apiMetadata: ApiMetadata?) {
            calls += "getPnvCapabilities"; pnvRequest = request
        }
    }

    private class RecordingConstellationCallbacks : IConstellationCallbacks.Stub() {
        val calls = mutableListOf<String>()
        var status: Status? = null
        var numbers: List<PhoneNumberInfo>? = null
        var verifyResponse: VerifyPhoneNumberResponse? = null
        var iidResponse: GetIidTokenResponse? = null
        var pnvResponse: GetPnvCapabilitiesResponse? = null
        override fun onPhoneNumberVerified(status: Status?, phoneNumbers: MutableList<PhoneNumberInfo>?, apiMetadata: ApiMetadata?) {
            calls += "onPhoneNumberVerified"; this.status = status; numbers = phoneNumbers
        }
        override fun onPhoneNumberVerificationsCompleted(status: Status?, response: VerifyPhoneNumberResponse?, apiMetadata: ApiMetadata?) {
            calls += "onPhoneNumberVerificationsCompleted"; this.status = status; verifyResponse = response
        }
        override fun onIidTokenGenerated(status: Status?, response: GetIidTokenResponse?, apiMetadata: ApiMetadata?) {
            calls += "onIidTokenGenerated"; this.status = status; iidResponse = response
        }
        override fun onGetPnvCapabilitiesCompleted(status: Status?, response: GetPnvCapabilitiesResponse?, apiMetadata: ApiMetadata?) {
            calls += "onGetPnvCapabilitiesCompleted"; this.status = status; pnvResponse = response
        }
    }

    private class RecordingAsterism : IAsterismApiService.Stub() {
        val calls = mutableListOf<String>()
        var getRequest: GetAsterismConsentRequest? = null
        var setRequest: SetAsterismConsentRequest? = null
        override fun getAsterismConsent(callbacks: IAsterismCallbacks?, request: GetAsterismConsentRequest?, apiMetadata: ApiMetadata?) {
            calls += "getAsterismConsent"; getRequest = request
        }
        override fun setAsterismConsent(callbacks: IAsterismCallbacks?, request: SetAsterismConsentRequest?, apiMetadata: ApiMetadata?) {
            calls += "setAsterismConsent"; setRequest = request
        }
        override fun getIsPnvrConstellationDevice(callbacks: IAsterismCallbacks?, apiMetadata: ApiMetadata?) {
            calls += "getIsPnvrConstellationDevice"
        }
    }

    private class RecordingAsterismCallbacks : IAsterismCallbacks.Stub() {
        val calls = mutableListOf<String>()
        var status: Status? = null
        var fetched: GetAsterismConsentResponse? = null
        var registered: SetAsterismConsentResponse? = null
        var isPnvrDevice: Boolean? = null
        override fun onConsentFetched(status: Status?, response: GetAsterismConsentResponse?, apiMetadata: ApiMetadata?) {
            calls += "onConsentFetched"; this.status = status; fetched = response
        }
        override fun onConsentRegistered(status: Status?, response: SetAsterismConsentResponse?, apiMetadata: ApiMetadata?) {
            calls += "onConsentRegistered"; this.status = status; registered = response
        }
        override fun onIsPnvrConstellationDevice(status: Status?, isPnvrDevice: Boolean, apiMetadata: ApiMetadata?) {
            calls += "onIsPnvrConstellationDevice"; this.status = status; this.isPnvrDevice = isPnvrDevice
        }
    }

    /** GetIidTokenRequest as Google Messages writes it before RCS provisioning. */
    private fun Parcel.writeMessagesIidTokenRequest(forceRefresh: Boolean) {
        writeInt(1)
        val start = SafeParcelWriter.writeObjectHeader(this)
        SafeParcelWriter.write(this, 1, ConstellationProjects.MESSAGES_RCS)
        SafeParcelWriter.write(this, 2, forceRefresh)
        SafeParcelWriter.finishObjectHeader(this, start)
    }

    @Test
    fun constellationTransactionCodes() {
        val service = RecordingConstellation()
        transact(service, CONSTELLATION_DESCRIPTOR, 1) {
            writeStrongBinder(Binder()); writeInt(1); Bundle().apply { putString("policy_id", "hint") }.writeToParcel(this, 0); writeApiMetadata()
        }
        transact(service, CONSTELLATION_DESCRIPTOR, 2) {
            writeStrongBinder(Binder()); writeInt(1); Bundle().writeToParcel(this, 0); writeApiMetadata()
        }
        transact(service, CONSTELLATION_DESCRIPTOR, 3) {
            writeStrongBinder(Binder())
            writeInt(1)
            val start = SafeParcelWriter.writeObjectHeader(this)
            SafeParcelWriter.write(this, 1, "am_profiles", false)
            SafeParcelWriter.write(this, 7, 1)
            SafeParcelWriter.finishObjectHeader(this, start)
            writeApiMetadata()
        }
        transact(service, CONSTELLATION_DESCRIPTOR, 4) {
            writeStrongBinder(Binder()); writeMessagesIidTokenRequest(forceRefresh = true); writeApiMetadata()
        }
        transact(service, CONSTELLATION_DESCRIPTOR, 5) {
            writeStrongBinder(Binder())
            writeInt(1)
            val start = SafeParcelWriter.writeObjectHeader(this)
            SafeParcelWriter.write(this, 1, "firebase-pnv-pilot", false)
            SafeParcelWriter.writeIntegerList(this, 2, listOf(9), false)
            SafeParcelWriter.finishObjectHeader(this, start)
            writeApiMetadata()
        }
        assertEquals(listOf("verifyPhoneNumberV1", "verifyPhoneNumberSingleUse", "verifyPhoneNumber", "getIidToken", "getPnvCapabilities"), service.calls)
        assertEquals("am_profiles", service.verifyRequest?.policyId)
        assertEquals(1, service.verifyRequest?.mode)
        assertEquals(ConstellationProjects.MESSAGES_RCS, service.iidRequest?.projectNumber)
        assertTrue(service.iidRequest!!.forceRefresh)
        assertEquals("firebase-pnv-pilot", service.pnvRequest?.policyId)
        assertEquals(listOf(9), service.pnvRequest?.verificationMethods)
    }

    @Test
    fun constellationCallbackCodes() {
        val callbacks = RecordingConstellationCallbacks()
        val tap = TapBinder(callbacks)
        val proxy = IConstellationCallbacks.Stub.asInterface(tap)
        proxy.onPhoneNumberVerified(Status.SUCCESS, listOf(PhoneNumberInfo("+15555550100", 1L, Bundle())), ApiMetadata.DEFAULT)
        proxy.onPhoneNumberVerificationsCompleted(Status.SUCCESS, VerifyPhoneNumberResponse(emptyArray(), Bundle.EMPTY), ApiMetadata.DEFAULT)
        proxy.onIidTokenGenerated(Status.SUCCESS, GetIidTokenResponse("id:token", "id", null, 0L), ApiMetadata.DEFAULT)
        proxy.onGetPnvCapabilitiesCompleted(Status.SUCCESS, GetPnvCapabilitiesResponse(emptyList()), ApiMetadata.DEFAULT)
        assertEquals(listOf(1, 2, 3, 4), tap.codes)
        assertEquals(
            listOf("onPhoneNumberVerified", "onPhoneNumberVerificationsCompleted", "onIidTokenGenerated", "onGetPnvCapabilitiesCompleted"),
            callbacks.calls
        )
        assertEquals("+15555550100", callbacks.numbers?.single()?.phoneNumber)
        assertEquals("id:token", callbacks.iidResponse?.iidToken)
    }

    @Test
    fun phoneNumbersAreATypedList() {
        val tap = TapBinder(RecordingConstellationCallbacks())
        IConstellationCallbacks.Stub.asInterface(tap)
            .onPhoneNumberVerified(Status.SUCCESS, listOf(PhoneNumberInfo("+15555550100", 7L, null), PhoneNumberInfo("+15555550101", 8L, null)), ApiMetadata.DEFAULT)
        val parcel = Parcel.obtain()
        try {
            val bytes = tap.lastData!!
            parcel.unmarshall(bytes, 0, bytes.size)
            parcel.setDataPosition(0)
            parcel.enforceInterface(CONSTELLATION_CALLBACKS_DESCRIPTOR)
            assertEquals(1, parcel.readInt())
            Status.CREATOR.createFromParcel(parcel)
            val numbers = parcel.createTypedArrayList(PhoneNumberInfo.CREATOR)!!
            assertEquals(listOf("+15555550100", "+15555550101"), numbers.map { it.phoneNumber })
            assertEquals(listOf(7L, 8L), numbers.map { it.verificationTimeMillis })
        } finally {
            parcel.recycle()
        }
    }

    @Test
    fun asterismTransactionAndCallbackCodes() {
        val service = RecordingAsterism()
        transact(service, ASTERISM_DESCRIPTOR, 1) {
            writeStrongBinder(Binder())
            writeInt(1)
            val start = SafeParcelWriter.writeObjectHeader(this)
            SafeParcelWriter.write(this, 1, 7)
            SafeParcelWriter.write(this, 2, 1)
            SafeParcelWriter.finishObjectHeader(this, start)
            writeApiMetadata()
        }
        transact(service, ASTERISM_DESCRIPTOR, 2) {
            writeStrongBinder(Binder())
            writeInt(1)
            val start = SafeParcelWriter.writeObjectHeader(this)
            SafeParcelWriter.write(this, 1, 8)
            SafeParcelWriter.write(this, 2, 1)
            SafeParcelWriter.write(this, 6, 1)
            SafeParcelWriter.finishObjectHeader(this, start)
            writeApiMetadata()
        }
        transact(service, ASTERISM_DESCRIPTOR, 3) { writeStrongBinder(Binder()); writeApiMetadata() }
        assertEquals(listOf("getAsterismConsent", "setAsterismConsent", "getIsPnvrConstellationDevice"), service.calls)
        assertEquals(7, service.getRequest?.requestCode)
        assertEquals(8, service.setRequest?.requestCode)

        val callbacks = RecordingAsterismCallbacks()
        val tap = TapBinder(callbacks)
        val proxy = IAsterismCallbacks.Stub.asInterface(tap)
        proxy.onConsentFetched(Status.SUCCESS, GetAsterismConsentResponse(7, 1, null, null, 0), ApiMetadata.DEFAULT)
        proxy.onConsentRegistered(Status.SUCCESS, SetAsterismConsentResponse(8, null, null), ApiMetadata.DEFAULT)
        proxy.onIsPnvrConstellationDevice(Status(AsterismStatusCodes.API_DISABLED), false, ApiMetadata.DEFAULT)
        assertEquals(listOf(1, 2, 3), tap.codes)
        assertEquals(listOf("onConsentFetched", "onConsentRegistered", "onIsPnvrConstellationDevice"), callbacks.calls)
        assertEquals(false, callbacks.isPnvrDevice)
    }

    @Test
    fun messagesIidTokenRequestIsAnsweredThroughTheBinder() {
        val registrar = FakeRegistrar()
        val operations = ConstellationOperations(
            iidTokens = ConstellationIidTokens(testPrefs(), registrar),
            signer = { token -> ConstellationDeviceKey(testPrefs()).sign(token) },
            reader = VerifiedNumbersReader { emptyList() },
            store = VerifiedNumberStore(testPrefs()),
            activeSims = { emptyList() },
        )
        val service = ConstellationServiceImpl(operations, "com.google.android.apps.messaging", resumedLifecycle())
        val callbacks = RecordingConstellationCallbacks()
        val tap = TapBinder(callbacks)
        transact(service, CONSTELLATION_DESCRIPTOR, 4) {
            writeStrongBinder(tap); writeMessagesIidTokenRequest(forceRefresh = false); writeApiMetadata()
        }
        awaitOnMain { callbacks.calls.isNotEmpty() }
        assertEquals(listOf(3), tap.codes)
        assertTrue(callbacks.status!!.isSuccess)
        val response = callbacks.iidResponse!!
        assertEquals(ConstellationProjects.MESSAGES_RCS.toString(), registrar.registrations.single().first)
        assertTrue(response.iidToken!!.startsWith("${response.instanceId}:"))
        assertNotNull(response.clientSignature)
        assertTrue(response.signatureTimeMillis > 0)
    }

    @Test
    fun asterismIsPnvrDeviceIsDisabledThroughTheBinder() {
        val service = AsterismServiceImpl(
            AsterismOperations(ConstellationIidTokens(testPrefs(), FakeRegistrar()), AsterismConsentStore(testPrefs())),
            "com.google.android.apps.messaging", resumedLifecycle()
        )
        val callbacks = RecordingAsterismCallbacks()
        transact(service, ASTERISM_DESCRIPTOR, 3) { writeStrongBinder(TapBinder(callbacks)); writeApiMetadata() }
        assertEquals(AsterismStatusCodes.API_DISABLED, callbacks.status?.statusCode)
        assertFalse(callbacks.isPnvrDevice!!)
    }

    @Test
    fun unauthorizedCallerGetsNoTokenSignatureImsiOrConsent() {
        val registrar = FakeRegistrar()
        val operations = ConstellationOperations(
            iidTokens = ConstellationIidTokens(testPrefs(), registrar),
            signer = { token -> ConstellationDeviceKey(testPrefs()).sign(token) },
            reader = VerifiedNumbersReader { error("must not read verified numbers for unauthorized caller") },
            store = VerifiedNumberStore(testPrefs()),
            activeSims = { error("must not read active SIMs for unauthorized caller") },
        )
        val service = ConstellationServiceImpl(operations, "com.example.untrusted", resumedLifecycle(), authorizeCaller = { false })

        val iidCb = RecordingConstellationCallbacks()
        service.getIidToken(iidCb, GetIidTokenRequest(ConstellationProjects.MESSAGES_RCS, false), ApiMetadata.DEFAULT)
        assertEquals(ConstellationStatusCodes.NOT_FIRST_PARTY, iidCb.status?.statusCode)
        assertEquals(null, iidCb.iidResponse)
        assertTrue("must not register token for unauthorized caller", registrar.registrations.isEmpty())

        val pnvCb = RecordingConstellationCallbacks()
        service.getPnvCapabilities(pnvCb, GetPnvCapabilitiesRequest(null, null, null), ApiMetadata.DEFAULT)
        assertEquals(ConstellationStatusCodes.NOT_FIRST_PARTY, pnvCb.status?.statusCode)
        assertEquals(null, pnvCb.pnvResponse)

        val verifyCb = RecordingConstellationCallbacks()
        service.verifyPhoneNumber(verifyCb, VerifyPhoneNumberRequest("am_profiles", 0L, null, Bundle.EMPTY, emptyList(), false, 1, emptyList()), ApiMetadata.DEFAULT)
        assertEquals(ConstellationStatusCodes.NOT_FIRST_PARTY, verifyCb.status?.statusCode)
        assertTrue(verifyCb.verifyResponse!!.verifications.orEmpty().isEmpty())

        val asterismStore = AsterismConsentStore(testPrefs())
        val asterismOps = AsterismOperations(ConstellationIidTokens(testPrefs(), registrar), asterismStore)
        val untrustedAsterism = AsterismServiceImpl(asterismOps, "com.example.untrusted", resumedLifecycle(), authorizeCaller = { false })
        val fetchCb = RecordingAsterismCallbacks()
        untrustedAsterism.getAsterismConsent(fetchCb, GetAsterismConsentRequest(1, 1), ApiMetadata.DEFAULT)
        assertEquals(AsterismStatusCodes.CALLER_NOT_ALLOWED, fetchCb.status?.statusCode)
        assertEquals(null, fetchCb.fetched)

        val setCb = RecordingAsterismCallbacks()
        untrustedAsterism.setAsterismConsent(
            setCb,
            SetAsterismConsentRequest(2, 1, 2, intArrayOf(0), 1L, 1, Bundle.EMPTY, 0, "1", null, null, null, null, null, null, null, 0, 0, 0),
            ApiMetadata.DEFAULT
        )
        assertEquals(AsterismStatusCodes.CALLER_NOT_ALLOWED, setCb.status?.statusCode)
        assertEquals(null, setCb.registered)
        assertEquals(null, asterismStore.get(1, "com.example.untrusted"))
        assertTrue("must not register Asterism token for unauthorized caller", registrar.registrations.isEmpty())
    }

    @Test
    fun asterismConsentSlotsAreIsolatedPerCallingPackage() {
        val store = AsterismConsentStore(testPrefs())
        val ops = AsterismOperations(ConstellationIidTokens(testPrefs(), FakeRegistrar()), store)
        val messages = AsterismServiceImpl(ops, "com.google.android.apps.messaging", resumedLifecycle())
        val otherGoogleApp = AsterismServiceImpl(ops, "com.google.android.apps.tachyon", resumedLifecycle())

        val msgSet = RecordingAsterismCallbacks()
        messages.setAsterismConsent(
            msgSet,
            SetAsterismConsentRequest(1, 1, 2, intArrayOf(0), 1L, 1, Bundle.EMPTY, 0, "1", null, null, null, null, null, null, null, 0, 0, 0),
            ApiMetadata.DEFAULT
        )
        awaitOnMain { msgSet.calls.isNotEmpty() }
        assertTrue(msgSet.status!!.isSuccess)

        val otherSet = RecordingAsterismCallbacks()
        otherGoogleApp.setAsterismConsent(
            otherSet,
            SetAsterismConsentRequest(2, 1, 2, intArrayOf(0), 2L, 2, Bundle.EMPTY, 0, "1", null, null, null, null, null, null, null, 0, 0, 0),
            ApiMetadata.DEFAULT
        )
        awaitOnMain { otherSet.calls.isNotEmpty() }
        assertTrue(otherSet.status!!.isSuccess)

        val msgGet = RecordingAsterismCallbacks()
        messages.getAsterismConsent(msgGet, GetAsterismConsentRequest(3, 1), ApiMetadata.DEFAULT)
        awaitOnMain { msgGet.calls.isNotEmpty() }
        assertEquals(1, msgGet.fetched!!.consentValue)
    }

    @Test
    fun getPnvCapabilitiesCatchesNonSecurityExceptionsWithoutCrashing() {
        val ops = ConstellationOperations(
            iidTokens = ConstellationIidTokens(testPrefs(), FakeRegistrar()),
            signer = { error("unused") },
            reader = VerifiedNumbersReader { emptyList() },
            store = VerifiedNumberStore(testPrefs()),
            activeSims = { throw UnsupportedOperationException("no telephony subscription feature") },
        )
        val (status, response) = ops.getPnvCapabilities(GetPnvCapabilitiesRequest(null, null, null))
        assertEquals(ConstellationStatusCodes.READ_FAILED, status.statusCode)
        assertEquals(null, response)
    }
}
