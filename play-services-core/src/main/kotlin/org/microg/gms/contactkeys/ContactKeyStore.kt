/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.contactkeys

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.google.android.gms.contactkeys.ContactInfoParcelable
import com.google.android.gms.contactkeys.E2eeAccountContactKeyParcelable
import com.google.android.gms.contactkeys.E2eeAccountKeyInfo
import com.google.android.gms.contactkeys.E2eeContactKeyParcelable
import com.google.android.gms.contactkeys.E2eeSelfKeyParcelable

/**
 * End-to-end encryption keys that apps stored, kept on the phone.
 *
 * A key belongs to the app that stored it (its owner) and is identified by (owner, deviceId, accountId); for Google
 * Messages the account is a phone number and the device its RCS client. Contact keys are the keys of other people's
 * accounts, attached to their entries in Contacts by lookup key; self keys are the owner's own. A changed key value
 * starts unverified again, so a verification never carries over to a key nobody checked.
 */
internal class ContactKeyStore(private val helper: SQLiteOpenHelper, private val clock: () -> Long = System::currentTimeMillis) {

    private class Key(val owner: String, val deviceId: String, val accountId: String)

    // ---- Contact (account) keys ----

    /**
     * Stores [keyValue] for the owner's (deviceId, accountId) and attaches [contacts] to it; contacts attached before
     * stay attached. Returns whether anything changed.
     */
    fun upsertAccountKey(owner: String, deviceId: String, accountId: String, keyValue: ByteArray, contacts: List<ContactInfoParcelable>): Boolean =
        inTransaction { db -> upsertAccountKeyIn(db, Key(owner, deviceId, accountId), keyValue, contacts) }

    /** [upsertAccountKey] for many keys in one transaction; returns the account IDs that changed. */
    fun upsertAccountKeys(owner: String, keys: List<E2eeAccountKeyInfo>): Set<String> = inTransaction { db ->
        keys.filter { upsertAccountKeyIn(db, Key(owner, it.deviceId, it.accountId), it.keyValue, it.contactInfos) }
            .mapTo(mutableSetOf()) { it.accountId }
    }

    private fun upsertAccountKeyIn(db: SQLiteDatabase, key: Key, keyValue: ByteArray, contacts: List<ContactInfoParcelable>): Boolean {
        val now = clock()
        val existing = db.query(ACCOUNT_KEYS, arrayOf(KEY_VALUE), KEY_WHERE, key.args(), null, null, null).use { c ->
            if (c.moveToFirst()) c.getBlob(0) else null
        }
        var changed = false
        if (existing == null) {
            val localState = if (isPreviouslyVerifiedIn(db, key, keyValue)) VERIFIED else UNVERIFIED
            db.insertOrThrow(ACCOUNT_KEYS, null, key.values().apply {
                put(KEY_VALUE, keyValue)
                put(TIME_UPDATED, now)
                put(LOCAL_STATE, localState)
                put(REMOTE_STATE, UNVERIFIED)
            })
            changed = true
        } else if (!existing.contentEquals(keyValue)) {
            val localState = if (isPreviouslyVerifiedIn(db, key, keyValue)) VERIFIED else UNVERIFIED
            db.update(ACCOUNT_KEYS, ContentValues().apply {
                put(KEY_VALUE, keyValue)
                put(TIME_UPDATED, now)
                put(LOCAL_STATE, localState)
                put(REMOTE_STATE, UNVERIFIED)
            }, KEY_WHERE, key.args())
            changed = true
        }
        for (contact in contacts) {
            if (upsertContactIn(db, key, contact)) changed = true
        }
        if (changed && existing != null) {
            db.update(ACCOUNT_KEYS, ContentValues().apply { put(TIME_UPDATED, now) }, KEY_WHERE, key.args())
        }
        return changed
    }

