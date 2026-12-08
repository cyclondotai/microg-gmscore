/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.constellation

import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.decodeHex
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.microg.gms.constellation.proto.CarrierIdChallengeResponse
import org.microg.gms.constellation.proto.CarrierIdError
import org.microg.gms.constellation.proto.ChallengeResponse
import org.microg.gms.constellation.proto.ChallengeType
import org.microg.gms.constellation.proto.ClientAuth
import org.microg.gms.constellation.proto.ClientCapabilities
import org.microg.gms.constellation.proto.ClientInfo
import org.microg.gms.constellation.proto.ConsentClient
import org.microg.gms.constellation.proto.ConsentValue
import org.microg.gms.constellation.proto.DeviceId
import org.microg.gms.constellation.proto.ErrorDetail
import org.microg.gms.constellation.proto.GetConsentResponse
import org.microg.gms.constellation.proto.MoChallengeResponse
import org.microg.gms.constellation.proto.MoSmsStatus
import org.microg.gms.constellation.proto.MtChallengeResponse
import org.microg.gms.constellation.proto.PnvConsent
import org.microg.gms.constellation.proto.PnvConsentSource
import org.microg.gms.constellation.proto.PnvConsentVersion
import org.microg.gms.constellation.proto.ProceedRequest
import org.microg.gms.constellation.proto.RequestHeader
import org.microg.gms.constellation.proto.SetConsentRequest
import org.microg.gms.constellation.proto.SyncRequest
import org.microg.gms.constellation.proto.SyncResponse
import org.microg.gms.constellation.proto.SyncTrigger
import org.microg.gms.constellation.proto.Trigger
import org.microg.gms.constellation.proto.Verification
import org.microg.gms.constellation.proto.VerificationState

