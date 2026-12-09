/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.passwords

import android.accounts.Account
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Intent
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.Parcelable
import android.os.RemoteException
import android.os.TransactionTooLargeException
import android.util.Log
import androidx.core.app.PendingIntentCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.Feature
import com.google.android.gms.common.api.ApiMetadata
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.data.DataHolder
import com.google.android.gms.common.internal.ConnectionInfo
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.internal.IGmsCallbacks
import com.google.android.gms.common.internal.safeparcel.SafeParcelReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.microg.gms.BaseService
import org.microg.gms.auth.folsom.recoveryPendingIntent
import org.microg.gms.auth.login.LoginActivity
import org.microg.gms.common.GmsService
import org.microg.gms.common.GooglePackagePermission
import org.microg.gms.common.PackageUtils
import org.microg.gms.common.negotiatedFeatures
import org.microg.gms.utils.ExtendedPackageInfo
import java.io.IOException
import java.util.UUID

/**
 * Chrome's first-party password store (GMS 26.45.31 IChromeSyncApiService, service 303). Every call for an account
 * subscribes Chrome and turns password sync on, as GMS has no switch for it. Failures carry the GMS status codes
 * Chrome's password store backend understands; it never sees SIGN_IN_REQUIRED.
 */
open class ChromePasswordService : BaseService("ChromePasswordService", GmsService.CHROME_SYNC_FIRST_PARTY) {
    internal open fun openVault(account: Account?): PasswordVault =
        account?.let { PasswordRepository(this, it) } ?: DevicePasswordVault(this)

    internal fun createBinder(uid: Int, account: Account?): Binder = ChromeBinder(uid, account)

    override fun handleServiceRequest(callback: IGmsCallbacks, request: GetServiceRequest, service: GmsService) {
        val caller = PackageUtils.getAndCheckCallingPackage(this, request.packageName)
        if (android.os.Build.VERSION.SDK_INT < 26 || caller == null ||
            !ExtendedPackageInfo(this, caller).hasGooglePackagePermission(GooglePackagePermission.CREDENTIALS)) {
            callback.onPostInitComplete(ConnectionResult.API_DISABLED_FOR_CONNECTION, null, null)
            return
        }
        callback.onPostInitCompleteWithConnectionInfo(ConnectionResult.SUCCESS,
            createBinder(Binder.getCallingUid(), request.account), ConnectionInfo().apply {
                features = request.negotiatedFeatures(FEATURES)
            })
    }

