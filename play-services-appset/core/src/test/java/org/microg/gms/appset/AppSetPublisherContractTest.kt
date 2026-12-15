/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package org.microg.gms.appset

import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import com.google.android.gms.appset.AppSetIdInfo
import com.google.android.gms.appset.AppSetInfoParcel
import com.google.android.gms.appset.internal.IAppSetIdCallback
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.internal.ConnectionInfo
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.internal.IGmsCallbacks
import com.google.android.gms.common.internal.safeparcel.SafeParcelWriter
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.common.GmsService
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class AppSetPublisherContractTest {
    private val caller = "org.microg.test.publisher"

    // Google's sideloaded client sends an empty AppSetIdRequestParams. The
    // publisher is identified by the broker connection and the Binder caller.
    private fun query(client: IBinder): String {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        val ids = mutableListOf<String>()
        try {
            data.writeInterfaceToken("com.google.android.gms.appset.internal.IAppSetService")
            data.writeInt(1)
            SafeParcelWriter.finishObjectHeader(data, SafeParcelWriter.writeObjectHeader(data))
            val callback = object : IAppSetIdCallback.Stub() {
                override fun onAppSetInfo(status: Status, info: AppSetInfoParcel?) {
                    assertTrue(status.isSuccess)
                    assertEquals(AppSetIdInfo.SCOPE_APP, checkNotNull(info).scope)
                    ids += info.id
                }
            }
            data.writeStrongBinder(object : Binder() {
                override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                    assertEquals(1, code)
                    assertEquals(IBinder.FLAG_ONEWAY, flags)
                    return callback.transact(code, data, reply, flags)
                }
            })
            assertTrue(client.transact(1, data, reply, 0))
            reply.readException()
            assertEquals(0, reply.dataAvail())
            return ids.single().also { assertTrue(it.isNotBlank()) }
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    @Test fun aDifferentUidCannotUseThePublishersBinder() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val wrongOwner = AppSetServiceImpl(app, app.packageName, Binder.getCallingUid() + 1)
        var calls = 0
        wrongOwner.getAppSetIdInfo(null, object : IAppSetIdCallback.Stub() {
            override fun onAppSetInfo(status: Status, info: AppSetInfoParcel?) {
                assertEquals(43000, status.statusCode)
                assertNull(info)
                calls++
            }
        })
        assertEquals(1, calls)
    }

    @Test fun emptyPublisherRequestIsStableAcrossQueriesAndFreshBrokerConnections() {
        val controller = Robolectric.buildService(AppSetService::class.java).create()
        try {
            val service = controller.get()
            val uid = Binder.getCallingUid()
            val pm = shadowOf(service.packageManager)
            pm.installPackage(PackageInfo().apply {
                packageName = caller
                firstInstallTime = 1_700_000_000_000L
                applicationInfo = ApplicationInfo().apply { packageName = caller; this.uid = uid }
            })
            pm.setPackagesForUid(uid, caller)
            fun connect(): IBinder {
                lateinit var client: IBinder
                service.handleServiceRequest(object : IGmsCallbacks.Stub() {
                    override fun onPostInitComplete(status: Int, binder: IBinder?, params: Bundle?) = fail()
                    override fun onAccountValidationComplete(status: Int, params: Bundle?) = fail()
                    override fun onPostInitCompleteWithConnectionInfo(status: Int, binder: IBinder?, info: ConnectionInfo?) {
                        assertEquals(0, status)
                        assertTrue(info?.features.orEmpty().any { it.name == "app_set_id" && it.version == 1L })
                        client = checkNotNull(binder)
                    }
                }, GetServiceRequest(300).apply { packageName = caller }, GmsService.APP_SET_ID)
                return client
            }
            val first = connect()
            val id = query(first)
            assertTrue(id == query(first))
            assertTrue(id == query(connect()))
        } finally {
            controller.destroy()
        }
    }
}
