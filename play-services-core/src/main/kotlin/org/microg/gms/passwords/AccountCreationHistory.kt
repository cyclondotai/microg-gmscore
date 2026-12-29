/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.passwords

import android.content.Context

/**
 * Tracks per-account password/passkey creation timestamps matching GMS `aqas`
 * (`com.google.android.gms.auth.api.credentials.account_last_used_time` /
 * `createPasswordPasskeyTimestamp_<accountName>`).
 */
internal object AccountCreationHistory {
    internal const val PREFS_NAME = "com.google.android.gms.auth.api.credentials.account_last_used_time"
    private const val KEY_PREFIX = "createPasswordPasskeyTimestamp_"
    private val lock = Any()

    internal fun keyFor(accountName: String): String = "$KEY_PREFIX$accountName"

    fun getTimestamp(context: Context, accountName: String): Long = synchronized(lock) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getLong(keyFor(accountName), 0L)
    }

    fun recordCreation(context: Context, accountName: String, nowMillis: Long = System.currentTimeMillis()) = synchronized(lock) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(keyFor(accountName), nowMillis)
            .apply()
    }
}
