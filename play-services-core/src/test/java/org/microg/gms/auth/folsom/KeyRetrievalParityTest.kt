/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.auth.folsom

import android.accounts.Account
import android.accounts.AccountManager
import android.content.Intent
import com.google.android.gms.common.api.CommonStatusCodes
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
import java.io.IOException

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