    private inner class ChromeBinder(private val uid: Int, private val account: Account?) : Binder() {
        init { attachInterface(null, DESCRIPTOR) }
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == INTERFACE_TRANSACTION) { reply?.writeString(DESCRIPTOR); return true }
            if (code !in 2..11) return super.onTransact(code, data, reply, flags)
            if (Binder.getCallingUid() != uid) throw SecurityException("Credential connection owner changed")
            data.enforceInterface(DESCRIPTOR)
            val callback = data.readStrongBinder() ?: throw NullPointerException("Missing callback")
            val request = when (code) {
                2 -> ChromeRequest(code, options = ChromeListOptions.read(data))
                3, 4 -> ChromeRequest(code, entity = readEntity(data))
                5 -> ChromeRequest(code, preferenceName = data.readString() ?: throw NullPointerException("Missing setting name"))
                6 -> ChromeRequest(code, preferenceName = data.readString() ?: throw NullPointerException("Missing setting name"),
                    preferenceValue = data.readString() ?: throw NullPointerException("Missing setting value"))
                7 -> ChromeRequest(code, facet = readFacet(data))
                9 -> ChromeRequest(code, encryptionKey = data.createByteArray() ?: throw NullPointerException("Missing key"),
                    macKey = data.createByteArray() ?: throw NullPointerException("Missing key"))
                10 -> ChromeRequest(code, entity = readEntity(data)).also { skipObject(data) ?: throw NullPointerException("Missing deletion origin") }
                11 -> { skipObject(data) ?: throw NullPointerException("Missing token request"); ChromeRequest(code) }
                else -> ChromeRequest(code)
            }
            readNullable(data, ApiMetadata.CREATOR)
            if (data.dataAvail() != 0) throw IllegalArgumentException("Trailing password request data")
            if (code == 11) {
                // GMS has no container decryption tokens for Chrome: it answers at once with INTERNAL_ERROR.
                send(callback, TOKEN_CALLBACK) { nullable(Status(CommonStatusCodes.INTERNAL_ERROR)); writeInt(0); nullable(ApiMetadata.SKIP) }
            } else {
                lifecycleScope.launch(Dispatchers.IO) { execute(callback, request) }
            }
            reply?.writeNoException()
            return true
        }

        private fun execute(callback: IBinder, request: ChromeRequest) {
            val code = request.code
            var status = Status.SUCCESS
            var values: List<ByteArray>? = null
            var setting: String? = null
            try {
                if (code == 9 && account == null) throw LocalAccountNotSupportedException()
                val vault = openVault(account)
                // GMS subscribes the caller on every call for an account, which starts syncing that account's passwords.
                // A new account's vault starts off, so its first call runs the setup: token grant, push and sync work.
                if (account != null && code != 9 && !vault.enabled) vault.setEnabled(true)
                when (code) {
                    2 -> values = readPasswords(vault).let { entries ->
                        try { entries.filter { request.options!!.accepts(it.data) }.map { it.chromeBytes.copyOf() } }
                        finally { entries.forEach { it.chromeBytes.fill(0) } }
                    }
                    3 -> coalescing(vault::refresh) { vault.upsert(checkedUpsert(request.entity)) }
                    4, 10 -> coalescing(vault::refresh) { vault.delete(ChromePasswordWire.deleteInput(checkedEntity(request.entity))) }
                    5 -> setting = readSuppressingTransient({ vault.getPreference(request.preferenceName!!) }) {
                        vault.cachedPreference(request.preferenceName!!)
                    }
                    6 -> {
                        val name = request.preferenceName!!; val value = request.preferenceValue!!
                        if (Proto.field(1, name).size + Proto.field(2, value).size > MAX_ENTITY_BYTES) throw EntityTooLargeException()
                        coalescing(vault::refreshPreferences) { vault.setPreference(name, value) }
                    }
                    7 -> values = affiliatedPasswords(vault, request.facet)
                    8 -> values = passwordsWithUiInfo(vault)
                    9 -> vault.setCustomKey(request.encryptionKey!!, request.macKey!!)
                }
            } catch (failure: Exception) {
                status = statusFor(code, failure, account)
                values?.forEach { it.fill(0) }; values = null; setting = null
                Log.w(LOG_TAG, "onTransact failed: code=$code status=${status.statusCode} error=${failure::class.simpleName}")
            } finally { request.entity?.fill(0); request.encryptionKey?.fill(0); request.macKey?.fill(0) }
            val metadata = if (status.isSuccess) ApiMetadata.DEFAULT else ApiMetadata.SKIP
            try {
                when (code) {
                    2 -> sendRows(callback, LIST_CALLBACK, status, values, metadata, listInfo = true)
                    7, 8 -> sendRows(callback, DATA_CALLBACK, status, values, metadata, listInfo = false)
                    5 -> send(callback, SETTINGS_CALLBACK) {
                        nullable(status); writeInt(if (setting != null) 1 else 0); writeString(setting); nullable(ApiMetadata.DEFAULT)
                    }
                    else -> send(callback, STATUS_CALLBACK) { nullable(status) }
                }
            } catch (_: Exception) { /* The durable outbox survives a client disconnect. */ }
            finally { values?.forEach { it.fill(0) } }
        }

        private fun readPasswords(vault: PasswordVault): List<PasswordView> =
            readSuppressingTransient({ vault.list(true) }) {
                try { vault.list(false) } catch (_: VaultNotSyncedException) { emptyList() }
            }

        private fun affiliatedPasswords(vault: PasswordVault, facet: String?): List<ByteArray> {
            val requested = try { AffiliationFacet.parse(facet ?: throw ProtocolException()) }
                catch (_: Exception) { throw InvalidFacetException() }
            val entries = readPasswords(vault)
            try {
                val facets = entries.mapNotNull { runCatching { AffiliationFacet.parse(it.data.realm) }.getOrNull() }.toSet() + requested
                val response = affiliations(vault, facets)
                val matcher = PasswordAffiliationMatcher(this@ChromePasswordService, vault)
                return entries.mapNotNull { entry -> ChromeAffiliatedPassword.affiliated(entry.chromeBytes, requested, response,
                    verifiedSharing = matcher.canShare(entry.data, requested.id + "/")) }
            } finally { entries.forEach { it.chromeBytes.fill(0) } }
        }

        private fun passwordsWithUiInfo(vault: PasswordVault): List<ByteArray> {
            val entries = readPasswords(vault)
            try {
                val facets = entries.mapNotNull { runCatching { AffiliationFacet.parse(it.data.realm) }.getOrNull() }.toSet()
                val response = affiliations(vault, facets)
                return entries.map { ChromeAffiliatedPassword.uiInfo(it.chromeBytes, response) }
            } finally { entries.forEach { it.chromeBytes.fill(0) } }
        }

        /** Affiliations come from the network when it answers and from the cache otherwise. */
        private fun affiliations(vault: PasswordVault, facets: Set<AffiliationFacet>): AffiliationResponse? {
            val repository = vault as? PasswordRepository ?: return null
            val affiliations = PasswordAffiliations(this@ChromePasswordService, repository)
            return readSuppressingTransient({ affiliations.lookup(facets) }) { affiliations.lookup(facets, refresh = false) }
        }
    }

    internal class ChromeRequest(
        val code: Int,
        val options: ChromeListOptions? = null,
        val entity: ByteArray? = null,
        val facet: String? = null,
        val preferenceName: String? = null,
        val preferenceValue: String? = null,
        val encryptionKey: ByteArray? = null,
        val macKey: ByteArray? = null,
    )

    /** The GMS status for a failure, with the PendingIntent GMS attaches to passphrase, key and sign-in errors. */
    internal fun statusFor(code: Int, failure: Throwable, account: Account?): Status {
        val statusCode = statusCodeFor(code, failure)
        val resolution = if (account == null) null else try {
            when (statusCode) {
                STATUS_PASSPHRASE_REQUIRED -> passphraseIntent(account)
                STATUS_KEY_RETRIEVAL_REQUIRED -> recoveryIntent(account)
                STATUS_AUTH_RESOLVABLE -> reauthIntent(account)
                else -> null
            }
        } catch (_: Exception) { null }
        return Status(statusCode, STATUS_MESSAGES[statusCode], resolution)
    }

    private fun passphraseIntent(account: Account): PendingIntent? = PendingIntentCompat.getActivity(this, 0,
        Intent().setClassName(this, "com.google.android.gms.credential.manager.PasswordManagerActivity")
            .setData(resolutionData("passphrase", account))
            .putExtra("pwm.DataFieldNames.accountName", account.name).putExtra("account", account),
        PendingIntent.FLAG_UPDATE_CURRENT, false)

    private fun recoveryIntent(account: Account): PendingIntent =
        recoveryPendingIntent(account.name, "chromesync", 1, UUID.randomUUID().toString(), offerReset = true)

    private fun reauthIntent(account: Account): PendingIntent? = PendingIntentCompat.getActivity(this, 0,
        Intent(this, LoginActivity::class.java).setData(resolutionData("reauth", account))
            .putExtra(LoginActivity.EXTRA_RE_AUTH_ACCOUNT, account),
        PendingIntent.FLAG_UPDATE_CURRENT, false)

    /** One PendingIntent per account: another account's resolution must not overwrite this one's extras. */
    private fun resolutionData(kind: String, account: Account): Uri = Uri.Builder().scheme("microg-chromesync").authority(kind)
        .appendPath(PasswordRepository.hash("${account.type}:${account.name}")).build()

    companion object {
        private const val LOG_TAG = "ChromePasswordService"
        const val DESCRIPTOR = "com.google.android.gms.chromesync.firstparty.internal.IChromeSyncApiService"
        private const val LIST_CALLBACK = "com.google.android.gms.chromesync.firstparty.internal.IListPasswordsResultCallback"
        private const val DATA_CALLBACK = "com.google.android.gms.chromesync.common.internal.IDataHolderResultCallback"
        private const val SETTINGS_CALLBACK = "com.google.android.gms.chromesync.firstparty.internal.ISettingsCallback"
        private const val STATUS_CALLBACK = "com.google.android.gms.common.api.internal.IStatusCallback"
        private const val TOKEN_CALLBACK = "com.google.android.gms.chromesync.firstparty.internal.IGetContainerDecryptionTokenCallback"

        /** The chromesync module's features (GMS 26.45.31 ChimeraManifest), all at version 1. */
        val FEATURES: Array<Feature> = arrayOf(
            "FIRSTPARTY_CHROME", "FIRSTPARTY_CHROME_LIST_AFFILIATED_PASSWORDS", "FIRSTPARTY_LIST_ALL_PASSWORDS_WITH_UI_INFO",
            "FIRSTPARTY_PASSWORD_DELETE", "FIRSTPARTY_SET_CUSTOM_PASSPHRASE_DECRYPTION_KEY_MATERIAL", "FIRSTPARTY_TAB_CONTEXT",
            "ZEROPARTY_LIST_AFFILIATIONS_FOR_SINGLE_FACET_ID", "ZEROPARTY_LIST_AFFILIATED_PASSWORDS", "ZEROPARTY_DELETE_ALL",
            "ZEROPARTY_DELETE_WITH_ORIGIN", "ZEROPARTY_DELETE_ALL_WITH_ORIGIN", "ZEROPARTY_GET_DEVICE_AUTHORIZATION_KEYS",
            "ZEROPARTY_PERSONAL_CONTEXT", "user_service_security",
        ).map { Feature(it, 1) }.toTypedArray()

        /** GMS stores no password or setting larger than this (Config max_expected_entity_size_in_bytes). */
        internal const val MAX_ENTITY_BYTES = 10240
        /** Larger request entities are refused before they are parsed. */
        internal const val MAX_REQUEST_ENTITY_BYTES = 512 * 1024

        internal const val STATUS_REMOTE_EXCEPTION = 19
        internal const val STATUS_PASSPHRASE_REQUIRED = 11000
        internal const val STATUS_WRONG_PASSPHRASE = 11001
        internal const val STATUS_DATA_NOT_SUBSCRIBED = 11002
        internal const val STATUS_BINDER_LIMIT = 11003
        internal const val STATUS_ACCESS_DENIED = 11004
        internal const val STATUS_AUTH_RESOLVABLE = 11005
        internal const val STATUS_AUTH_UNRESOLVABLE = 11006
        internal const val STATUS_LOCAL_ACCOUNT_NOT_SUPPORTED = 11007
        internal const val STATUS_BAD_REQUEST = 11008
        internal const val STATUS_BACKEND_GENERIC = 11009
        internal const val STATUS_BACKEND_RESOURCE_EXHAUSTED = 11010
        internal const val STATUS_INVALID_DATA = 11011
        internal const val STATUS_UNEXPECTED = 11013
        internal const val STATUS_KEY_RETRIEVAL_REQUIRED = 11014
        internal const val STATUS_INVALID_LOCAL_KEYS = 11017
        internal const val STATUS_DATABASE = 11018
        internal const val STATUS_ENTITY_TOO_LARGE = 11021
        internal const val STATUS_STALE_METADATA = 11024

        private val STATUS_MESSAGES = mapOf(
            STATUS_PASSPHRASE_REQUIRED to "Passphrase required.",
            STATUS_WRONG_PASSPHRASE to "Wrong passphrase.",
            STATUS_DATA_NOT_SUBSCRIBED to "Password sync is off for this account.",
            STATUS_BINDER_LIMIT to "Binder size limit exceeded.",
            STATUS_ACCESS_DENIED to "Access denied.",
            STATUS_AUTH_RESOLVABLE to "The account must sign in again.",
            STATUS_AUTH_UNRESOLVABLE to "Internal authentication error",
            STATUS_LOCAL_ACCOUNT_NOT_SUPPORTED to "Local account not supported.",
            STATUS_BAD_REQUEST to "Bad request.",
            STATUS_BACKEND_GENERIC to "Backend generic.",
            STATUS_BACKEND_RESOURCE_EXHAUSTED to "Backend resource exhausted.",
            STATUS_INVALID_DATA to "Invalid data.",
            STATUS_UNEXPECTED to "Unexpected error.",
            STATUS_KEY_RETRIEVAL_REQUIRED to "Key retrieval required.",
            STATUS_INVALID_LOCAL_KEYS to "Internal Folsom key error.",
            STATUS_DATABASE to "Internal SQLite/database.",
            STATUS_ENTITY_TOO_LARGE to "Entity too large",
            STATUS_STALE_METADATA to "Current metadata is stale.",
            CommonStatusCodes.NETWORK_ERROR to "Network error.",
            CommonStatusCodes.INTERNAL_ERROR to "Internal error.",
            CommonStatusCodes.DEVELOPER_ERROR to "Input facet id is not valid.",
            STATUS_REMOTE_EXCEPTION to "Remote exception.",
        )

        /** GMS 26.45.31's error kinds (chromesync operation base class), for microG's failures. */
        internal fun statusCodeFor(code: Int, failure: Throwable): Int = when (failure) {
            is LocalAccountNotSupportedException -> STATUS_LOCAL_ACCOUNT_NOT_SUPPORTED
            is PassphraseRequiredException -> if (code == 9) STATUS_WRONG_PASSPHRASE else STATUS_PASSPHRASE_REQUIRED
            is WrongPassphraseException -> STATUS_WRONG_PASSPHRASE
            is NotCustomPassphraseException -> STATUS_INVALID_DATA
            is VaultNotSyncedException -> if (code == 9) CommonStatusCodes.INTERNAL_ERROR else STATUS_UNEXPECTED
            is KeyRetrievalRequiredException -> STATUS_KEY_RETRIEVAL_REQUIRED
            is PasswordSyncDisabledException -> STATUS_DATA_NOT_SUBSCRIBED
            is AccountAccessDeniedException -> STATUS_ACCESS_DENIED
            is AccountUnavailableException -> STATUS_AUTH_UNRESOLVABLE
            is AuthTokenUnavailableException -> STATUS_AUTH_RESOLVABLE
            is VaultLockedException -> STATUS_INVALID_LOCAL_KEYS
            is EntityTooLargeException -> STATUS_ENTITY_TOO_LARGE
            is InvalidFacetException -> CommonStatusCodes.DEVELOPER_ERROR
            is ProtocolException -> STATUS_BAD_REQUEST
            is VaultResetException -> STATUS_STALE_METADATA
            is PasswordRpcException -> when (failure.code) {
                4, 14 -> CommonStatusCodes.NETWORK_ERROR
                8 -> STATUS_BACKEND_RESOURCE_EXHAUSTED
                16 -> STATUS_AUTH_UNRESOLVABLE
                else -> STATUS_BACKEND_GENERIC
            }
            is AffiliationLookupException -> if (failure.retryable) CommonStatusCodes.NETWORK_ERROR else STATUS_BACKEND_GENERIC
            is IOException -> CommonStatusCodes.NETWORK_ERROR
            is SQLiteException -> STATUS_DATABASE
            is TransactionTooLargeException -> STATUS_BINDER_LIMIT
            is RemoteException -> STATUS_REMOTE_EXCEPTION
            else -> STATUS_UNEXPECTED
        }

        /** Backend, network and sign-in token failures a read survives with the data already on the device. */
        internal fun isTransient(failure: Throwable): Boolean =
            failure is PasswordRpcException || failure is IOException || failure is AuthTokenUnavailableException ||
                failure is AffiliationLookupException

        internal fun <T> readSuppressingTransient(read: () -> T, local: () -> T): T = try { read() } catch (failure: Exception) {
            if (!isTransient(failure)) throw failure
            Log.w(LOG_TAG, "Suppressed transient error: ${failure::class.simpleName}")
            local()
        }

        /**
         * A change to an item whose last change is still being uploaded waits for that upload once. [upload] drains the
         * queue the change waits in: passwords for passwords, settings for settings.
         */
        internal fun coalescing(upload: () -> SyncReceipt, change: () -> Unit) {
            try { change() } catch (_: PendingMutationException) {
                try { upload() } catch (failure: Exception) { if (!isTransient(failure)) throw failure }
                change()
            }
        }

        private fun checkedEntity(entity: ByteArray?): ByteArray {
            entity ?: throw IllegalStateException("Missing entity")
            if (entity.size > MAX_REQUEST_ENTITY_BYTES) throw EntityTooLargeException()
            return entity
        }

        /** The stored password (field 1) is limited like every GMS entity; Chrome's local data travels alongside. */
        private fun checkedUpsert(entity: ByteArray?): ByteArray {
            val checked = checkedEntity(entity)
            val specifics = Proto.decode(checked).one(1)
            try { if (specifics.size > MAX_ENTITY_BYTES) throw EntityTooLargeException() } finally { specifics.fill(0) }
            return checked
        }

        private fun readEntity(parcel: Parcel): ByteArray? =
            (readNullable(parcel, Bundle.CREATOR) ?: throw NullPointerException("Missing entity bundle")).getByteArray("entity")

        private fun sendRows(callback: IBinder, descriptor: String, status: Status, values: List<ByteArray>?, metadata: ApiMetadata,
                             listInfo: Boolean) {
            val rows = values?.let { entries -> DataHolder.builder(arrayOf("value")).apply {
                entries.forEach { value -> withRow(ContentValues().apply { put("value", value) }) }
            }.build(0) }
            try { send(callback, descriptor) {
                nullable(status)
                if (listInfo) writeInt(0) // Google sends a nullable, empty PasswordListInfo.
                nullable(rows); nullable(metadata)
            } } finally { rows?.close() }
        }
        private fun send(callback: IBinder, descriptor: String, write: Parcel.() -> Unit) {
            val parcel = Parcel.obtain()
            try {
                parcel.writeInterfaceToken(descriptor); parcel.write()
                if (!callback.transact(1, parcel, null, IBinder.FLAG_ONEWAY)) throw IllegalStateException("Credential callback unavailable")
            } finally { parcel.recycle() }
        }
        private fun Parcel.nullable(value: Parcelable?) {
            writeInt(if (value == null) 0 else 1); value?.writeToParcel(this, 0)
        }
        private fun <T> readNullable(parcel: Parcel, creator: Parcelable.Creator<T>): T? =
            if (parcel.readInt() == 0) null else creator.createFromParcel(parcel)
        /** Skips a nullable SafeParcelable this service does not need (a deletion origin, a token request). */
        private fun skipObject(parcel: Parcel): Unit? {
            if (parcel.readInt() == 0) return null
            val end = SafeParcelReader.readObjectHeader(parcel)
            parcel.setDataPosition(end)
            return Unit
        }
        private fun readFacet(parcel: Parcel): String? {
            if (parcel.readInt() == 0) throw NullPointerException("Missing affiliated passwords request")
            val end = SafeParcelReader.readObjectHeader(parcel)
            var facet: String? = null
            while (parcel.dataPosition() < end) {
                val header = SafeParcelReader.readHeader(parcel)
                if (SafeParcelReader.getFieldId(header) == 1) facet = SafeParcelReader.readString(parcel, header)
                else SafeParcelReader.skip(parcel, header)
            }
            parcel.setDataPosition(end)
            return facet
        }
    }
}