    private fun upsertContactIn(db: SQLiteDatabase, key: Key, contact: ContactInfoParcelable): Boolean {
        val where = "$KEY_WHERE AND $LOOKUP_KEY = ?"
        val args = key.args() + contact.lookupKey
        val same = db.query(ACCOUNT_KEY_CONTACTS, arrayOf(DISPLAY_NAME, PHONE_NUMBER, EMAIL_ADDRESS), where, args, null, null, null).use { c ->
            if (!c.moveToFirst()) null
            else c.getStringOrNull(0) == contact.displayName && c.getStringOrNull(1) == contact.phoneNumber && c.getStringOrNull(2) == contact.emailAddress
        }
        if (same == true) return false
        db.insertWithOnConflict(ACCOUNT_KEY_CONTACTS, null, key.values().apply {
            put(LOOKUP_KEY, contact.lookupKey)
            put(DISPLAY_NAME, contact.displayName)
            put(PHONE_NUMBER, contact.phoneNumber)
            put(EMAIL_ADDRESS, contact.emailAddress)
        }, SQLiteDatabase.CONFLICT_REPLACE)
        return true
    }

    /** Detaches a contact from the owner's key; a key left without contacts is removed. Returns whether anything changed. */
    fun removeContactKey(owner: String, lookupKey: String, deviceId: String, accountId: String): Boolean = inTransaction { db ->
        val key = Key(owner, deviceId, accountId)
        val detached = db.delete(ACCOUNT_KEY_CONTACTS, "$KEY_WHERE AND $LOOKUP_KEY = ?", key.args() + lookupKey) > 0
        if (detached && DatabaseUtils.queryNumEntries(db, ACCOUNT_KEY_CONTACTS, KEY_WHERE, key.args()) == 0L) {
            db.delete(ACCOUNT_KEYS, KEY_WHERE, key.args())
        }
        detached
    }

    /** Removes the owner's key with all its contacts. Returns whether it existed. */
    fun removeAccountKey(owner: String, deviceId: String, accountId: String): Boolean = inTransaction { db ->
        val key = Key(owner, deviceId, accountId)
        db.delete(ACCOUNT_KEY_CONTACTS, KEY_WHERE, key.args())
        db.delete(ACCOUNT_KEYS, KEY_WHERE, key.args()) > 0
    }

    enum class LocalStateUpdate { UPDATED, UNCHANGED, KEY_MISMATCH }

    data class AccountVerificationOutcome(val verified: Int, val failed: Int, val changed: Boolean)

    fun setContactKeyLocalState(owner: String, deviceId: String, accountId: String, state: Int): Boolean = inTransaction { db ->
        val key = Key(owner, deviceId, accountId)
        val current = db.query(ACCOUNT_KEYS, arrayOf(LOCAL_STATE), KEY_WHERE, key.args(), null, null, null).use { c ->
            if (c.moveToFirst()) c.getInt(0) else null
        } ?: return@inTransaction false
        if (current != state) {
            db.update(ACCOUNT_KEYS, ContentValues().apply {
                put(LOCAL_STATE, state)
                put(TIME_UPDATED, clock())
            }, KEY_WHERE, key.args())
        }
        if (state != VERIFIED) {
            removeVerifiedKeyIn(db, owner, accountId, deviceId)
        }
        true
    }

    /**
     * Updates the local verification state only if the stored row still holds [expectedKeyValue]. Prevents a concurrent
     * key rotation from inheriting a verification result computed for the previous key bytes.
     */
    fun setContactKeyLocalStateIfKeyMatches(
        owner: String,
        deviceId: String,
        accountId: String,
        expectedKeyValue: ByteArray,
        state: Int,
    ): LocalStateUpdate = inTransaction { db ->
        val key = Key(owner, deviceId, accountId)
        val row = db.query(ACCOUNT_KEYS, arrayOf(KEY_VALUE, LOCAL_STATE), KEY_WHERE, key.args(), null, null, null).use { c ->
            if (c.moveToFirst()) c.getBlob(0) to c.getInt(1) else null
        } ?: return@inTransaction LocalStateUpdate.KEY_MISMATCH
        val (storedKey, currentState) = row
        if (!storedKey.contentEquals(expectedKeyValue)) return@inTransaction LocalStateUpdate.KEY_MISMATCH
        if (currentState != state) {
            db.update(ACCOUNT_KEYS, ContentValues().apply {
                put(LOCAL_STATE, state)
                put(TIME_UPDATED, clock())
            }, KEY_WHERE, key.args())
        }
        if (state != VERIFIED) {
            removeVerifiedKeyIn(db, owner, accountId, deviceId)
        }
        if (currentState == state) LocalStateUpdate.UNCHANGED else LocalStateUpdate.UPDATED
    }

