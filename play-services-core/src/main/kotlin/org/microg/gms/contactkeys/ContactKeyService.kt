/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.contactkeys

import android.app.PendingIntent
import android.os.Binder
import android.os.Parcel
import android.util.Log
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.Feature
import com.google.android.gms.common.api.ApiMetadata
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.data.DataHolder
import com.google.android.gms.common.internal.ConnectionInfo
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.internal.IGmsCallbacks
import com.google.android.gms.contactkeys.ContactInfoParcelable
import com.google.android.gms.contactkeys.E2eeSelfKeyListParcelable
import com.google.android.gms.contactkeys.internal.IContactKeyCallback
import com.google.android.gms.contactkeys.internal.IContactKeyIntCallback
import com.google.android.gms.contactkeys.internal.IContactKeyIntentCallback
import com.google.android.gms.contactkeys.internal.IContactKeyService
import com.google.android.gms.contactkeys.internal.IContactKeyStatusCallback
import com.google.android.gms.contactkeys.internal.IContactKeysDataHolderCallback
import com.google.android.gms.contactkeys.internal.IOnAccountContactKeysUpdatedListener
import com.google.android.gms.contactkeys.internal.ISelfKeyCallback
import com.google.android.gms.contactkeys.internal.ISelfKeysCallback
import org.microg.gms.BaseService
import org.microg.gms.common.GmsService
import org.microg.gms.common.PackageUtils
import org.microg.gms.utils.ExtendedPackageInfo
import org.microg.gms.utils.warnOnTransactionIssues

private const val TAG = "GmsContactKeys"

/**
 * The features clients check before each call (all version 1). get_account_intent is the scan screen for an account
 * (Google Messages asks for it for contacts it has no lookup key of). Not offered: key_transparency, which needs
 * Google's servers.
 */
internal val CONTACT_KEY_FEATURES = arrayOf(
    Feature("contact_key", 1),
    Feature("account_contact_keys", 1),
    Feature("account_contact_keys_v2", 1),
    Feature("register_account_contact_keys_listener", 1),
    Feature("update_all_account_keys", 1),
    Feature("get_account_intent", 1),
)

/**
 * ContactKeys service 382 (`com.google.android.gms.contactkeys.service.ContactKeyApiService.START`), the store behind
 * Android Key Verifier: apps keep their own and their contacts' end-to-end encryption public keys here, with
 * verification states. Google Messages syncs its RCS (MLS) keys into it and reads them back for the verification
 * badge of a conversation. Keys stay on the phone.
 */
class ContactKeyService : BaseService(TAG, GmsService.CONTACTKEYS) {
    override fun handleServiceRequest(callback: IGmsCallbacks, request: GetServiceRequest, service: GmsService) {
        val packageName = PackageUtils.getAndCheckCallingPackage(this, request.packageName)
            ?: throw IllegalArgumentException("Missing package name")
        val store = ContactKeyStore.get(this)
        callback.onPostInitCompleteWithConnectionInfo(
            ConnectionResult.SUCCESS,
            ContactKeyServiceImpl(
                store, listeners(store), packageName,
                mayActForOtherOwners = packageName == this.packageName || ExtendedPackageInfo(this, packageName).isGoogleOrPlatformPackage,
                screens = KeyVerifierIntents(this),
            ).asBinder(),
            ConnectionInfo().apply { features = CONTACT_KEY_FEATURES }
        )
    }

    companion object {
        @Volatile
        private var listeners: AccountKeyListeners? = null

        /** One set of listeners per process, shared with the key verification screens. */
        internal fun listeners(store: ContactKeyStore) = listeners ?: synchronized(this) {
            listeners ?: AccountKeyListeners(store).also { listeners = it }
        }

        internal fun listenersOrNull(): AccountKeyListeners? = listeners
    }
}

