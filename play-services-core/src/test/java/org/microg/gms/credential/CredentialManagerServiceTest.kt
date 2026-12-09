/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.credential

import android.os.Binder
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.google.android.gms.common.Feature
import com.google.android.gms.common.api.ApiMetadata
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.api.internal.IStatusCallback
import com.google.android.gms.common.internal.GetServiceRequest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.common.negotiatedFeatures
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The first-party credential manager (service 196) settings and SMS OTP calls, as GMS 26.45.31 answers them. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class CredentialManagerServiceTest {
    private val descriptor = "com.google.android.gms.credential.manager.firstparty.internal.ICredentialManagerService"

    private fun service(): CredentialManagerServiceImpl {
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this)
            override val lifecycle: Lifecycle get() = registry
        }
        owner.registry.currentState = Lifecycle.State.RESUMED
        return CredentialManagerServiceImpl(RuntimeEnvironment.getApplication(), owner.registry)
    }

    /** A one-way callback that records its transaction and lets [read] parse the arguments after the token. */
    private class Callback(private val descriptor: String, private val read: Parcel.() -> Unit) : Binder() {
        var calls = 0
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            assertEquals(1, code)
            assertEquals("one-way, as Play services sends it", IBinder.FLAG_ONEWAY, flags and IBinder.FLAG_ONEWAY)
            data.enforceInterface(descriptor)
            data.read()
            calls++
            return true
        }
    }

    private fun CredentialManagerServiceImpl.call(code: Int, write: Parcel.() -> Unit) {
        val data = Parcel.obtain(); val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(descriptor)
            data.write()
            data.writeInt(1)
            ApiMetadata.DEFAULT.writeToParcel(data, 0)
            data.setDataPosition(0)
            transact(code, data, reply, 0)
            reply.readException()
        } finally { data.recycle(); reply.recycle() }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun Parcel.status(): Status? = if (readInt() != 0) Status.CREATOR.createFromParcel(this) else null

    private class Setting(var status: Status? = null, var value: ByteArray? = null)

    private fun CredentialManagerServiceImpl.get(key: String): Setting {
        val result = Setting()
        val callback = Callback("com.google.android.gms.credential.manager.common.ISettingsCallback") {
            result.status = status(); result.value = createByteArray()
            assertEquals("trailing ApiMetadata", 1, readInt())
        }
        call(2) { writeStrongBinder(callback); writeString(key) }
        assertEquals(1, callback.calls)
        return result
    }

    /** Play services' IStatusCallback (GMS 26.45.31 bsay): one-way transaction 1 with only the Status. */
    private fun statusCallback(onStatus: (Status?) -> Unit) = Callback("com.google.android.gms.common.api.internal.IStatusCallback") {
        onStatus(status())
        assertEquals("status-only parcel", 0, dataAvail())
    }

    private fun CredentialManagerServiceImpl.set(key: String?, value: ByteArray): Status? {
        var status: Status? = null
        val callback = statusCallback { status = it }
        call(3) { writeStrongBinder(callback); writeString(key); writeByteArray(value) }
        assertEquals(1, callback.calls)
        return status
    }

    private fun CredentialManagerServiceImpl.setReauthRequired(required: Boolean): Status? {
        var status: Status? = null
        val callback = statusCallback { status = it }
        call(5) { writeStrongBinder(callback); writeInt(if (required) 1 else 0) }
        assertEquals(1, callback.calls)
        return status
    }

    @Test fun settingsRoundTripAndPersistAcrossConnections() {
        val value = byteArrayOf(8, 1, 0x12, 2, 0x68, 0x69)
        assertEquals(0, service().set("passwords_leak_detection", value)?.statusCode)
        val read = service().get("passwords_leak_detection")
        assertEquals(0, read.status?.statusCode)
        assertArrayEquals(value, read.value)
        assertEquals(0, service().set("passwords_leak_detection", byteArrayOf())?.statusCode)
        assertArrayEquals(byteArrayOf(), service().get("passwords_leak_detection").value)
    }

    @Test fun aSettingWithoutKeyAnswersTheStorageErrorOneWay() {
        val status = service().set(null, byteArrayOf(1))
        assertEquals(CredentialManagerServiceImpl.STATUS_STORAGE_ERROR, status?.statusCode)
        assertEquals("Error while saving settings value in storage", status?.statusMessage)
    }

    @Test fun reauthBeforeAutofillingIsSavedAndAnsweredOneWay() {
        val context = RuntimeEnvironment.getApplication()
        assertEquals(0, service().setReauthRequired(true)?.statusCode)
        assertTrue(context.getSharedPreferences("credential_manager", 0).getBoolean("reauth_before_autofilling", false))
        assertEquals(0, service().setReauthRequired(false)?.statusCode)
        assertFalse(context.getSharedPreferences("credential_manager", 0).getBoolean("reauth_before_autofilling", true))
    }

    @Test fun aCallbackInThisProcessStillGetsItsStatus() {
        var status: Status? = null
        val local = object : IStatusCallback.Stub() {
            override fun onResult(result: Status?) { status = result }
        }
        local.onResultOneWay(Status(CredentialManagerServiceImpl.STATUS_STORAGE_ERROR, "x"))
        assertEquals(CredentialManagerServiceImpl.STATUS_STORAGE_ERROR, status?.statusCode)
    }

    @Test fun anUnsetSettingIsSuccessWithoutValue() {
        val read = service().get("never_written")
        assertEquals(0, read.status?.statusCode)
        assertNull(read.value)
    }

    @Test fun smsOtpRetrievalIsSwitchedOffLikeGms() {
        var status: Status? = null
        var code: String? = null
        val callback = Callback("com.google.android.gms.credential.manager.common.IStringCallback") {
            status = status(); code = readString()
            assertEquals("trailing ApiMetadata", 1, readInt())
        }
        service().call(6) { writeStrongBinder(callback) }
        assertEquals(1, callback.calls)
        assertEquals(0, status?.statusCode)
        assertEquals("SMS OTP retrieval disabled by feature flag.", status?.statusMessage)
        assertEquals("", code)
    }

    @Test fun featuresAreTheRequestedModuleFeatures() {
        val all = GetServiceRequest(196).negotiatedFeatures(CredentialManagerService.FEATURES)
        assertEquals(6, all.size)
        val chrome = GetServiceRequest(196).apply {
            apiFeatures = arrayOf(Feature("credential_manager_first_party_api", 1), Feature("credential_manager_retrieve_sms_otp", 1),
                Feature("not_offered", 1))
        }.negotiatedFeatures(CredentialManagerService.FEATURES)
        assertEquals(listOf("credential_manager_first_party_api", "credential_manager_retrieve_sms_otp"), chrome.map { it.name })
    }
}
