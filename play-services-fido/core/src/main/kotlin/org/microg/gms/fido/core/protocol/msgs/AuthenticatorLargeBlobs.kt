/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.fido.core.protocol.msgs

import com.upokecenter.cbor.CBORObject
import org.microg.gms.fido.core.protocol.encodeAsCbor

class AuthenticatorLargeBlobsCommand(request: AuthenticatorLargeBlobsRequest) :
    Ctap2Command<AuthenticatorLargeBlobsRequest, AuthenticatorLargeBlobsResponse>(request) {
    override fun decodeResponse(obj: CBORObject) = AuthenticatorLargeBlobsResponse.decodeFromCbor(obj)
}

class AuthenticatorLargeBlobsRequest(
    val get: Int? = null,
    val set: ByteArray? = null,
    val offset: Int = 0,
    val length: Int? = null,
    val pinUvAuthParam: ByteArray? = null,
    val pinUvAuthProtocol: Int? = null
) : Ctap2Request(Ctap2CommandCode.AuthenticatorLargeBlobs, CBORObject.NewMap().apply {
    if (get != null) set(0x01, get.encodeAsCbor())
    if (set != null) set(0x02, set.encodeAsCbor())
    set(0x03, offset.encodeAsCbor())
    if (length != null) set(0x04, length.encodeAsCbor())
    if (pinUvAuthParam != null) set(0x05, pinUvAuthParam.encodeAsCbor())
    if (pinUvAuthProtocol != null) set(0x06, pinUvAuthProtocol.encodeAsCbor())
}) {
    override fun toString() = "AuthenticatorLargeBlobsRequest(get=$get, offset=$offset, hasSet=${set != null})"
}

class AuthenticatorLargeBlobsResponse(
    val config: ByteArray? = null
) : Ctap2Response() {
    override fun encodePayloadAsCbor() = CBORObject.NewMap().apply {
        if (config != null) set(0x01, config.encodeAsCbor())
    }

    companion object {
        fun decodeFromCbor(obj: CBORObject) = AuthenticatorLargeBlobsResponse(
            config = obj.get(0x01)?.GetByteString()
        )
    }
}