    /**
     * Atomically applies verified/failed local states for [updates] (`(deviceId, expectedKeyValue, targetState)`) and,
     * when [recordReplay] is true, updates the account's replay record in the same transaction so owner cleanup cannot
     * interleave between key-state writes and verification-history writes.
     */
    fun applyAccountVerification(
        owner: String,
        accountId: String,
        updates: List<Triple<String, ByteArray, Int>>,
        recordReplay: Boolean,
    ): AccountVerificationOutcome = inTransaction { db ->
        var verified = 0
        var failed = 0
        var changed = false
        val verifiedDeviceKeys = linkedMapOf<String, ByteArray>()
        for ((deviceId, expectedKeyValue, state) in updates) {
            val key = Key(owner, deviceId, accountId)
            val row = db.query(ACCOUNT_KEYS, arrayOf(KEY_VALUE, LOCAL_STATE), KEY_WHERE, key.args(), null, null, null).use { c ->
                if (c.moveToFirst()) c.getBlob(0) to c.getInt(1) else null
            }
            if (row == null || !row.first.contentEquals(expectedKeyValue)) {
                // Stored key rotated or was removed between snapshot and write; never treat it as verified.
                failed++
                continue
            }
            if (row.second != state) {
                db.update(ACCOUNT_KEYS, ContentValues().apply {
                    put(LOCAL_STATE, state)
                    put(TIME_UPDATED, clock())
                }, KEY_WHERE, key.args())
                changed = true
            }
            if (state == VERIFIED) {
                verified++
                verifiedDeviceKeys[deviceId] = expectedKeyValue
            } else {
                failed++
            }
        }
        if (recordReplay && (verified > 0 || failed > 0)) {
            recordVerificationIn(db, owner, accountId, verifiedDeviceKeys)
        }
        AccountVerificationOutcome(verified, failed, changed)
    }

    fun setContactKeyRemoteState(owner: String, deviceId: String, accountId: String, state: Int): Boolean =
        setState(ACCOUNT_KEYS, REMOTE_STATE, Key(owner, deviceId, accountId), state)

    /**
     * Records the latest completed local verification for ([owner], [accountId]): any previously recorded verification
     * for that account is replaced, and if [verifiedKeys] is non-empty, each verified (deviceId, keyValue) is stored so
     * deleting and re-uploading the same key bytes replays [VERIFIED] without requiring a fresh scan.
     */
    fun recordVerification(owner: String, accountId: String, verifiedKeys: Map<String, ByteArray>) = inTransaction { db ->
        recordVerificationIn(db, owner, accountId, verifiedKeys)
    }

    private fun recordVerificationIn(db: SQLiteDatabase, owner: String, accountId: String, verifiedKeys: Map<String, ByteArray>) {
        deleteVerificationsIn(db, "$OWNER = ? AND $ACCOUNT_ID = ?", arrayOf(owner, accountId))
        if (verifiedKeys.isEmpty()) return
        val verificationId = db.insertOrThrow(VERIFICATIONS, null, ContentValues().apply {
            put(OWNER, owner)
            put(ACCOUNT_ID, accountId)
            put(TIME_VERIFIED, clock())
        })
        for ((deviceId, keyValue) in verifiedKeys) {
            db.insertOrThrow(VERIFIED_KEYS, null, ContentValues().apply {
                put(VERIFICATION_ID, verificationId)
                put(DEVICE_ID, deviceId)
                put(KEY_VALUE, keyValue)
            })
        }
    }

