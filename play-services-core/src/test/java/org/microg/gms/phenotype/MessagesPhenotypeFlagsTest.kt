/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.phenotype

import android.content.Intent
import android.os.Binder
import android.os.Parcel
import com.google.android.gms.common.api.Status
import com.google.android.gms.phenotype.Configurations
import com.google.android.gms.phenotype.Flag
import com.google.android.gms.phenotype.internal.IPhenotypeCallbacks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class MessagesPhenotypeFlagsTest {
    private val messages = "com.google.android.apps.messaging"
    private val autoNamespace = "$messages.auto#$messages"

    private fun snapshot(namespace: String, token: String? = null): List<Flag> {
        var result: Configurations? = null
        val callback = IPhenotypeCallbacks.Stub.asInterface(object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                data.enforceInterface("com.google.android.gms.phenotype.internal.IPhenotypeCallbacks")
                assertEquals(4, code) // onConfiguration
                assertEquals(0, requireNotNull(data.readTypedObject(Status.CREATOR)).statusCode)
                result = data.readTypedObject(Configurations.CREATOR)
                return true
            }
        })
        PhenotypeServiceImpl(messages).getConfigurationSnapshotWithToken(callback, namespace, null, token)
        val config = requireNotNull(result)
        assertFalse(config.field5) // Full snapshot, including on refresh.
        return config.field4.flatMap { it.flags.toList() }
    }

    @Test
    fun pairingCanaryIsPresentOnFirstFetchAndRefreshOnlyInMessagesAuto() {
        for (token in listOf(null, "unknown")) {
            val flag = snapshot(autoNamespace, token).single { it.name == "45672842" }
            assertEquals(Flag.DATA_TYPE_BOOL, flag.dataType)
            assertTrue(flag.bool)
        }
        val main = snapshot("$messages#$messages")
        assertTrue(main.any { it.name == "bugle_phenotype__enable_penpal_conversation" && it.bool })
        assertFalse(main.any { it.name == "45672842" })
    }

    @Test
    fun existingInstallRefreshesTheAutoNamespaceAfterUpgradeAndBoot() {
        val app = RuntimeEnvironment.getApplication()
        for (action in listOf(Intent.ACTION_MY_PACKAGE_REPLACED, Intent.ACTION_BOOT_COMPLETED)) {
            shadowOf(app).clearBroadcastIntents()
            PhenotypeUpdateReceiver().onReceive(app, Intent(action))
            val update = shadowOf(app).broadcastIntents.single {
                it.action == "com.google.android.gms.phenotype.UPDATE" && it.`package` == messages
            }
            assertEquals(autoNamespace, update.getStringExtra("com.google.android.gms.phenotype.PACKAGE_NAME"))
            assertTrue(update.getBooleanExtra("com.google.android.gms.phenotype.URGENT", false))
        }
    }
}
