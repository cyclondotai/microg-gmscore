/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.constellation

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.IOException

private const val AUTHORITY_SUFFIX = ".cyclon.iid"
private const val METHOD_TOKEN = "token"
private const val METHOD_DROP_TOKEN = "drop_token"
private const val METHOD_INSTANCE_ID = "instance_id"

private const val EXTRA_SCOPE = "scope"
private const val EXTRA_FORCE_REFRESH = "force_refresh"
private const val EXTRA_TOKEN = "token"
private const val EXTRA_INSTANCE_ID = "instance_id"
private const val EXTRA_ERROR = "error"

/**
 * Non-exported `:persistent` ContentProvider that gives other GmsCore processes (default and `:ui`, such as
 * `AppCertManager` and Workspace `ErrorResolver` CryptAuth) atomic single-writer access to Play services'
 * unified [ConstellationIidTokens] singleton, avoiding cross-process `SharedPreferences` split-brain.
 */
class GmsInstanceIdProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val ctx = context?.applicationContext ?: throw IllegalStateException("No context")
        val tokens = ConstellationIidTokens.get(ctx)
        return when (method) {
            METHOD_INSTANCE_ID -> Bundle().apply {
                putString(EXTRA_INSTANCE_ID, tokens.instanceId())
            }
            METHOD_TOKEN -> {
                val sender = arg?.takeIf { it.isNotEmpty() }
                    ?: return Bundle().apply { putString(EXTRA_ERROR, "Missing sender") }
                val scope = extras?.getString(EXTRA_SCOPE) ?: DEFAULT_IID_SCOPE
                val forceRefresh = extras?.getBoolean(EXTRA_FORCE_REFRESH, false) ?: false
                try {
                    val result = runBlocking { tokens.token(sender, scope, forceRefresh) }
                    Bundle().apply {
                        putString(EXTRA_TOKEN, result.token)
                        putString(EXTRA_INSTANCE_ID, result.instanceId)
                    }
                } catch (e: Exception) {
                    Bundle().apply { putString(EXTRA_ERROR, e.javaClass.simpleName) }
                }
            }
            METHOD_DROP_TOKEN -> {
                val sender = arg?.takeIf { it.isNotEmpty() } ?: return Bundle()
                val scope = extras?.getString(EXTRA_SCOPE) ?: DEFAULT_IID_SCOPE
                runBlocking { tokens.dropToken(sender, scope) }
                Bundle()
            }
            else -> Bundle().apply { putString(EXTRA_ERROR, "Unsupported method") }
        }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}

private fun isPersistentProcess(): Boolean {
    if (Build.VERSION.SDK_INT < 28) return true
    val name = runCatching { Application.getProcessName() }.getOrNull() ?: return true
    return name.endsWith(":persistent")
}

private fun Context.iidProviderUri(): Uri = Uri.parse("content://$packageName$AUTHORITY_SUFFIX")

/**
 * Fetches a unified Play services Instance ID token safely from any GmsCore process (`:persistent` directly;
 * default/`:ui` forwarded through [GmsInstanceIdProvider] in `:persistent`).
 */
internal suspend fun Context.gmsInstanceIdToken(
    sender: String,
    scope: String = DEFAULT_IID_SCOPE,
    forceRefresh: Boolean = false,
): IidToken {
    if (isPersistentProcess()) {
        return ConstellationIidTokens.get(this).token(sender, scope, forceRefresh)
    }
    return withContext(Dispatchers.IO) {
        val extras = Bundle().apply {
            putString(EXTRA_SCOPE, scope)
            putBoolean(EXTRA_FORCE_REFRESH, forceRefresh)
        }
        val reply = runCatching {
            contentResolver.call(iidProviderUri(), METHOD_TOKEN, sender, extras)
        }.getOrNull()
        if (reply == null) {
            // Host Robolectric / non-provider environment fallback.
            return@withContext ConstellationIidTokens.get(this@gmsInstanceIdToken).token(sender, scope, forceRefresh)
        }
        reply.getString(EXTRA_ERROR)?.let { throw IOException("GmsInstanceIdProvider failed: $it") }
        val token = reply.getString(EXTRA_TOKEN)?.takeIf { it.isNotEmpty() }
            ?: throw IOException("GmsInstanceIdProvider returned empty token")
        val instanceId = reply.getString(EXTRA_INSTANCE_ID)?.takeIf { it.isNotEmpty() }
            ?: throw IOException("GmsInstanceIdProvider returned empty instanceId")
        IidToken(token, instanceId)
    }
}

/** Drops a cached unified Instance ID token safely from any GmsCore process. */
internal suspend fun Context.dropGmsInstanceIdToken(
    sender: String,
    scope: String = DEFAULT_IID_SCOPE,
) {
    if (isPersistentProcess()) {
        ConstellationIidTokens.get(this).dropToken(sender, scope)
        return
    }
    withContext(Dispatchers.IO) {
        val extras = Bundle().apply { putString(EXTRA_SCOPE, scope) }
        val called = runCatching {
            contentResolver.call(iidProviderUri(), METHOD_DROP_TOKEN, sender, extras) != null
        }.getOrDefault(false)
        if (!called) {
            ConstellationIidTokens.get(this@dropGmsInstanceIdToken).dropToken(sender, scope)
        }
    }
}