    private fun removeVerifiedKeyIn(db: SQLiteDatabase, owner: String, accountId: String, deviceId: String) {
        db.delete(
            VERIFIED_KEYS,
            "$DEVICE_ID = ? AND $VERIFICATION_ID IN (SELECT $ID FROM $VERIFICATIONS WHERE $OWNER = ? AND $ACCOUNT_ID = ?)",
            arrayOf(deviceId, owner, accountId),
        )
        db.delete(
            VERIFICATIONS,
            "$OWNER = ? AND $ACCOUNT_ID = ? AND NOT EXISTS (SELECT 1 FROM $VERIFIED_KEYS WHERE $VERIFICATION_ID = $VERIFICATIONS.$ID)",
            arrayOf(owner, accountId),
        )
    }

    /**
     * Removes contact keys, self keys, contact links, and verification records owned by [owner]. When
     * [modifiedAtOrBefore] is given, only rows written at or before that timestamp are removed so keys uploaded after
     * a data-clear or reinstall broadcast are preserved, while any pre-clear `VERIFIED` state replayed onto a fresh
     * upload before cleanup ran is downgraded back to `UNVERIFIED`.
     */
    fun removeAllForOwner(owner: String, modifiedAtOrBefore: Long? = null): Boolean =
        removeAllForOwnerWithAffectedAccounts(owner, modifiedAtOrBefore).first

    internal fun removeAllForOwnerWithAffectedAccounts(owner: String, modifiedAtOrBefore: Long? = null): Pair<Boolean, Set<String>> = inTransaction { db ->
        var deleted = 0
        val affectedAccounts = linkedSetOf<String>()
        if (modifiedAtOrBefore == null) {
            val where = "$OWNER = ?"
            val args = arrayOf(owner)
            db.query(true, ACCOUNT_KEYS, arrayOf(ACCOUNT_ID), where, args, null, null, null, null).use { c ->
                while (c.moveToNext()) affectedAccounts += c.getString(0)
            }
            deleted += db.delete(ACCOUNT_KEY_CONTACTS, where, args)
            deleted += db.delete(ACCOUNT_KEYS, where, args)
            deleted += db.delete(SELF_KEYS, where, args)
            deleted += deleteVerificationsIn(db, where, args)
        } else {
            val cutoff = modifiedAtOrBefore.toString()

            // Before deleting pre-cutoff verification records, downgrade any surviving post-cutoff account_keys row
            // whose VERIFIED state could have been replayed from those exact pre-cutoff records (unless a post-cutoff
            // verification record also covers it). Post-clear explicit local-state updates or partial scans without a
            // matching pre-cutoff record are untouched, and delayed worker re-runs become no-ops once pre-cutoff
            // verification records have been removed.
            val replayedVerifiedWhere = "$OWNER = ? AND $LOCAL_STATE = ? AND $TIME_UPDATED > ? AND EXISTS (" +
                "SELECT 1 FROM $VERIFICATIONS v JOIN $VERIFIED_KEYS vk ON vk.$VERIFICATION_ID = v.$ID " +
                "WHERE v.$OWNER = $ACCOUNT_KEYS.$OWNER AND v.$ACCOUNT_ID = $ACCOUNT_KEYS.$ACCOUNT_ID " +
                "AND v.$TIME_VERIFIED <= ? AND vk.$DEVICE_ID = $ACCOUNT_KEYS.$DEVICE_ID AND vk.$KEY_VALUE = $ACCOUNT_KEYS.$KEY_VALUE" +
                ") AND NOT EXISTS (" +
                "SELECT 1 FROM $VERIFICATIONS v JOIN $VERIFIED_KEYS vk ON vk.$VERIFICATION_ID = v.$ID " +
                "WHERE v.$OWNER = $ACCOUNT_KEYS.$OWNER AND v.$ACCOUNT_ID = $ACCOUNT_KEYS.$ACCOUNT_ID " +
                "AND v.$TIME_VERIFIED > ? AND vk.$DEVICE_ID = $ACCOUNT_KEYS.$DEVICE_ID AND vk.$KEY_VALUE = $ACCOUNT_KEYS.$KEY_VALUE)"
            val replayedVerifiedArgs = arrayOf(owner, VERIFIED.toString(), cutoff, cutoff, cutoff)
            db.query(true, ACCOUNT_KEYS, arrayOf(ACCOUNT_ID), replayedVerifiedWhere, replayedVerifiedArgs, null, null, null, null).use { c ->
                while (c.moveToNext()) affectedAccounts += c.getString(0)
            }
            deleted += db.update(ACCOUNT_KEYS, ContentValues().apply {
                put(LOCAL_STATE, UNVERIFIED)
                put(TIME_UPDATED, clock())
            }, replayedVerifiedWhere, replayedVerifiedArgs)

            deleted += deleteVerificationsIn(db, "$OWNER = ? AND $TIME_VERIFIED <= ?", arrayOf(owner, cutoff))

            db.query(true, ACCOUNT_KEYS, arrayOf(ACCOUNT_ID), "$OWNER = ? AND $TIME_UPDATED <= ?", arrayOf(owner, cutoff), null, null, null, null).use { c ->
                while (c.moveToNext()) affectedAccounts += c.getString(0)
            }
            deleted += db.delete(ACCOUNT_KEYS, "$OWNER = ? AND $TIME_UPDATED <= ?", arrayOf(owner, cutoff))

            deleted += db.delete(
                ACCOUNT_KEY_CONTACTS,
                "$OWNER = ? AND NOT EXISTS (SELECT 1 FROM $ACCOUNT_KEYS k " +
                    "WHERE k.$OWNER = $ACCOUNT_KEY_CONTACTS.$OWNER " +
                    "AND k.$DEVICE_ID = $ACCOUNT_KEY_CONTACTS.$DEVICE_ID " +
                    "AND k.$ACCOUNT_ID = $ACCOUNT_KEY_CONTACTS.$ACCOUNT_ID)",
                arrayOf(owner),
            )
            deleted += db.delete(SELF_KEYS, "$OWNER = ? AND $TIME_UPDATED <= ?", arrayOf(owner, cutoff))
        }
        (deleted > 0) to affectedAccounts
    }

    private fun isPreviouslyVerifiedIn(db: SQLiteDatabase, key: Key, keyValue: ByteArray): Boolean {
        val sql = "SELECT vk.$KEY_VALUE FROM $VERIFICATIONS v " +
            "JOIN $VERIFIED_KEYS vk ON vk.$VERIFICATION_ID = v.$ID " +
            "WHERE v.$OWNER = ? AND v.$ACCOUNT_ID = ? AND vk.$DEVICE_ID = ?"
        return db.rawQuery(sql, arrayOf(key.owner, key.accountId, key.deviceId)).use { c ->
            while (c.moveToNext()) {
                if (c.getBlob(0).contentEquals(keyValue)) return@use true
            }
            false
        }
    }

    private fun deleteVerificationsIn(db: SQLiteDatabase, where: String, args: Array<String>): Int {
        var deleted = db.delete(
            VERIFIED_KEYS,
            "$VERIFICATION_ID IN (SELECT $ID FROM $VERIFICATIONS WHERE $where)",
            args,
        )
        deleted += db.delete(VERIFICATIONS, where, args)
        return deleted
    }

    /** Account keys with their contacts; all owners when [owner] is null, every account when [accountIds] is null. */
    fun accountKeys(owner: String?, accountIds: Collection<String>? = null): List<E2eeAccountContactKeyParcelable> {
        if (accountIds != null && accountIds.isEmpty()) return emptyList()
        val (where, args) = filter(OWNER to owner?.let(::listOf), ACCOUNT_ID to accountIds)
        val db = helper.readableDatabase
        db.beginTransactionNonExclusive()
        return try {
            val contacts = db.query(ACCOUNT_KEY_CONTACTS, null, where, args, null, null, "$LOOKUP_KEY ASC").use { c ->
                val byKey = mutableMapOf<Triple<String, String, String>, MutableList<ContactInfoParcelable>>()
                while (c.moveToNext()) {
                    byKey.getOrPut(Triple(c.string(OWNER), c.string(DEVICE_ID), c.string(ACCOUNT_ID))) { mutableListOf() } += c.contactInfo()
                }
                byKey
            }
            db.query(ACCOUNT_KEYS, null, where, args, null, null, KEY_ORDER).use { c ->
                buildList {
                    while (c.moveToNext()) {
                        val ids = Triple(c.string(OWNER), c.string(DEVICE_ID), c.string(ACCOUNT_ID))
                        add(E2eeAccountContactKeyParcelable(
                            ids.second, ids.third, ids.first, c.long(TIME_UPDATED), c.blob(KEY_VALUE),
                            c.int(LOCAL_STATE), c.int(REMOTE_STATE), contacts[ids].orEmpty()
                        ))
                    }
                }
            }
        } finally {
            db.endTransaction()
        }
    }

    /** One entry per key and attached contact; all owners when [owner] is null, every contact when [lookupKey] is null. */
    fun contactKeys(owner: String?, lookupKey: String? = null, deviceId: String? = null, accountId: String? = null): List<E2eeContactKeyParcelable> {
        val (where, args) = filter(
            "k.$OWNER" to owner?.let(::listOf), "c.$LOOKUP_KEY" to lookupKey?.let(::listOf),
            "k.$DEVICE_ID" to deviceId?.let(::listOf), "k.$ACCOUNT_ID" to accountId?.let(::listOf),
        )
        val sql = "SELECT k.$OWNER, k.$DEVICE_ID, k.$ACCOUNT_ID, k.$KEY_VALUE, k.$TIME_UPDATED, k.$LOCAL_STATE, k.$REMOTE_STATE, " +
                "c.$LOOKUP_KEY, c.$DISPLAY_NAME, c.$PHONE_NUMBER, c.$EMAIL_ADDRESS FROM $ACCOUNT_KEYS k JOIN $ACCOUNT_KEY_CONTACTS c " +
                "ON c.$OWNER = k.$OWNER AND c.$DEVICE_ID = k.$DEVICE_ID AND c.$ACCOUNT_ID = k.$ACCOUNT_ID" +
                (where?.let { " WHERE $it" } ?: "") + " ORDER BY c.$LOOKUP_KEY, k.$OWNER, k.$ACCOUNT_ID, k.$DEVICE_ID"
        return helper.readableDatabase.rawQuery(sql, args).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(E2eeContactKeyParcelable(
                        c.getString(7), c.getString(1), c.getString(2), c.getString(0), c.getLong(4), c.getBlob(3),
                        c.getInt(5), c.getInt(6), c.getStringOrNull(8), c.getStringOrNull(9), c.getStringOrNull(10)
                    ))
                }
            }
        }
    }

    // ---- Self keys ----

    /** Stores the owner's own key; returns whether anything changed. */
    fun upsertSelfKey(owner: String, deviceId: String, accountId: String, keyValue: ByteArray): Boolean = inTransaction { db ->
        val key = Key(owner, deviceId, accountId)
        val existing = db.query(SELF_KEYS, arrayOf(KEY_VALUE), KEY_WHERE, key.args(), null, null, null).use { c ->
            if (c.moveToFirst()) c.getBlob(0) else null
        }
        when {
            existing == null -> db.insertOrThrow(SELF_KEYS, null, key.values().apply {
                put(KEY_VALUE, keyValue)
                put(TIME_UPDATED, clock())
                put(REMOTE_STATE, UNVERIFIED)
            })
            !existing.contentEquals(keyValue) -> db.update(SELF_KEYS, ContentValues().apply {
                put(KEY_VALUE, keyValue)
                put(TIME_UPDATED, clock())
                put(REMOTE_STATE, UNVERIFIED)
            }, KEY_WHERE, key.args())
            else -> return@inTransaction false
        }
        true
    }

    fun removeSelfKey(owner: String, deviceId: String, accountId: String): Boolean =
        helper.writableDatabase.delete(SELF_KEYS, KEY_WHERE, Key(owner, deviceId, accountId).args()) > 0

    fun setSelfKeyRemoteState(owner: String, deviceId: String, accountId: String, state: Int): Boolean =
        setState(SELF_KEYS, REMOTE_STATE, Key(owner, deviceId, accountId), state)

    /** Self keys of [owner], or of every app when it is null. */
    fun selfKeys(owner: String?, deviceId: String? = null, accountId: String? = null): List<E2eeSelfKeyParcelable> {
        val (where, args) = filter(OWNER to owner?.let(::listOf), DEVICE_ID to deviceId?.let(::listOf), ACCOUNT_ID to accountId?.let(::listOf))
        return helper.readableDatabase.query(SELF_KEYS, null, where, args, null, null, KEY_ORDER).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(E2eeSelfKeyParcelable(
                        c.string(DEVICE_ID), c.string(ACCOUNT_ID), c.string(OWNER), c.long(TIME_UPDATED), c.blob(KEY_VALUE), c.int(REMOTE_STATE)
                    ))
                }
            }
        }
    }

    // ---- Helpers ----

    private fun setState(table: String, column: String, key: Key, state: Int): Boolean = inTransaction { db ->
        val current = db.query(table, arrayOf(column), KEY_WHERE, key.args(), null, null, null).use { c ->
            if (c.moveToFirst()) c.getInt(0) else null
        } ?: return@inTransaction false
        if (current != state) {
            db.update(table, ContentValues().apply {
                put(column, state)
                put(TIME_UPDATED, clock())
            }, KEY_WHERE, key.args())
        }
        true
    }

    private fun <T> inTransaction(block: (SQLiteDatabase) -> T): T {
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            return block(db).also { db.setTransactionSuccessful() }
        } finally {
            db.endTransaction()
        }
    }

    private fun Key.args() = arrayOf(owner, deviceId, accountId)
    private fun Key.values() = ContentValues().apply {
        put(OWNER, owner)
        put(DEVICE_ID, deviceId)
        put(ACCOUNT_ID, accountId)
    }

    private fun Cursor.string(column: String): String = getString(getColumnIndexOrThrow(column))
    private fun Cursor.long(column: String): Long = getLong(getColumnIndexOrThrow(column))
    private fun Cursor.int(column: String): Int = getInt(getColumnIndexOrThrow(column))
    private fun Cursor.blob(column: String): ByteArray = getBlob(getColumnIndexOrThrow(column))
    private fun Cursor.getStringOrNull(index: Int): String? = if (isNull(index)) null else getString(index)
    private fun Cursor.contactInfo() = ContactInfoParcelable(
        string(LOOKUP_KEY), getStringOrNull(getColumnIndexOrThrow(DISPLAY_NAME)),
        getStringOrNull(getColumnIndexOrThrow(PHONE_NUMBER)), getStringOrNull(getColumnIndexOrThrow(EMAIL_ADDRESS))
    )

    /** A WHERE clause matching every non-null filter; SQLite cannot bind null, so absent filters are left out. */
    private fun filter(vararg filters: Pair<String, Collection<String>?>): Pair<String?, Array<String>?> {
        val clauses = mutableListOf<String>()
        val args = mutableListOf<String>()
        for ((column, values) in filters) {
            if (values == null) continue
            clauses += "$column IN (${values.joinToString(",") { "?" }})"
            args += values
        }
        return if (clauses.isEmpty()) null to null else clauses.joinToString(" AND ") to args.toTypedArray()
    }

    class OpenHelper(context: Context, name: String? = DATABASE_NAME) : SQLiteOpenHelper(context, name, null, DATABASE_VERSION) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE $ACCOUNT_KEYS ($OWNER TEXT NOT NULL, $DEVICE_ID TEXT NOT NULL, $ACCOUNT_ID TEXT NOT NULL, " +
                        "$KEY_VALUE BLOB NOT NULL, $TIME_UPDATED INTEGER NOT NULL, $LOCAL_STATE INTEGER NOT NULL, " +
                        "$REMOTE_STATE INTEGER NOT NULL, PRIMARY KEY ($OWNER, $DEVICE_ID, $ACCOUNT_ID))"
            )
            db.execSQL(
                "CREATE TABLE $ACCOUNT_KEY_CONTACTS ($OWNER TEXT NOT NULL, $DEVICE_ID TEXT NOT NULL, $ACCOUNT_ID TEXT NOT NULL, " +
                        "$LOOKUP_KEY TEXT NOT NULL, $DISPLAY_NAME TEXT, $PHONE_NUMBER TEXT, $EMAIL_ADDRESS TEXT, " +
                        "PRIMARY KEY ($OWNER, $DEVICE_ID, $ACCOUNT_ID, $LOOKUP_KEY))"
            )
            db.execSQL("CREATE INDEX ${ACCOUNT_KEY_CONTACTS}_lookup ON $ACCOUNT_KEY_CONTACTS ($LOOKUP_KEY)")
            db.execSQL(
                "CREATE TABLE $SELF_KEYS ($OWNER TEXT NOT NULL, $DEVICE_ID TEXT NOT NULL, $ACCOUNT_ID TEXT NOT NULL, " +
                        "$KEY_VALUE BLOB NOT NULL, $TIME_UPDATED INTEGER NOT NULL, $REMOTE_STATE INTEGER NOT NULL, " +
                        "PRIMARY KEY ($OWNER, $DEVICE_ID, $ACCOUNT_ID))"
            )
            createVerificationTables(db)
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion < 2) {
                createVerificationTables(db)
            }
        }

        private fun createVerificationTables(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS $VERIFICATIONS ($ID INTEGER PRIMARY KEY AUTOINCREMENT, " +
                        "$OWNER TEXT NOT NULL, $ACCOUNT_ID TEXT NOT NULL, $TIME_VERIFIED INTEGER NOT NULL)"
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS ${VERIFICATIONS}_owner_account ON $VERIFICATIONS ($OWNER, $ACCOUNT_ID)")
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS $VERIFIED_KEYS ($VERIFICATION_ID INTEGER NOT NULL, " +
                        "$DEVICE_ID TEXT NOT NULL, $KEY_VALUE BLOB NOT NULL, " +
                        "PRIMARY KEY ($VERIFICATION_ID, $DEVICE_ID))"
            )
        }
    }

    companion object {
        const val DATABASE_NAME = "contactkeys.db"
        private const val DATABASE_VERSION = 2
        const val UNVERIFIED = 0
        const val VERIFIED = E2eeContactKeyParcelable.VERIFICATION_STATE_VERIFIED

        private const val ACCOUNT_KEYS = "account_keys"
        private const val ACCOUNT_KEY_CONTACTS = "account_key_contacts"
        private const val SELF_KEYS = "self_keys"
        private const val VERIFICATIONS = "verifications"
        private const val VERIFIED_KEYS = "verified_keys"
        private const val ID = "id"
        private const val VERIFICATION_ID = "verification_id"
        private const val TIME_VERIFIED = "time_verified"
        private const val OWNER = "owner_package"
        private const val DEVICE_ID = "device_id"
        private const val ACCOUNT_ID = "account_id"
        private const val KEY_VALUE = "key_value"
        private const val TIME_UPDATED = "time_updated"
        private const val LOCAL_STATE = "local_verification_state"
        private const val REMOTE_STATE = "remote_verification_state"
        private const val LOOKUP_KEY = "lookup_key"
        private const val DISPLAY_NAME = "display_name"
        private const val PHONE_NUMBER = "phone_number"
        private const val EMAIL_ADDRESS = "email_address"
        private const val KEY_WHERE = "$OWNER = ? AND $DEVICE_ID = ? AND $ACCOUNT_ID = ?"
        private const val KEY_ORDER = "$OWNER, $ACCOUNT_ID, $DEVICE_ID"

        @Volatile
        private var instance: ContactKeyStore? = null

        fun get(context: Context): ContactKeyStore = instance ?: synchronized(this) {
            instance ?: ContactKeyStore(OpenHelper(context.applicationContext)).also { instance = it }
        }

        /** Removes stored keys and active listeners for an uninstalled or data-cleared package without creating an empty DB. */
        fun clearForPackage(context: Context, owner: String, modifiedAtOrBefore: Long? = null) {
            val existing = instance
            val affectedAccounts = when {
                existing != null -> existing.removeAllForOwnerWithAffectedAccounts(owner, modifiedAtOrBefore).second
                context.getDatabasePath(DATABASE_NAME).exists() -> get(context).removeAllForOwnerWithAffectedAccounts(owner, modifiedAtOrBefore).second
                else -> emptySet()
            }
            ContactKeyService.listenersOrNull()?.removeOwner(owner, modifiedAtOrBefore, affectedAccounts)
        }
    }
}