/** Wire format of the PhoneDeviceVerification messages: field tags and types as Play services 26.45 sends them. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class PhoneDeviceVerificationProtoTest {

    /** (tag, wire type) of each top-level field of [bytes], in order. */
    private fun fields(bytes: ByteString): List<Pair<Int, Int>> {
        val buffer = Buffer().write(bytes)
        val result = mutableListOf<Pair<Int, Int>>()
        while (!buffer.exhausted()) {
            val key = readVarint(buffer)
            val tag = (key ushr 3).toInt()
            val type = (key and 7).toInt()
            result += tag to type
            when (type) {
                0 -> readVarint(buffer)
                1 -> buffer.skip(8)
                2 -> buffer.skip(readVarint(buffer))
                5 -> buffer.skip(4)
                else -> error("wire type $type")
            }
        }
        return result
    }

    private fun readVarint(buffer: Buffer): Long {
        var shift = 0
        var result = 0L
        while (true) {
            val b = buffer.readByte().toInt()
            result = result or ((b and 0x7f).toLong() shl shift)
            if (b and 0x80 == 0) return result
            shift += 7
        }
    }

    @Test
    fun syncRequestTags() {
        val request = SyncRequest(
            verifications = listOf(Verification(state = VerificationState.VERIFICATION_STATE_NONE)),
            header_ = RequestHeader(session_id = "s", trigger = Trigger(trigger = SyncTrigger.SYNC_TRIGGER_API_CALL)),
        )
        assertEquals(listOf(3 to 2, 4 to 2), fields(request.encodeByteString()))
        assertEquals(listOf(3 to 2, 4 to 2), fields(request.header_!!.encodeByteString()))
        // Trigger 7 is an app's verifyPhoneNumber call.
        assertEquals("0807".decodeHex(), request.header_!!.trigger!!.encodeByteString())
        assertEquals(request, SyncRequest.ADAPTER.decode(request.encode()))
    }

    @Test
    fun clientInfoAndClientAuthTags() {
        val info = ClientInfo(
            device_id = DeviceId(iid_token = "t", primary_device_android_id = 1, user_serial = 0, user_android_id = 1),
            public_key = "k".encodeUtf8(),
            locale = "en_US",
            gmscore_version = 264531,
            gmscore_version_name = "26.45.31",
            sdk_version = 36,
            model = "m",
            manufacturer = "g",
            fingerprint = "f",
        )
        assertEquals(listOf(1, 2, 3, 4, 5, 6, 15, 16, 21), fields(info.encodeByteString()).map { it.first })
        assertEquals(listOf(1, 2, 3, 4), fields(info.device_id!!.encodeByteString()).map { it.first })
        val auth = ClientAuth(device_id = DeviceId(iid_token = "t"), signature = "sig".encodeUtf8(), signature_time = timestampOf(1500L))
        assertEquals(listOf(1, 2, 3), fields(auth.encodeByteString()).map { it.first })
        assertEquals("08011080cab5ee01".decodeHex(), auth.signature_time!!.encodeByteString())
    }

    @Test
    fun verificationTags() {
        val verification = proposedVerification(testSim(), FullVerificationRequest("am_profiles", "com.google.android.apps.messaging", "cert", "nonce", extras = mapOf("IMSI" to "x")), "tok")
        assertEquals(listOf(1, 2, 5, 6, 7, 8), fields(verification.encodeByteString()).map { it.first })
        // ClientCapabilities.app_sms_token is message 2 holding the token in its field 2.
        assertEquals(listOf(2 to 2), fields(verification.capabilities!!.encodeByteString()))
        assertEquals("1203".decodeHex().toByteArray().toList() + "tok".encodeUtf8().toByteArray().toList(),
            verification.capabilities!!.app_sms_token!!.encodeByteString().toByteArray().toList())
        // Association → SimAssociation(1) → SimIds(1), Slot(4).
        val sim = verification.association!!.sim!!
        assertEquals(listOf(1, 4), fields(sim.encodeByteString()).map { it.first })
        assertEquals(listOf(1, 2, 4), fields(sim.sim_ids!!.encodeByteString()).map { it.first })
    }

    @Test
    fun preferredMethodsArePacked() {
        val caps = ClientCapabilities(preferred_methods = listOf(ChallengeType.CHALLENGE_TYPE_MT_SMS, ChallengeType.CHALLENGE_TYPE_MO_SMS))
        assertEquals("0a020201".decodeHex(), caps.encodeByteString())
    }

    @Test
    fun challengeResponseOneofTags() {
        assertEquals(1, fields(ChallengeResponse(mt = MtChallengeResponse(body = "b", sender = "s")).encodeByteString()).single().first)
        assertEquals(2, fields(ChallengeResponse(carrier_id = CarrierIdChallengeResponse(error = CarrierIdError.CARRIER_ID_ERROR_OTHER)).encodeByteString()).single().first)
        assertEquals(3, fields(ChallengeResponse(mo = MoChallengeResponse(status = MoSmsStatus.MO_SMS_STATUS_SENT)).encodeByteString()).single().first)
        assertEquals("1a020801".decodeHex(), ChallengeResponse(mo = MoChallengeResponse(status = MoSmsStatus.MO_SMS_STATUS_SENT)).encodeByteString())
        assertEquals("1a03".decodeHex(), CarrierIdChallengeResponse(response = "abc").encodeByteString().substring(0, 2))
        val proceed = ProceedRequest(verification = Verification(), challenge_response = ChallengeResponse(), header_ = RequestHeader())
        assertEquals(listOf(2, 3, 4), fields(proceed.encodeByteString()).map { it.first })
    }

    @Test
    fun setConsentCarriesThePnvConsentInField10() {
        val request = SetConsentRequest(
            header_ = RequestHeader(),
            client = ConsentClient.CONSENT_CLIENT_CONSTELLATION,
            pnv_consent = PnvConsent(
                value_ = ConsentValue.CONSENT_VALUE_CONSENTED,
                source = PnvConsentSource.PNV_CONSENT_SOURCE_AM_PROFILES,
                version = PnvConsentVersion.PNV_CONSENT_VERSION_PHONE_VERIFICATION_INTL_SMS_CALLS,
            ),
        )
        assertEquals(listOf(1, 4, 10), fields(request.encodeByteString()).map { it.first })
        // value CONSENTED (1), source AM_PROFILES (6), version PHONE_VERIFICATION_INTL_SMS_CALLS (3).
        assertEquals("080110061803".decodeHex(), request.pnv_consent!!.encodeByteString())
    }

    /** A Sync answer as the server sends it: one VERIFIED verification with an ID token, the key ack, a DroidGuard token. */
    @Test
    fun decodesAServerSyncResponse() {
        val verified = "0a0c2b3135353535353530313030" + // VerifiedInfo.phone_number
                "120608c0e0aaaa06" + // verification_time
                "3002" // method MT_SMS
        val params = "0a0869645f746f6b656e1203616263" // KeyValue("id_token", "abc")
        val verification = "1003" + "1a" + hexLen(verified) + verified + "32" + hexLen(params) + params
        val result = "0a" + hexLen(verification) + verification
        val header = "0a020801" // ResponseHeader.public_key_ack.status = ACKED
        val token = "0a03646774" + "120608c0e0aaaa06" // DroidGuardToken("dgt", ...)
        val bytes = "0a" + hexLen(result) + result + "1a" + hexLen(header) + header + "22" + hexLen(token) + token
        val response = SyncResponse.ADAPTER.decode(bytes.decodeHex())
        val decoded = response.results.single().verification!!
        assertEquals(VerificationState.VERIFICATION_STATE_VERIFIED, decoded.state)
        assertEquals("+15555550100", decoded.verified!!.phone_number)
        assertEquals(ChallengeType.CHALLENGE_TYPE_MT_SMS, decoded.verified!!.method)
        assertEquals("abc", decoded.toVerifiedNumber(testSim(), 0L)!!.idToken)
        assertEquals(2, decoded.toVerifiedNumber(testSim(), 0L)!!.method)
        assertTrue(response.header_!!.public_key_ack!!.status == org.microg.gms.constellation.proto.PublicKeyStatus.PUBLIC_KEY_STATUS_ACKED)
        assertEquals("dgt", response.droidguard_token!!.token)
    }

    @Test
    fun unknownServerFieldsAreKept() {
        // A flash call challenge (Challenge field 8) is not declared; it survives a round trip as unknown bytes.
        val challenge = org.microg.gms.constellation.proto.Challenge.ADAPTER.decode("1008420a0a080a06313233343536".decodeHex())
        assertEquals(ChallengeType.CHALLENGE_TYPE_FLASH_CALL, challenge.type)
        assertTrue(challenge.unknownFields.size > 0)
        assertEquals("1008420a0a080a06313233343536".decodeHex(), challenge.encodeByteString())
    }

    @Test
    fun consentAndErrorDetail() {
        val consent = GetConsentResponse.ADAPTER.decode("0a021001".decodeHex())
        assertEquals(ConsentValue.CONSENT_VALUE_CONSENTED, consent.device_consent!!.value_)
        val detail = ErrorDetail.ADAPTER.decode("0a060a0408011002".decodeHex())
        assertEquals(1L, detail.clock_skew!!.server_time!!.seconds)
        assertNull(GetConsentResponse().device_consent)
    }

    private fun hexLen(hex: String) = String.format("%02x", hex.length / 2)
}