/**
 * The binder for one app ([packageName]). Every key it writes is its own; it reads its own keys and, where the method
 * says "all", every app's (they are public keys). Verification states of another app's keys can only be changed by
 * callers trusted for it ([mayActForOtherOwners]: microG, Google-signed or platform apps such as Key Verifier), or
 * by the user on microG's own verification [screens].
 */
internal class ContactKeyServiceImpl(
    private val store: ContactKeyStore,
    private val listeners: AccountKeyListeners,
    private val packageName: String,
    private val mayActForOtherOwners: Boolean,
    private val screens: ContactKeyScreens,
) : IContactKeyService.Stub() {

    // ---- Self keys ----

    override fun getAllE2eeSelfKeys(callback: ISelfKeysCallback?) =
        answer("getAllE2eeSelfKeys", { callback?.onResult(it, E2eeSelfKeyListParcelable(emptyList())) }) {
            callback?.onResult(Status.SUCCESS, E2eeSelfKeyListParcelable(store.selfKeys(null)))
        }

    override fun getOwnerE2eeSelfKeys(callback: ISelfKeysCallback?) =
        answer("getOwnerE2eeSelfKeys", { callback?.onResult(it, E2eeSelfKeyListParcelable(emptyList())) }) {
            callback?.onResult(Status.SUCCESS, E2eeSelfKeyListParcelable(store.selfKeys(packageName)))
        }

    override fun getE2eeSelfKey(callback: ISelfKeyCallback?, deviceId: String?, accountId: String?) =
        answer("getE2eeSelfKey", { callback?.onResult(it, null) }) {
            requireIds(deviceId, accountId)
            callback?.onResult(Status.SUCCESS, store.selfKeys(packageName, deviceId, accountId).firstOrNull())
        }

    override fun updateOrInsertE2eeSelfKey(callback: IContactKeyStatusCallback?, deviceId: String?, accountId: String?, keyValue: ByteArray?) =
        answerStatus("updateOrInsertE2eeSelfKey", callback) {
            requireIds(deviceId, accountId)
            if (store.upsertSelfKey(packageName, deviceId!!, accountId!!, requireKey(keyValue))) {
                listeners.onSelfKeysChanged(packageName)
            }
            Status.SUCCESS
        }

    override fun removeE2eeSelfKey(callback: IContactKeyStatusCallback?, deviceId: String?, accountId: String?) =
        answerStatus("removeE2eeSelfKey", callback) {
            requireIds(deviceId, accountId)
            if (store.removeSelfKey(packageName, deviceId!!, accountId!!)) {
                listeners.onSelfKeysChanged(packageName)
            }
            Status.SUCCESS
        }

    override fun updateE2eeSelfKeyRemoteVerificationState(callback: IContactKeyStatusCallback?, deviceId: String?, accountId: String?, state: Int) =
        answerStatus("updateE2eeSelfKeyRemoteVerificationState", callback) {
            setSelfKeyRemoteState(packageName, deviceId, accountId, state)
        }

    override fun updateE2eeSelfKeyRemoteVerificationStateForPackage(
        callback: IContactKeyStatusCallback?, deviceId: String?, accountId: String?, ownerPackageName: String?, state: Int,
    ) = answerStatus("updateE2eeSelfKeyRemoteVerificationStateForPackage", callback) {
        setSelfKeyRemoteState(requireOwner(ownerPackageName), deviceId, accountId, state)
    }

    private fun setSelfKeyRemoteState(owner: String, deviceId: String?, accountId: String?, state: Int): Status {
        requireIds(deviceId, accountId)
        requireState(state)
        return if (store.setSelfKeyRemoteState(owner, deviceId!!, accountId!!, state)) Status.SUCCESS else noSuchKey()
    }

    // ---- Contact keys ----

    override fun getE2eeContactKey(callback: IContactKeyCallback?, lookupKey: String?, deviceId: String?, accountId: String?) =
        answer("getE2eeContactKey", { callback?.onResult(it, null) }) {
            requireText(lookupKey, "lookupKey")
            requireIds(deviceId, accountId)
            callback?.onResult(Status.SUCCESS, store.contactKeys(packageName, lookupKey, deviceId, accountId).firstOrNull())
        }

    override fun getAllE2eeContactKeysWithDataHolder(callback: IContactKeysDataHolderCallback?, lookupKey: String?) =
        answerDataHolder("getAllE2eeContactKeysWithDataHolder", callback) {
            requireText(lookupKey, "lookupKey")
            ContactKeyDataHolders.contactKeys(store.contactKeys(null, lookupKey))
        }

    override fun getOwnerE2eeContactKeysWithDataHolder(callback: IContactKeysDataHolderCallback?, lookupKey: String?) =
        answerDataHolder("getOwnerE2eeContactKeysWithDataHolder", callback) {
            requireText(lookupKey, "lookupKey")
            ContactKeyDataHolders.contactKeys(store.contactKeys(packageName, lookupKey))
        }

    override fun getAllOwnerE2eeContactKeysWithDataHolder(callback: IContactKeysDataHolderCallback?) =
        answerDataHolder("getAllOwnerE2eeContactKeysWithDataHolder", callback) {
            ContactKeyDataHolders.contactKeys(store.contactKeys(packageName))
        }

    override fun updateOrInsertE2eeContactKey(
        callback: IContactKeyStatusCallback?, lookupKey: String?, deviceId: String?, accountId: String?, keyValue: ByteArray?,
        displayName: String?, phoneNumber: String?, emailAddress: String?,
    ) = answerStatus("updateOrInsertE2eeContactKey", callback) {
        requireText(lookupKey, "lookupKey")
        upsertAccountKey(deviceId, accountId, keyValue, listOf(ContactInfoParcelable(lookupKey, displayName, phoneNumber, emailAddress)))
    }

    override fun updateOrInsertE2eeContactKeyWithContactInfos(
        callback: IContactKeyStatusCallback?, deviceId: String?, accountId: String?, keyValue: ByteArray?, contactInfos: MutableList<ContactInfoParcelable>?,
    ) = answerStatus("updateOrInsertE2eeContactKeyWithContactInfos", callback) {
        contactInfos.orEmpty().forEach { requireText(it.lookupKey, "lookupKey") }
        upsertAccountKey(deviceId, accountId, keyValue, contactInfos.orEmpty())
    }

    private fun upsertAccountKey(deviceId: String?, accountId: String?, keyValue: ByteArray?, contacts: List<ContactInfoParcelable>): Status {
        requireIds(deviceId, accountId)
        if (store.upsertAccountKey(packageName, deviceId!!, accountId!!, requireKey(keyValue), contacts)) {
            listeners.onChanged(packageName, listOf(accountId))
        }
        return Status.SUCCESS
    }

    override fun removeE2eeContactKey(callback: IContactKeyStatusCallback?, lookupKey: String?, deviceId: String?, accountId: String?) =
        answerStatus("removeE2eeContactKey", callback) {
            requireText(lookupKey, "lookupKey")
            requireIds(deviceId, accountId)
            if (store.removeContactKey(packageName, lookupKey!!, deviceId!!, accountId!!)) listeners.onChanged(packageName, listOf(accountId))
            Status.SUCCESS
        }

    override fun updateE2eeContactKeyLocalVerificationState(callback: IContactKeyStatusCallback?, deviceId: String?, accountId: String?, state: Int) =
        answerStatus("updateE2eeContactKeyLocalVerificationState", callback) {
            setContactKeyState(packageName, deviceId, accountId, state, local = true)
        }

    override fun updateE2eeContactKeyLocalVerificationStateForPackage(
        callback: IContactKeyStatusCallback?, deviceId: String?, accountId: String?, ownerPackageName: String?, state: Int,
    ) = answerStatus("updateE2eeContactKeyLocalVerificationStateForPackage", callback) {
        setContactKeyState(requireOwner(ownerPackageName), deviceId, accountId, state, local = true)
    }

    override fun updateE2eeContactKeyRemoteVerificationState(callback: IContactKeyStatusCallback?, deviceId: String?, accountId: String?, state: Int) =
        answerStatus("updateE2eeContactKeyRemoteVerificationState", callback) {
            setContactKeyState(packageName, deviceId, accountId, state, local = false)
        }

    override fun updateE2eeContactKeyRemoteVerificationStateForPackage(
        callback: IContactKeyStatusCallback?, deviceId: String?, accountId: String?, ownerPackageName: String?, state: Int,
    ) = answerStatus("updateE2eeContactKeyRemoteVerificationStateForPackage", callback) {
        setContactKeyState(requireOwner(ownerPackageName), deviceId, accountId, state, local = false)
    }

    private fun setContactKeyState(owner: String, deviceId: String?, accountId: String?, state: Int, local: Boolean): Status {
        requireIds(deviceId, accountId)
        requireState(state)
        val found = if (local) store.setContactKeyLocalState(owner, deviceId!!, accountId!!, state)
        else store.setContactKeyRemoteState(owner, deviceId!!, accountId!!, state)
        if (!found) return noSuchKey()
        listeners.onChanged(owner, listOf(accountId))
        return Status.SUCCESS
    }

    // ---- Account keys ----

    override fun getAllOwnerE2eeAccountContactKeys(callback: IContactKeysDataHolderCallback?) =
        answerDataHolder("getAllOwnerE2eeAccountContactKeys", callback) { ContactKeyDataHolders.accountKeysV1(store.accountKeys(packageName)) }

    override fun getAllOwnerE2eeAccountContactKeysV2(callback: IContactKeysDataHolderCallback?) =
        answerDataHolder("getAllOwnerE2eeAccountContactKeysV2", callback) { ContactKeyDataHolders.accountKeysV2(store.accountKeys(packageName)) }

    override fun getE2eeAccountKeysForAccount(callback: IContactKeysDataHolderCallback?, accountId: String?) =
        answerDataHolder("getE2eeAccountKeysForAccount", callback) {
            ContactKeyDataHolders.accountKeysV1(store.accountKeys(packageName, listOf(requireText(accountId, "accountId"))))
        }

    override fun getE2eeAccountKeysForAccountV2(callback: IContactKeysDataHolderCallback?, accountId: String?) =
        answerDataHolder("getE2eeAccountKeysForAccountV2", callback) {
            ContactKeyDataHolders.accountKeysV2(store.accountKeys(packageName, listOf(requireText(accountId, "accountId"))))
        }

    override fun removeE2eeAccountContactKey(callback: IContactKeyStatusCallback?, deviceId: String?, accountId: String?) =
        answerStatus("removeE2eeAccountContactKey", callback) {
            requireIds(deviceId, accountId)
            if (store.removeAccountKey(packageName, deviceId!!, accountId!!)) listeners.onChanged(packageName, listOf(accountId))
            Status.SUCCESS
        }

    override fun updateAllE2eeAccountKeys(callback: IContactKeyStatusCallback?, accountKeyInfos: DataHolder?) =
        answerStatus("updateAllE2eeAccountKeys", callback) {
            val infos = try {
                accountKeyInfos?.let(ContactKeyDataHolders::parseAccountKeyInfos) ?: throw InvalidRequest("Missing account keys")
            } catch (e: InvalidRequest) {
                throw e
            } catch (e: Exception) {
                throw InvalidRequest("Unreadable account keys: ${e.javaClass.simpleName}")
            } finally {
                accountKeyInfos?.close()
            }
            for (info in infos) {
                requireIds(info.deviceId, info.accountId)
                requireKey(info.keyValue)
                info.contactInfos.forEach { requireText(it.lookupKey, "lookupKey") }
            }
            // Adds and updates; keys missing from the list stay (clients remove keys one by one).
            listeners.onChanged(packageName, store.upsertAccountKeys(packageName, infos))
            Status.SUCCESS
        }

    override fun registerAccountContactKeysListener(
        callback: IContactKeyStatusCallback?, accountIds: MutableList<String>?, listener: IOnAccountContactKeysUpdatedListener?, apiMetadata: ApiMetadata?,
    ) = answerStatus("registerAccountContactKeysListener", callback) {
        if (listener == null) throw InvalidRequest("Missing listener")
        accountIds.orEmpty().forEach { requireText(it, "accountId") }
        listeners.register(packageName, accountIds.orEmpty(), listener)
        Status.SUCCESS
    }

    // ---- Settings and screens ----

    override fun getMaxKeySizeBytes(callback: IContactKeyIntCallback?) {
        runCatching { callback?.onResult(Status.SUCCESS, MAX_KEY_SIZE_BYTES) }.onFailure { Log.w(TAG, "getMaxKeySizeBytes: callback failed", it) }
    }

    override fun isEnabled(callback: IContactKeyStatusCallback?) {
        runCatching { callback?.onResult(Status.SUCCESS) }.onFailure { Log.w(TAG, "isEnabled: callback failed", it) }
    }

    // The screens are microG's own (ShowQrCodeActivity, ScanQrCodeActivity, KeyVerifierOnboardingActivity). Only the
    // user changes verification states there, by scanning a contact's code or confirming matching digits.

    /** The phone's own code, the requested app's keys first (the caller's when none is named). */
    override fun getShowQrCodeIntent(callback: IContactKeyIntentCallback?, ownerPackageName: String?, skipOnboarding: Boolean) =
        answerIntent("getShowQrCodeIntent", callback) {
            screens.showQrCode(ownerPackageName?.takeIf { it.isNotEmpty() } ?: packageName, skipOnboarding, packageName)
        }

    /** Scans a code for the contact [lookupKey]; without one the screen verifies the contact the code matches. */
    override fun getScanQrCodeIntent(callback: IContactKeyIntentCallback?, lookupKey: String?, skipOnboarding: Boolean) =
        answerIntent("getScanQrCodeIntent", callback) {
            screens.scanQrCode(lookupKey?.takeIf { it.isNotEmpty() }, null, null, skipOnboarding, packageName)
        }

    /** Scans a code for the account [accountId] of [ownerPackageName] (the caller's when none is named). */
    override fun getScanQrCodeIntentForAccount(callback: IContactKeyIntentCallback?, ownerPackageName: String?, accountId: String?) =
        answerIntent("getScanQrCodeIntentForAccount", callback) {
            screens.scanQrCode(null, ownerPackageName?.takeIf { it.isNotEmpty() } ?: packageName, accountId?.takeIf { it.isNotEmpty() }, false, packageName)
        }

    /** Onboarding, then [nextScreen] ("show" or "scan") if one is named. */
    override fun getOnboardingIntent(callback: IContactKeyIntentCallback?, nextScreen: String?, lookupKey: String?, ownerPackageName: String?) =
        answerIntent("getOnboardingIntent", callback) {
            val next = nextScreen?.takeIf { it.isNotEmpty() }
            if (next != null && next !in KeyVerifierRoutes.NEXT_SCREENS) throw InvalidRequest("Unknown next screen $next")
            screens.onboarding(next, lookupKey?.takeIf { it.isNotEmpty() }, ownerPackageName?.takeIf { it.isNotEmpty() }, packageName)
        }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean =
        warnOnTransactionIssues(code, reply, flags, TAG) { super.onTransact(code, data, reply, flags) }

    // ---- Answers and checks ----

    private class InvalidRequest(message: String) : Exception(message)

    /** Runs [block]; a bad request or a failure is answered with [onError] and its status instead. */
    private fun answer(method: String, onError: (Status) -> Unit, block: () -> Unit) {
        Log.d(TAG, "$method($packageName)")
        val status = try {
            block()
            return
        } catch (e: InvalidRequest) {
            Log.w(TAG, "$method($packageName): ${e.message}")
            Status(CommonStatusCodes.DEVELOPER_ERROR, e.message)
        } catch (e: Exception) {
            Log.w(TAG, "$method($packageName) failed", e)
            Status(CommonStatusCodes.INTERNAL_ERROR, e.javaClass.simpleName)
        }
        runCatching { onError(status) }.onFailure { Log.w(TAG, "$method: callback failed", it) }
    }

    /** Answers with a screen; a failure carries an intent that does nothing, as clients read the intent either way. */
    private fun answerIntent(method: String, callback: IContactKeyIntentCallback?, block: () -> PendingIntent) =
        answer(method, { callback?.onResult(it, screens.unavailable()) }) {
            val intent = block()
            runCatching { callback?.onResult(Status.SUCCESS, intent) }.onFailure { Log.w(TAG, "$method: callback failed", it) }
        }

    private fun answerStatus(method: String, callback: IContactKeyStatusCallback?, block: () -> Status) =
        answer(method, { callback?.onResult(it) }) {
            val status = block()
            runCatching { callback?.onResult(status) }.onFailure { Log.w(TAG, "$method: callback failed", it) }
        }

    /** Answers with a table, or an empty one on failure (clients read it either way), and frees it once sent away. */
    private fun answerDataHolder(method: String, callback: IContactKeysDataHolderCallback?, block: () -> DataHolder) =
        answer(method, { status -> sendDataHolder(callback, status, DataHolder.empty(status.statusCode)) }) {
            val holder = block()
            runCatching { sendDataHolder(callback, Status.SUCCESS, holder) }.onFailure { Log.w(TAG, "$method: callback failed", it) }
        }

    private fun sendDataHolder(callback: IContactKeysDataHolderCallback?, status: Status, holder: DataHolder) {
        try {
            callback?.onResult(status, holder)
        } finally {
            // A remote callback has its own copy now; a local one (same process) still reads this one.
            if (callback?.asBinder() !is Binder) holder.close()
        }
    }

    private fun requireText(value: String?, name: String): String {
        if (value.isNullOrEmpty()) throw InvalidRequest("Missing $name")
        return value
    }

    private fun requireIds(deviceId: String?, accountId: String?) {
        // Empty deviceId is valid (matching AOSP E2eeContactKeysManager): Google Messages passes ""
        // for self keys before a Tachyon device ID is assigned.
        if (deviceId == null) throw InvalidRequest("Missing deviceId")
        requireText(accountId, "accountId")
    }

    private fun requireKey(keyValue: ByteArray?): ByteArray {
        if (keyValue == null || keyValue.isEmpty()) throw InvalidRequest("Missing key")
        if (keyValue.size > MAX_KEY_SIZE_BYTES) throw InvalidRequest("Key of ${keyValue.size} bytes is larger than $MAX_KEY_SIZE_BYTES")
        return keyValue
    }

    private fun requireState(state: Int) {
        if (state !in VERIFICATION_STATES) throw InvalidRequest("Unknown verification state $state")
    }

    /** Another app's keys: only for callers trusted for it, so no app can mark keys of another app as verified. */
    private fun requireOwner(ownerPackageName: String?): String {
        val owner = requireText(ownerPackageName, "ownerPackageName")
        if (owner != packageName && !mayActForOtherOwners) throw InvalidRequest("$packageName may not change keys of $owner")
        return owner
    }

    private fun noSuchKey() = Status(CommonStatusCodes.ERROR, "No such key")

    companion object {
        /** Clients cap keys at this size themselves; Android's E2eeContactKeysManager uses the same limit. */
        const val MAX_KEY_SIZE_BYTES = 5000

        /** UNVERIFIED, VERIFICATION_FAILED and VERIFIED, as in Android's E2eeContactKeysManager. */
        val VERIFICATION_STATES = 0..2
    }
}
