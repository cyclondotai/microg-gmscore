/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.contactkeys

import android.os.Parcel
import com.google.android.gms.common.api.ApiMetadata
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.data.DataHolder
import com.google.android.gms.contactkeys.E2eeAccountKeyInfo
import com.google.android.gms.contactkeys.internal.IContactKeyCallback
import com.google.android.gms.contactkeys.internal.IContactKeyIntCallback
import com.google.android.gms.contactkeys.internal.IContactKeyIntentCallback
import com.google.android.gms.contactkeys.internal.IContactKeyService
import com.google.android.gms.contactkeys.internal.IContactKeyStatusCallback
import com.google.android.gms.contactkeys.internal.IContactKeysDataHolderCallback
import com.google.android.gms.contactkeys.internal.IOnAccountContactKeysUpdatedListener
import com.google.android.gms.contactkeys.internal.ISelfKeyCallback
import com.google.android.gms.contactkeys.internal.ISelfKeysCallback
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Calls go through parcels at the transaction codes Google Messages uses, and so do their answers, except DataHolder
 * tables: Robolectric's native CursorWindow cannot be written to a parcel (it crashes the JVM), so table callbacks are
 * answered in-process and updateAllE2eeAccountKeys, whose argument is a table, is called directly.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class ContactKeyBinderTest {
    private var time = 1_000L
    private val database = memoryDatabase()
    private val store = ContactKeyStore(database) { time }

    private val tables = mutableListOf<DataHolder>()

    @After
    fun close() {
        tables.forEach { it.close() } // the client closes each table after reading it
        database.close()
    }
    private val listeners = AccountKeyListeners(store)
    private val messagesImpl = ContactKeyServiceImpl(store, listeners, MESSAGES, mayActForOtherOwners = false, screens())
    private val messagesTap = TapBinder(messagesImpl)
    private val messages = IContactKeyService.Stub.asInterface(messagesTap)
    private val otherApp = IContactKeyService.Stub.asInterface(TapBinder(ContactKeyServiceImpl(store, listeners, OTHER_APP, false, screens())))
    private val keyVerifier = IContactKeyService.Stub.asInterface(TapBinder(ContactKeyServiceImpl(store, listeners, "com.google.android.contactkeys", true, screens())))

    private fun status(call: (IContactKeyStatusCallback) -> Unit): Status =
        StatusCallback().also { call(IContactKeyStatusCallback.Stub.asInterface(TapBinder(it))) }.results.single()

    private fun table(call: (IContactKeysDataHolderCallback) -> Unit) =
        DataHolderCallback().also(call).results.single().also { (_, holder) -> holder?.let(tables::add) }

    private fun selfKeys(call: (ISelfKeysCallback) -> Unit) =
        SelfKeysCallback().also { call(ISelfKeysCallback.Stub.asInterface(TapBinder(it))) }.results.single()

    @Test
    fun selfKeyFlowOfMessages() {
        assertTrue(status { messages.updateOrInsertE2eeSelfKey(it, DEVICE, ALICE, key(1, 2, 3)) }.isSuccess)
        val (ownStatus, own) = selfKeys { messages.getOwnerE2eeSelfKeys(it) }
        assertTrue(ownStatus.isSuccess)
        own!!.selfKeys.single().let {
            assertEquals(DEVICE, it.deviceId)
            assertEquals(ALICE, it.accountId)
            assertEquals(MESSAGES, it.ownerPackageName)
            assertArrayEquals(key(1, 2, 3), it.keyValue)
        }
        val single = SelfKeyCallback().also { messages.getE2eeSelfKey(ISelfKeyCallback.Stub.asInterface(TapBinder(it)), DEVICE, ALICE) }.results.single()
        assertArrayEquals(key(1, 2, 3), single.second!!.keyValue)

        assertTrue(status { messages.removeE2eeSelfKey(it, DEVICE, ALICE) }.isSuccess)
        assertTrue(selfKeys { messages.getOwnerE2eeSelfKeys(it) }.second!!.selfKeys.isEmpty())
        assertEquals(listOf(8, 5, 3, 16, 5), messagesTap.codes)
    }

    @Test
    fun aMissingSelfKeyIsSuccessWithoutAKey() {
        val result = SelfKeyCallback().also { messages.getE2eeSelfKey(ISelfKeyCallback.Stub.asInterface(TapBinder(it)), DEVICE, ALICE) }.results.single()
        assertTrue(result.first.isSuccess)
        assertNull(result.second)
    }

    @Test
    fun allSelfKeysIncludeOtherApps() {
        status { messages.updateOrInsertE2eeSelfKey(it, DEVICE, ALICE, key(1)) }
        status { otherApp.updateOrInsertE2eeSelfKey(it, "chat", ALICE, key(2)) }
        assertEquals(2, selfKeys { messages.getAllE2eeSelfKeys(it) }.second!!.selfKeys.size)
        assertEquals(1, selfKeys { otherApp.getOwnerE2eeSelfKeys(it) }.second!!.selfKeys.size)
    }

    @Test
    fun perAccountSyncOfMessages() {
        // Messages: getE2eeAccountKeysForAccount(V2) → remove orphans → updateOrInsertE2eeContactKeyWithContactInfos.
        assertTrue(table { messages.getE2eeAccountKeysForAccountV2(it, ALICE) }.second!!.readAccountKeys().isEmpty())
        assertTrue(status { messages.updateOrInsertE2eeContactKeyWithContactInfos(it, DEVICE, ALICE, key(1), mutableListOf(contact("lk1", "Alice", ALICE))) }.isSuccess)

        val (status, holder) = table { messages.getE2eeAccountKeysForAccountV2(it, ALICE) }
        assertTrue(status.isSuccess)
        holder!!.readAccountKeys().single().let {
            assertEquals(ALICE, it.accountId)
            assertEquals(MESSAGES, it.ownerPackageName)
            assertEquals(listOf("lk1"), it.contactInfos.map { c -> c.lookupKey })
        }
        assertEquals(1, table { messages.getE2eeAccountKeysForAccount(it, ALICE) }.second!!.readAccountKeys().size)
        assertTrue(table { messages.getE2eeAccountKeysForAccountV2(it, BOB) }.second!!.readAccountKeys().isEmpty())

        assertTrue(status { messages.removeE2eeAccountContactKey(it, DEVICE, ALICE) }.isSuccess)
        assertTrue(table { messages.getAllOwnerE2eeAccountContactKeysV2(it) }.second!!.readAccountKeys().isEmpty())
        assertEquals(listOf(34, 26, 34, 29, 34, 28, 33), messagesTap.codes)
    }

    @Test
    fun perContactSyncOfMessages() {
        assertTrue(status { messages.updateOrInsertE2eeContactKey(it, "lk1", DEVICE, ALICE, key(1), "Alice", ALICE, null) }.isSuccess)
        val own = table { messages.getOwnerE2eeContactKeysWithDataHolder(it, "lk1") }.second!!.readContactKeys().single()
        assertEquals("Alice", own.displayName)
        assertArrayEquals(key(1), own.keyValue)

        val single = ContactKeyCallback().also { messages.getE2eeContactKey(IContactKeyCallback.Stub.asInterface(TapBinder(it)), "lk1", DEVICE, ALICE) }.results.single()
        assertEquals(ALICE, single.second!!.phoneNumber)

        assertTrue(status { messages.removeE2eeContactKey(it, "lk1", DEVICE, ALICE) }.isSuccess)
        assertTrue(status { messages.removeE2eeContactKey(it, "lk1", DEVICE, ALICE) }.isSuccess) // removing again is fine
        assertTrue(table { messages.getAllOwnerE2eeContactKeysWithDataHolder(it) }.second!!.readContactKeys().isEmpty())
        assertEquals(listOf(7, 24, 4, 15, 15, 25), messagesTap.codes)
    }

    @Test
    fun allContactKeysOfAContactIncludeOtherApps() {
        status { messages.updateOrInsertE2eeContactKey(it, "lk1", DEVICE, ALICE, key(1), null, null, null) }
        status { otherApp.updateOrInsertE2eeContactKey(it, "lk1", "chat", ALICE, key(2), null, null, null) }
        assertEquals(listOf(MESSAGES, OTHER_APP), table { messages.getAllE2eeContactKeysWithDataHolder(it, "lk1") }.second!!.readContactKeys().map { it.ownerPackageName })
        assertEquals(1, table { otherApp.getOwnerE2eeContactKeysWithDataHolder(it, "lk1") }.second!!.readContactKeys().size)
    }

    @Test
    fun bulkSyncOfMessages() {
        val infos = listOf(E2eeAccountKeyInfo(DEVICE, ALICE, key(1), listOf(contact("lk1"))), E2eeAccountKeyInfo(DEVICE, BOB, key(2), emptyList()))
        assertTrue(status { messagesImpl.updateAllE2eeAccountKeys(it, ContactKeyDataHolders.accountKeyInfos(infos)) }.isSuccess)
        val keys = table { messages.getAllOwnerE2eeAccountContactKeys(it) }.second!!.readAccountKeys()
        assertEquals(listOf(ALICE, BOB), keys.map { it.accountId })
        assertEquals(listOf(27), messagesTap.codes)
    }

    @Test
    fun bulkSyncWithAnInvalidKeyStoresNothing() {
        val infos = listOf(E2eeAccountKeyInfo(DEVICE, ALICE, key(1), emptyList()), E2eeAccountKeyInfo(DEVICE, BOB, ByteArray(0), emptyList()))
        assertEquals(CommonStatusCodes.DEVELOPER_ERROR, status { messagesImpl.updateAllE2eeAccountKeys(it, ContactKeyDataHolders.accountKeyInfos(infos)) }.statusCode)
        assertTrue(store.accountKeys(MESSAGES).isEmpty())
    }

    @Test
    fun verificationStatesAreSetOnTheCallersKeys() {
        status { messages.updateOrInsertE2eeContactKeyWithContactInfos(it, DEVICE, ALICE, key(1), mutableListOf(contact("lk1"))) }
        assertTrue(status { messages.updateE2eeContactKeyLocalVerificationState(it, DEVICE, ALICE, 2) }.isSuccess)
        assertTrue(status { messages.updateE2eeContactKeyRemoteVerificationState(it, DEVICE, ALICE, 1) }.isSuccess)
        store.accountKeys(MESSAGES).single().let {
            assertEquals(2, it.localVerificationState)
            assertEquals(1, it.remoteVerificationState)
        }
        assertEquals(CommonStatusCodes.ERROR, status { otherApp.updateE2eeContactKeyLocalVerificationState(it, DEVICE, ALICE, 2) }.statusCode)

        status { messages.updateOrInsertE2eeSelfKey(it, DEVICE, BOB, key(3)) }
        assertTrue(status { messages.updateE2eeSelfKeyRemoteVerificationState(it, DEVICE, BOB, 2) }.isSuccess)
        assertEquals(2, store.selfKeys(MESSAGES).single().remoteVerificationState)
    }

    @Test
    fun onlyTrustedCallersChangeAnotherAppsVerificationStates() {
        status { messages.updateOrInsertE2eeContactKeyWithContactInfos(it, DEVICE, ALICE, key(1), mutableListOf(contact("lk1"))) }
        status { messages.updateOrInsertE2eeSelfKey(it, DEVICE, ALICE, key(2)) }

        assertEquals(CommonStatusCodes.DEVELOPER_ERROR, status { otherApp.updateE2eeContactKeyLocalVerificationStateForPackage(it, DEVICE, ALICE, MESSAGES, 2) }.statusCode)
        assertEquals(CommonStatusCodes.DEVELOPER_ERROR, status { otherApp.updateE2eeSelfKeyRemoteVerificationStateForPackage(it, DEVICE, ALICE, MESSAGES, 2) }.statusCode)
        assertEquals(0, store.accountKeys(MESSAGES).single().localVerificationState)

        assertTrue(status { keyVerifier.updateE2eeContactKeyLocalVerificationStateForPackage(it, DEVICE, ALICE, MESSAGES, 2) }.isSuccess)
        assertTrue(status { keyVerifier.updateE2eeContactKeyRemoteVerificationStateForPackage(it, DEVICE, ALICE, MESSAGES, 1) }.isSuccess)
        assertTrue(status { keyVerifier.updateE2eeSelfKeyRemoteVerificationStateForPackage(it, DEVICE, ALICE, MESSAGES, 2) }.isSuccess)
        assertTrue("an app may name itself", status { messages.updateE2eeContactKeyLocalVerificationStateForPackage(it, DEVICE, ALICE, MESSAGES, 1) }.isSuccess)
        store.accountKeys(MESSAGES).single().let {
            assertEquals(1, it.localVerificationState)
            assertEquals(1, it.remoteVerificationState)
        }
        assertEquals(2, store.selfKeys(MESSAGES).single().remoteVerificationState)
    }

    @Test
    fun badRequestsAreDeveloperErrors() {
        val tooLarge = ByteArray(ContactKeyServiceImpl.MAX_KEY_SIZE_BYTES + 1)
        assertEquals(10, status { messages.updateOrInsertE2eeSelfKey(it, null, ALICE, key(1)) }.statusCode)
        assertTrue("empty deviceId is valid (Messages sends empty deviceId for self keys)", status { messages.updateOrInsertE2eeSelfKey(it, "", ALICE, key(1)) }.isSuccess)
        assertEquals("", selfKeys { messages.getOwnerE2eeSelfKeys(it) }.second!!.selfKeys.single().deviceId)
        assertTrue(status { messages.removeE2eeSelfKey(it, "", ALICE) }.isSuccess)
        assertEquals(10, status { messages.updateOrInsertE2eeSelfKey(it, DEVICE, null, key(1)) }.statusCode)
        assertEquals(10, status { messages.updateOrInsertE2eeSelfKey(it, DEVICE, ALICE, tooLarge) }.statusCode)
        assertEquals(10, status { messages.updateOrInsertE2eeContactKey(it, null, DEVICE, ALICE, key(1), null, null, null) }.statusCode)
        assertEquals(10, status { messages.updateOrInsertE2eeContactKeyWithContactInfos(it, DEVICE, ALICE, key(1), mutableListOf(contact(""))) }.statusCode)
        assertEquals(10, status { messages.updateE2eeContactKeyLocalVerificationState(it, DEVICE, ALICE, 3) }.statusCode)
        assertEquals(10, status { messages.registerAccountContactKeysListener(it, mutableListOf(ALICE), null, ApiMetadata.DEFAULT) }.statusCode)
        assertTrue(status { messages.updateOrInsertE2eeSelfKey(it, DEVICE, ALICE, ByteArray(ContactKeyServiceImpl.MAX_KEY_SIZE_BYTES)) }.isSuccess)
    }

    @Test
    fun failuresStillCarryTheObjectsClientsRead() {
        val (status, holder) = table { messages.getOwnerE2eeContactKeysWithDataHolder(it, "") }
        assertEquals(10, status.statusCode)
        assertNotNull(holder)
        assertEquals(0, holder!!.count)
        assertNotNull(table { messages.getE2eeAccountKeysForAccountV2(it, null) }.second)
    }

    @Test
    fun screensAnswerWithTheirIntents() {
        val results = IntentCallback().also {
            val callback = IContactKeyIntentCallback.Stub.asInterface(TapBinder(it))
            messages.getScanQrCodeIntent(callback, "lk1", false)
            messages.getShowQrCodeIntent(callback, null, true)
            messages.getScanQrCodeIntentForAccount(callback, MESSAGES, ALICE)
            messages.getOnboardingIntent(callback, "scan", "lk1", MESSAGES)
        }.results
        assertEquals(4, results.size)
        results.forEach { (status, intent) ->
            assertTrue(status.isSuccess)
            assertNotNull(intent)
        }
        val intents = results.map { shadowOf(it.second).savedIntent }
        assertEquals(ScanQrCodeActivity::class.java.name, intents[0].component?.className)
        assertEquals("lk1", intents[0].data?.getQueryParameter("lookupKey"))
        assertEquals(ShowQrCodeActivity::class.java.name, intents[1].component?.className)
        assertEquals(MESSAGES, intents[1].data?.getQueryParameter("packageName")) // the caller's keys first
        assertTrue(intents[1].getBooleanExtra("skipOnboarding", false))
        assertEquals(ScanQrCodeActivity::class.java.name, intents[2].component?.className)
        assertEquals(ALICE, intents[2].data?.getQueryParameter("account"))
        assertEquals(KeyVerifierOnboardingActivity::class.java.name, intents[3].component?.className)
        assertEquals("scan", intents[3].data?.getQueryParameter("nextActivity"))
        intents.forEach { assertEquals(MESSAGES, it.getStringExtra("callingPackage")) }
    }

    @Test
    fun onboardingToAnUnknownScreenIsADeveloperError() {
        val (status, intent) = IntentCallback().also {
            messages.getOnboardingIntent(IContactKeyIntentCallback.Stub.asInterface(TapBinder(it)), "settings", null, null)
        }.results.single()
        assertEquals(CommonStatusCodes.DEVELOPER_ERROR, status.statusCode)
        assertNotNull(intent) // clients read it even from a failure
    }

    @Test
    fun settingsAnswers() {
        val size = IntCallback().also { messages.getMaxKeySizeBytes(IContactKeyIntCallback.Stub.asInterface(TapBinder(it))) }.results.single()
        assertEquals(5000, size.second)
        assertTrue(status { messages.isEnabled(it) }.isSuccess)
        assertEquals(listOf(17, 22), messagesTap.codes)
    }

    @Test
    fun listenersGetTheirAccountsKeysNowAndAfterEachChange() {
        status { messages.updateOrInsertE2eeContactKeyWithContactInfos(it, DEVICE, ALICE, key(1), mutableListOf(contact("lk1"))) }
        val listener = RecordingListener()
        val proxy = IOnAccountContactKeysUpdatedListener.Stub.asInterface(TapBinder(listener))
        assertTrue(status { messages.registerAccountContactKeysListener(it, mutableListOf(ALICE), proxy, ApiMetadata.DEFAULT) }.isSuccess)
        assertEquals(listOf(listOf(ALICE)), listener.updates.map { u -> u.map { it.accountId } })

        status { messages.updateE2eeContactKeyLocalVerificationState(it, DEVICE, ALICE, 2) }
        assertEquals(2, listener.updates.last().single().localVerificationState)

        status { messages.updateOrInsertE2eeContactKeyWithContactInfos(it, DEVICE, BOB, key(2), mutableListOf(contact("lk2"))) }
        status { otherApp.updateOrInsertE2eeContactKeyWithContactInfos(it, DEVICE, ALICE, key(3), mutableListOf(contact("lk1"))) }
        status { messages.updateOrInsertE2eeContactKeyWithContactInfos(it, DEVICE, ALICE, key(1), mutableListOf(contact("lk1"))) } // no change
        assertEquals("other accounts, other apps and no-ops are not reported", 2, listener.updates.size)

        status { messages.removeE2eeAccountContactKey(it, DEVICE, ALICE) }
        assertTrue(listener.updates.last().isEmpty())
        assertEquals(3, listener.updates.size)
    }

    @Test
    fun failingListenersAreDropped() {
        status { messages.registerAccountContactKeysListener(it, mutableListOf(ALICE), RecordingListener(failing = true), ApiMetadata.DEFAULT) }
        assertEquals(0, listeners.size)
        repeat(AccountKeyListeners.MAX_PER_OWNER + 3) {
            status { messages.registerAccountContactKeysListener(it, mutableListOf(ALICE), RecordingListener(), ApiMetadata.DEFAULT) }
        }
        assertEquals(AccountKeyListeners.MAX_PER_OWNER, listeners.size)
    }

    @Test
    fun registeringTheSameListenerAgainReplacesIt() {
        val listener = RecordingListener()
        status { messages.registerAccountContactKeysListener(it, mutableListOf(ALICE), listener, ApiMetadata.DEFAULT) }
        status { messages.registerAccountContactKeysListener(it, mutableListOf(BOB), listener, ApiMetadata.DEFAULT) }
        assertEquals(1, listeners.size)
        status { messages.updateOrInsertE2eeContactKeyWithContactInfos(it, DEVICE, ALICE, key(1), mutableListOf(contact("lk1"))) }
        assertEquals(2, listener.updates.size) // the two registrations only
    }

    @Test
    fun unusedCodesAreNotHandled() {
        val impl = ContactKeyServiceImpl(store, listeners, MESSAGES, false, screens())
        for (code in listOf(2, 6, 21, 35)) {
            val data = Parcel.obtain()
            try {
                data.writeInterfaceToken("com.google.android.gms.contactkeys.internal.IContactKeyService")
                data.setDataPosition(0)
                assertFalse(impl.transact(code, data, null, 0))
            } finally {
                data.recycle()
            }
        }
    }

    @Test
    fun featuresAreTheOnesImplemented() {
        assertEquals(
            setOf(
                "contact_key", "account_contact_keys", "account_contact_keys_v2", "register_account_contact_keys_listener", "update_all_account_keys",
                "get_account_intent",
            ),
            CONTACT_KEY_FEATURES.map { it.name }.toSet()
        )
        assertTrue(CONTACT_KEY_FEATURES.all { it.version == 1L })
    }
}