private class LocalAccountNotSupportedException : Exception("Operation doesn't support local account")
private class EntityTooLargeException : Exception("Entity too large")
private class InvalidFacetException : Exception("Input facet id is not valid.")

internal class ChromeListOptions(val query: String?, val filter: Int, val type: Int, val from: Long?, val until: Long?) {
    fun accepts(data: PasswordData): Boolean {
        return PasswordFilter(query, filter, type, from, until).accepts(data)
    }
    companion object {
        fun read(parcel: Parcel): ChromeListOptions {
            if (parcel.readInt() == 0) throw NullPointerException("Missing list options")
            val end = SafeParcelReader.readObjectHeader(parcel)
            var query: String? = null
            var filter = 0; var type = 0
            var from: Long? = null; var until: Long? = null
            while (parcel.dataPosition() < end) {
                val header = SafeParcelReader.readHeader(parcel)
                when (SafeParcelReader.getFieldId(header)) {
                    1 -> query = SafeParcelReader.readString(parcel, header)
                    2 -> filter = SafeParcelReader.readInt(parcel, header)
                    3 -> type = SafeParcelReader.readInt(parcel, header)
                    4, 5 -> {
                        val size = if (header ushr 16 == 65535) parcel.readInt() else header ushr 16
                        val start = parcel.dataPosition()
                        val date = if (size >= 8) parcel.readLong() else null
                        parcel.setDataPosition(start + size)
                        if (SafeParcelReader.getFieldId(header) == 4) from = date else until = date
                    }
                    else -> SafeParcelReader.skip(parcel, header)
                }
            }
            parcel.setDataPosition(end)
            return ChromeListOptions(query, filter, type, from, until)
        }
    }
}
