/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.auth.folsom

import android.accounts.Account
import android.accounts.AccountManager
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.os.Binder
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.Process
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.google.android.gms.auth.folsom.internal.IBooleanCallback
import com.google.android.gms.auth.folsom.internal.IByteArrayCallback
import com.google.android.gms.auth.folsom.internal.IByteArrayListCallback
import com.google.android.gms.auth.folsom.internal.IKeyRetrievalCallback
import com.google.android.gms.auth.folsom.internal.IKeyRetrievalConsentCallback
import com.google.android.gms.auth.folsom.internal.IKeyRetrievalSyncStatusCallback
import com.google.android.gms.auth.folsom.internal.IProductKeyCallback
import com.google.android.gms.auth.folsom.internal.IRecoveryResultCallback
import com.google.android.gms.auth.folsom.internal.ISecurityDomainMembersCallback
import com.google.android.gms.auth.folsom.internal.ISharedKeyCallback
import com.google.android.gms.auth.folsom.internal.IStringListCallback
import com.google.android.gms.common.api.ApiMetadata
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.api.internal.IStatusCallback
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.Feature
import com.squareup.wire.GrpcException
import com.squareup.wire.GrpcStatus
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.auth.folsom.ui.GenericActivity
import org.microg.gms.common.negotiatedFeatures
import org.microg.gms.passwords.VaultLockedException
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking

/** KeyRetrievalService (service 172) answers as GMS 26.45.31 does. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class KeyRetrievalParityTest {
    @Test fun productDetailsAreTheProto3DomainState() {
        assertArrayEquals(byteArrayOf(), productDetails(null))
        assertArrayEquals(byteArrayOf(), productDetails(SecurityDomainState()))
        assertArrayEquals("degraded=false keeps the empty marker", byteArrayOf(0x0a, 0x00),
            productDetails(SecurityDomainState(degraded = DegradedState(isDegraded = false))))
        assertArrayEquals(byteArrayOf(0x0a, 0x00), productDetails(SecurityDomainState(degraded = DegradedState())))
        assertArrayEquals(byteArrayOf(0x0a, 0x02, 0x08, 0x01), productDetails(SecurityDomainState(degraded = DegradedState(isDegraded = true))))
        assertArrayEquals(byteArrayOf(0x0a, 0x02, 0x08, 0x01, 0x18, 0x02),
            productDetails(SecurityDomainState(degraded = DegradedState(isDegraded = true), stateEnum = 2)))
        assertArrayEquals(byteArrayOf(0x18, 0x96.toByte(), 0x01), productDetails(SecurityDomainState(stateEnum = 150)))
    }

    @Test fun productDetailsFailuresAnswerNoBytes() = runBlocking {
        assertArrayEquals(byteArrayOf(0x18, 0x02), productDetailsOrEmpty { byteArrayOf(0x18, 0x02) })
        assertArrayEquals("a failed domain refresh", byteArrayOf(), productDetailsOrEmpty { throw IOException() })
        assertArrayEquals("an account check failing after the read releases nothing", byteArrayOf(), productDetailsOrEmpty {
            byteArrayOf(0x18, 0x02).also { throw SecurityException("Recovery account changed") }
        })
    }

    /** Every Folsom callback proxy in GMS 26.45.31 (atra, atrg, atrj, atrp, ...) calls transactOneway. */
    @Test fun folsomCallbacksAreOneway() {
        class Recording : Binder() {
            val flags = ArrayList<Int>()
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean { this.flags.add(flags); return true }
        }
        val calls: List<Pair<String, (IBinder) -> Unit>> = listOf(
            "IBooleanCallback" to { b -> IBooleanCallback.Stub.asInterface(b).onResult(Status.SUCCESS, true) },
            "IByteArrayCallback" to { b -> IByteArrayCallback.Stub.asInterface(b).onResult(Status.SUCCESS, byteArrayOf(1), ApiMetadata.DEFAULT) },
            "IByteArrayListCallback" to { b -> IByteArrayListCallback.Stub.asInterface(b).onResult(Status.SUCCESS, null) },
            "IKeyRetrievalCallback" to { b -> IKeyRetrievalCallback.Stub.asInterface(b).onResult(Status.SUCCESS) },
            "IKeyRetrievalConsentCallback" to { b -> IKeyRetrievalConsentCallback.Stub.asInterface(b).onResult(Status.SUCCESS, true) },
            "IKeyRetrievalSyncStatusCallback" to { b -> IKeyRetrievalSyncStatusCallback.Stub.asInterface(b).onResult(Status.SUCCESS, 3) },
            "IProductKeyCallback" to { b -> IProductKeyCallback.Stub.asInterface(b).onResult(Status.SUCCESS, null, ApiMetadata.DEFAULT) },
            "IRecoveryResultCallback" to { b -> IRecoveryResultCallback.Stub.asInterface(b).onResult(Status.SUCCESS, null) },
            "ISecurityDomainMembersCallback" to { b -> ISecurityDomainMembersCallback.Stub.asInterface(b).onResult(Status.SUCCESS, null, ApiMetadata.DEFAULT) },
            "ISharedKeyCallback" to { b -> ISharedKeyCallback.Stub.asInterface(b).onResult(Status.SUCCESS, null) },
            "IStringListCallback" to { b -> IStringListCallback.Stub.asInterface(b).onResult(Status.SUCCESS, arrayOf("chromesync")) },
        )
        for ((name, call) in calls) {
            val binder = Recording()
            call(binder)
            assertEquals(name, IBinder.FLAG_ONEWAY, binder.flags.single() and IBinder.FLAG_ONEWAY)
        }
    }

    private class TestOwner : LifecycleOwner {
        val registry = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
        override val lifecycle: Lifecycle get() = registry
    }
    private val owner = TestOwner()

    /** A same-UID caller's connection for [domain], bound to an account whose Gaia ID [current] reports. */
    private fun connection(domain: String, current: () -> String? = { "1234" }): KeyRetrievalServiceImpl {
        val context = RuntimeEnvironment.getApplication()
        val caller = "org.microg.folsom.testcaller"
        shadowOf(context.packageManager).installPackage(PackageInfo().apply {
            packageName = caller
            applicationInfo = ApplicationInfo().apply { packageName = caller; uid = Process.myUid() }
            signingInfo = SigningInfo().also { shadowOf(it).setSignatures(arrayOf(Signature("abcdef01"))) }
        })
        ShadowBinder.setCallingUid(Process.myUid())
        val identity = FolsomAndroidAdmission.identity(context, caller) ?: throw AssertionError("caller identity")
        return KeyRetrievalServiceImpl(context, owner.lifecycle, domain, "session", false, caller,
            FolsomCallerAdmission(identity, domain, Process.myUid()), FolsomAccountFence("owner@example.com", "1234", current))
    }

    private fun statusOf(call: (IStatusCallback) -> Unit): Status {
        val result = LinkedBlockingQueue<Status>()
        call(object : IStatusCallback.Stub() { override fun onResult(status: Status?) { result.add(status!!) } })
        return result.poll(10, TimeUnit.SECONDS) ?: throw AssertionError("no result")
    }

    /** GMS JoinSecurityDomainOperation answers a screen-lock member of hw_protected without joining anything. */
    @Test fun screenLockMemberOfHwProtectedIsANoOpThroughTheService() {
        // Not a valid SecureBox key, and no account to sign in with: only the no-op can succeed.
        val hw = statusOf { connection("hw_protected").joinSecurityDomain(it, "owner@example.com", byteArrayOf(1, 2, 3), 3, null) }
        assertEquals(CommonStatusCodes.SUCCESS, hw.statusCode)
        val chrome = statusOf { connection("chromesync").joinSecurityDomain(it, "owner@example.com", byteArrayOf(1, 2, 3), 3, null) }
        assertEquals("type 3 is a no-op for hw_protected only", CommonStatusCodes.INTERNAL_ERROR, chrome.statusCode)
    }

    private fun productDetailsOf(service: KeyRetrievalServiceImpl): Pair<Status, ByteArray> {
        val result = LinkedBlockingQueue<Pair<Status, ByteArray>>()
        service.getProductDetails(object : IByteArrayCallback.Stub() {
            override fun onResult(status: Status?, bytes: ByteArray?, metadata: ApiMetadata?) { result.add(status!! to bytes!!) }
        }, "owner@example.com", null)
        return result.poll(10, TimeUnit.SECONDS) ?: throw AssertionError("no result")
    }

    /** GMS GetProductDetails (atvl) answers SUCCESS with no bytes when the domain can't be read. */
    @Test fun productDetailsAnswerSuccessWithoutBytesWhenTheDomainCantBeRead() {
        // No account to sign in with, so the domain refresh fails.
        val (failed, bytes) = productDetailsOf(connection("chromesync"))
        assertEquals(CommonStatusCodes.SUCCESS, failed.statusCode); assertArrayEquals(byteArrayOf(), bytes)
        // The account changes once the read runs off the binder thread.
        val main = Looper.getMainLooper().thread
        val (changed, none) = productDetailsOf(connection("chromesync") { if (Thread.currentThread() == main) "1234" else null })
        assertEquals(CommonStatusCodes.SUCCESS, changed.statusCode); assertArrayEquals(byteArrayOf(), none)
    }

    @Test fun keyMaterialWithoutKeysFollowsTheDomainState() {
        assertEquals(38503, noKeysStatus(DomainStatus.NO_KEYS, null).statusCode)
        assertEquals("Empty domain", noKeysStatus(DomainStatus.NO_KEYS, null).statusMessage)
        assertEquals(38502, noKeysStatus(DomainStatus.NOT_RECOVERABLE, null).statusCode)
        assertEquals("Domain is not retrievable", noKeysStatus(DomainStatus.NOT_RECOVERABLE, null).statusMessage)
        for (state in listOf(DomainStatus.RECOVERABLE, DomainStatus.UNKNOWN, DomainStatus.PENDING_RECOVERY)) {
            assertEquals(38500, noKeysStatus(state, null).statusCode)
            assertEquals("No shared keys available", noKeysStatus(state, null).statusMessage)
        }
    }

    @Test fun joinFailuresMapLikeGms() {
        assertEquals(CommonStatusCodes.NETWORK_ERROR, joinFailureStatus(IOException()).statusCode)
        assertEquals(CommonStatusCodes.NETWORK_ERROR, joinFailureStatus(GrpcException(GrpcStatus.UNAVAILABLE, null, null)).statusCode)
        assertEquals(CommonStatusCodes.NETWORK_ERROR, joinFailureStatus(GrpcException(GrpcStatus.DEADLINE_EXCEEDED, null, null)).statusCode)
        assertEquals(CommonStatusCodes.INTERNAL_ERROR, joinFailureStatus(GrpcException(GrpcStatus.INVALID_ARGUMENT, null, null)).statusCode)
        assertEquals(CommonStatusCodes.INTERNAL_ERROR, joinFailureStatus(GrpcException(GrpcStatus.PERMISSION_DENIED, null, null)).statusCode)
        assertEquals(38500, joinFailureStatus(VaultLockedException()).statusCode)
        assertEquals(CommonStatusCodes.INTERNAL_ERROR, joinFailureStatus(IllegalStateException()).statusCode)
        assertEquals("Can't join security domain.", joinFailureStatus(IllegalStateException()).statusMessage)
    }

    @Test fun featuresAreTheRequestedModuleFeatures() {
        val all = GetServiceRequest(172).negotiatedFeatures(FOLSOM_SUPPORTED_FEATURES)
        assertEquals(FOLSOM_SUPPORTED_FEATURES.map { it.name }, all.map { it.name })
        assertTrue(all.any { it.name == "recoverability_fix" && it.version == 2L })
        val requested = GetServiceRequest(172).apply {
            apiFeatures = arrayOf(Feature("recoverability_fix", 2), Feature("key_retrieval", 2), Feature("get_domain_epochs", 1))
        }.negotiatedFeatures(FOLSOM_SUPPORTED_FEATURES)
        assertEquals(listOf("key_retrieval", "recoverability_fix"), requested.map { it.name })
    }

    private fun addAccount(): Account {
        val account = Account("owner@example.com", "com.google")
        val manager = AccountManager.get(RuntimeEnvironment.getApplication())
        shadowOf(manager).addAccount(account)
        manager.setUserData(account, "GoogleUserId", "1234")
        return account
    }

    private fun intentOf(pending: android.app.PendingIntent): Intent = shadowOf(pending).savedIntent

    @Test fun recoveryTicketsCarryTheGmsExtrasPerOperation() {
        val context = RuntimeEnvironment.getApplication()
        val account = addAccount()
        val retrieval = intentOf(context.recoveryPendingIntent(account.name, "chromesync", 1, "s1", offerReset = true))
        assertEquals(1, retrieval.getIntExtra(GenericActivity.EXTRA_OPERATION, 0))
        assertTrue(retrieval.getBooleanExtra(GenericActivity.EXTRA_OFFER_RESET, false))
        assertEquals("1234", retrieval.getStringExtra(GenericActivity.EXTRA_ACCOUNT_ID))
        assertEquals("chromesync", retrieval.getStringExtra(GenericActivity.EXTRA_SECURITY_DOMAIN))

        val fix = intentOf(context.recoveryPendingIntent(account.name, "chromesync", 2, "s2", localKeyAvailable = true))
        assertTrue(fix.getBooleanExtra(GenericActivity.EXTRA_LOCAL_KEY_AVAILABLE, false))
        assertFalse(fix.hasExtra(GenericActivity.EXTRA_OFFER_RESET))

        val enroll = intentOf(context.recoveryPendingIntent(account.name, "chromesync", 4, "s3", inlineLskfConsentPossible = true,
            utmSource = "chrome", utmMedium = "settings", utmCampaign = "enroll"))
        assertTrue(enroll.getBooleanExtra(GenericActivity.EXTRA_INLINE_LSKF_CONSENT, false))
        assertEquals("chrome", enroll.getStringExtra(GenericActivity.EXTRA_UTM_SOURCE))
        assertEquals("settings", enroll.getStringExtra(GenericActivity.EXTRA_UTM_MEDIUM))
        assertEquals("enroll", enroll.getStringExtra(GenericActivity.EXTRA_UTM_CAMPAIGN))
        assertNotNull(enroll.data)
    }
}
