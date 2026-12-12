/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.serviceentitlement

import java.io.IOException
import java.net.URLDecoder

/**
 * A synthetic EAP-AKA exchange. The expected values were computed by a separate Python implementation of RFC 4187
 * (SHA-1, FIPS 186-2 PRF, HMAC-SHA1) from these inputs: IMSI 310260123456789, SIM operator 31026, RAND 00..0f,
 * AUTN 10..1f, EAP identifier 0x2a, RES a0..a7, CK b0..bf, IK c0..cf, AUTS d0..dd. The challenge also carries a
 * server AT_MAC and an unknown skippable attribute (134).
 */
internal object AkaVectors {
    const val IMSI = "310260123456789"
    const val SIM_OPERATOR = "31026"
    const val IDENTITY = "0310260123456789@nai.epc.mnc026.mcc310.3gppnetwork.org"
    const val CHALLENGE = "ASoASBcBAAABBQAAAAECAwQFBgcICQoLDA0ODwIFAAAQERITFBUWFxgZGhscHR4fCwUAAH/WFq6J/P2yt8Wz3NMSq+CGAQAA"
    const val ICC_CHALLENGE = "EAABAgMEBQYHCAkKCwwNDg8QEBESExQVFhcYGRobHB0eHw=="
    const val ICC_SUCCESS = "2wigoaKjpKWmpxCwsbKztLW2t7i5uru8vb6/EMDBwsPExcbHyMnKy8zNzs8="
    const val ICC_SYNCHRONIZATION_FAILURE = "3A7Q0dLT1NXW19jZ2tvc3Q=="
    const val MK = "11a54d424c330fc38f646a9dd182bce8f8aac97a"
    const val K_ENCR = "8e0054a24310c5232172a3930395ed1c"
    const val K_AUT = "48960dac4cc86e2e96680f014e798fd5"
    const val MSK = "3181baad1cdec6374674eb5c4b8a85505b3e53b101c12d4445225e21b32f4d6255dafdbf5f9d34f3fe5d6fd30d7cbfc6b78e4c58e899fbd636beca83b3da7ce8"
    const val EMSK = "f416498669a0f8b593661ad51a837ca0b465945fa0bce0069f146654ba466315c20fee7b68b773de85e123af87ac046d0070b891342257973b166687486ce202"
    const val RESPONSE = "AioAKBcBAAADAwBAoKGio6SlpqcLBQAAjb0/Hr2DMeLT4ugeo2G7Jg=="
    const val SYNCHRONIZATION_FAILURE = "AioAGBcEAAAEBNDR0tPU1dbX2Nna29zd"
}

internal class FakeSim(
    var imsi: String? = AkaVectors.IMSI,
    var operator: String? = AkaVectors.SIM_OPERATOR,
    var imeiValue: String? = "353627080000017",
    var gid1Value: String? = "6D38",
    iccAnswers: List<String?> = listOf(AkaVectors.ICC_SUCCESS),
) : Ts43Sim {
    private val answers = ArrayDeque(iccAnswers)
    val challenges = mutableListOf<String>()
    var denySubscriberId = false
    var denyIccAuthentication = false
    var denyImei = false

    override fun subscriberId(): String? {
        if (denySubscriberId) throw SecurityException("READ_PRIVILEGED_PHONE_STATE")
        return imsi
    }

    override fun simOperator() = operator

    override fun imei(): String? {
        if (denyImei) throw SecurityException("READ_PRIVILEGED_PHONE_STATE")
        return imeiValue
    }

    override fun groupIdLevel1() = gid1Value

    override fun iccAuthenticate(challenge: String): String? {
        if (denyIccAuthentication) throw SecurityException("READ_PRIVILEGED_PHONE_STATE")
        challenges += challenge
        return answers.removeFirst()
    }
}

/** Answers requests in order with the given [Ts43HttpResponse]s, or throws the given [IOException]s. */
internal class FakeTransport(vararg responses: Any) : Ts43Transport {
    private val queue = ArrayDeque(responses.toList())
    val requests = mutableListOf<Ts43HttpRequest>()

    override fun execute(request: Ts43HttpRequest): Ts43HttpResponse {
        requests += request
        return when (val next = queue.removeFirst()) {
            is IOException -> throw next
            is Ts43HttpResponse -> next
            else -> throw IllegalArgumentException("$next")
        }
    }
}

internal fun eapRelay(packet: String, vararg setCookies: String) =
    Ts43HttpResponse(200, CONTENT_TYPE_EAP_RELAY_JSON, """{"eap-relay-packet":"$packet"}""", setCookies.toList())

internal fun xmlConfiguration(token: String = "auth-token-1") = Ts43HttpResponse(
    200, CONTENT_TYPE_XML_CONNECTIVITY,
    """<?xml version="1.0"?><wap-provisioningdoc version="1.1"><characteristic type="VERS"><parm name="version" value="1"/>""" +
            """<parm name="validity" value="172800"/></characteristic><characteristic type="TOKEN"><parm name="token" value="$token"/>""" +
            """<parm name="validity" value="3600"/></characteristic></wap-provisioningdoc>"""
)

internal fun queryOf(url: String): List<Pair<String, String>> = url.substringAfter('?', "").split('&').filter { it.isNotEmpty() }.map {
    URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
}

internal fun String.hexBytes(): ByteArray = chunked(2).map { it.toInt(16).toByte() }.toByteArray()

internal fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }
