/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.passwords

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Cross-process SQLite store for per-account password/passkey creation timestamps matching GMS `aqas`
 * (`createPasswordPasskeyTimestamp_<accountName>`). Password/passkey save activities run in `:ui` while
 * `GcpmCredentialProviderEventsService` runs in the default process, so `SharedPreferences` cannot safely
 * share writes across processes without stale reads.
 */
internal object AccountCreationHistory {
    private const val DB_NAME = "account-creation-history.db"
    private const val TABLE = "account_creation_history"
    private const val COL_ACCOUNT = "account_name"
    private const val COL_CREATED_AT = "created_at_ms"
    private val helpers = ConcurrentHashMap<String, Helper>()

    private fun helperFor(context: Context): Helper {
        val app = context.applicationContext
        val path = File(app.noBackupFilesDir, DB_NAME).canonicalPath
        return helpers.computeIfAbsent(path) { Helper(app, it) }
    }

    fun getTimestamp(context: Context, accountName: String): Long = runCatching {
        helperFor(context).readableDatabase.query(
            TABLE,
            arrayOf(COL_CREATED_AT),
            "$COL_ACCOUNT=?",
            arrayOf(accountName),
            null,
            null,
            null,
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0) else 0L
        }
    }.getOrDefault(0L)

    fun recordCreation(context: Context, accountName: String, nowMillis: Long = System.currentTimeMillis()) {
        val values = ContentValues().apply {
            put(COL_ACCOUNT, accountName)
            put(COL_CREATED_AT, nowMillis)
        }
        helperFor(context).writableDatabase.insertWithOnConflict(
            TABLE,
            null,
            values,
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    internal fun clearCacheForTest() {
        val snapshot = helpers.values.toList()
        helpers.clear()
        snapshot.forEach { runCatching { it.close() } }
    }

    internal fun clearAllForTest(context: Context) {
        runCatching { helperFor(context).writableDatabase.delete(TABLE, null, null) }
    }

    private class Helper(context: Context, path: String) : SQLiteOpenHelper(context, path, null, 1) {
        override fun onConfigure(db: SQLiteDatabase) {
            db.execSQL("PRAGMA synchronous=FULL")
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS $TABLE (" +
                    "$COL_ACCOUNT TEXT PRIMARY KEY NOT NULL, " +
                    "$COL_CREATED_AT INTEGER NOT NULL)",
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }
}
