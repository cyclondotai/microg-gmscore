/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.serviceentitlement

import android.os.Parcel
import com.google.android.gms.serviceentitlement.AuthenticationException
import com.google.android.gms.serviceentitlement.AuthenticationResult
import com.google.android.gms.serviceentitlement.AuthenticationToken
import com.google.android.gms.serviceentitlement.GmsTs43CarrierConfig
import com.google.android.gms.serviceentitlement.GmsTs43Operator
import com.google.android.gms.serviceentitlement.GmsTs43ServiceEntitlementRequest
import com.google.android.gms.serviceentitlement.TempTokenBundle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.google.android.gms.common.internal.safeparcel.SafeParcelReader as Reader
import com.google.android.gms.common.internal.safeparcel.SafeParcelWriter as Writer

/**
 * The SafeParcel field numbers and types of service 359's parcels, written and read by field number the way Google
 * Messages and Play services do.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class ServiceEntitlementParcelTest {
    private fun <T> parcel(write: (Parcel) -> Unit, read: (Parcel) -> T): T {
        val parcel = Parcel.obtain()
        try {
            val start = Writer.writeObjectHeader(parcel)
            write(parcel)
            Writer.finishObjectHeader(parcel, start)
            parcel.setDataPosition(0)
            return read(parcel)
        } finally {
            parcel.recycle()
        }
    }

    /** Writes [value] with its own writeToParcel and returns its fields by number. */
    private fun fields(value: android.os.Parcelable): Map<Int, Any?> {
        val parcel = Parcel.obtain()
        try {
            value.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            val end = Reader.readObjectHeader(parcel)
            val result = sortedMapOf<Int, Any?>()
            while (parcel.dataPosition() < end) {
                val header = Reader.readHeader(parcel)
                result[Reader.getFieldId(header)] = header
                Reader.skip(parcel, header)
            }
            return result
        } finally {
            parcel.recycle()
        }
    }

    @Test
    fun `the request Google Messages sends is read field by field`() {
        val request = parcel({
            Writer.write(it, 1, 0)
            for ((id, value) in listOf(2 to "12.0", 3 to "", 4 to "", 5 to "353627080000017", 6 to "Google", 7 to "Pixel 8a", 8 to "16",
                9 to "messages-ts43-app-name", 10 to "ap2014", 11 to "", 12 to "application/json", 13 to "", 14 to "6D38")) {
                Writer.write(it, id, value, false)
            }
        }) { GmsTs43ServiceEntitlementRequest.CREATOR.createFromParcel(it) }
        assertEquals(0, request.configurationVersion)
        assertEquals("12.0", request.entitlementVersion)
        assertEquals("353627080000017", request.terminalId)
        assertEquals("Google", request.terminalVendor)
        assertEquals("Pixel 8a", request.terminalModel)
        assertEquals("16", request.terminalSoftwareVersion)
        assertEquals("messages-ts43-app-name", request.appName)
        assertEquals("ap2014", request.appId)
        assertEquals("application/json", request.acceptContentType)
        assertEquals("6D38", request.gid1)

        val parameters = request.toTs43Parameters()
        assertEquals(listOf("ap2014"), parameters.appIds)
        assertEquals("", parameters.authenticationToken)
        assertEquals("6D38", parameters.gid1)
    }

    @Test
    fun `the operator is read with its string lists`() {
        val operator = parcel({
            Writer.write(it, 1, "AcquireTemporaryToken", false)
            Writer.write(it, 2, -1)
            Writer.writeStringList(it, 3, listOf("GetSubscriberInfo"), false)
            for (id in 4..11) Writer.write(it, id, "", false)
            Writer.write(it, 12, "8901260123456789012", false)
            for (id in listOf(13, 14)) Writer.write(it, id, "", false)
            Writer.writeStringList(it, 15, emptyList(), false)
            for (id in 16..21) Writer.write(it, id, "", false)
            Writer.write(it, 22, "OK", false)
            Writer.write(it, 23, "1", false)
        }) { GmsTs43Operator.CREATOR.createFromParcel(it) }
        assertEquals("AcquireTemporaryToken", operator.operation)
        assertEquals(-1, operator.operationType)
        assertEquals(listOf("GetSubscriberInfo"), operator.operationTargets)
        assertEquals("8901260123456789012", operator.terminalIccid)
        assertEquals(emptyList<String>(), operator.targetTerminalIds)
        assertEquals("OK", operator.messageResponse)
        assertEquals("1", operator.messageButton)
        val operation = operator.toTs43Operation()
        assertEquals("8901260123456789012", operation.terminalIccid)
        assertEquals(listOf("GetSubscriberInfo"), operation.operationTargets)
    }

    @Test
    fun `the carrier configuration is read and defaults are applied`() {
        val config = parcel({
            Writer.write(it, 1, " https://ts43.example.test/ts43 ", false)
            Writer.write(it, 2, "", false)
            Writer.write(it, 3, false)
            Writer.write(it, 4, 0)
            Writer.write(it, 5, "", false)
        }) { GmsTs43CarrierConfig.CREATOR.createFromParcel(it) }
        assertNull(config.network)
        assertFalse(config.useHttpPost)
        val server = config.toTs43Server()
        assertEquals("https://ts43.example.test/ts43", server.url)
        assertEquals(DEFAULT_TIMEOUT_SECONDS, server.timeoutSeconds)
        assertEquals(DEFAULT_EAP_AKA_REALM, server.eapAkaRealm)
    }

    @Test
    fun `results use Play services' field numbers`() {
        val exception = AuthenticationException(51507, 403, "60", "Entitlement server answered HTTP 403", "forbidden", 2)
        assertEquals(listOf(1, 2, 3, 4, 5, 6), fields(exception).keys.toList())
        val exceptionValues = Parcel.obtain().run {
            try {
                exception.writeToParcel(this, 0)
                setDataPosition(0)
                val end = Reader.readObjectHeader(this)
                val values = mutableMapOf<Int, Any>()
                while (dataPosition() < end) {
                    val header = Reader.readHeader(this)
                    values[Reader.getFieldId(header)] = when (Reader.getFieldId(header)) {
                        1, 2, 6 -> Reader.readInt(this, header)
                        else -> Reader.readString(this, header)
                    }
                }
                values
            } finally {
                recycle()
            }
        }
        assertEquals(mapOf(1 to 51507, 2 to 403, 3 to "60", 4 to "Entitlement server answered HTTP 403", 5 to "forbidden", 6 to 2), exceptionValues)

        val bundle = TempTokenBundle("raw", exception, 250, 120)
        val bundleValues = Parcel.obtain().run {
            try {
                bundle.writeToParcel(this, 0)
                setDataPosition(0)
                val end = Reader.readObjectHeader(this)
                val values = mutableMapOf<Int, Any?>()
                while (dataPosition() < end) {
                    val header = Reader.readHeader(this)
                    values[Reader.getFieldId(header)] = when (Reader.getFieldId(header)) {
                        1 -> Reader.readString(this, header)
                        2 -> Reader.readParcelable(this, header, AuthenticationException.CREATOR).errorCode
                        else -> Reader.readLong(this, header)
                    }
                }
                values
            } finally {
                recycle()
            }
        }
        assertEquals(mapOf(1 to "raw", 2 to 51507, 3 to 250L, 4 to 120L), bundleValues)

        val token = AuthenticationToken("t", listOf("JSESSIONID=s1"), 3600)
        assertEquals(listOf(1, 2, 3), fields(token).keys.toList())
        assertEquals(listOf(1, 2, 3), fields(AuthenticationResult(token, "https://oidc.example.test", exception)).keys.toList())
    }

    @Test
    fun `a failure becomes the parcel Messages reads`() {
        val failure = TemporaryTokenFailure(51507, 403, "60", "Entitlement server answered HTTP 403", "forbidden", TemporaryTokenFlow.STAGE_AUTHENTICATION)
        val parcel = failure.toParcel()
        assertEquals(51507, parcel.errorCode)
        assertEquals(403, parcel.httpStatusCode)
        assertEquals("60", parcel.retryAfter)
        assertEquals("forbidden", parcel.errorHttpBody)
        assertEquals(AuthenticationException.STAGE_AUTHENTICATION, parcel.stage)
    }
}
