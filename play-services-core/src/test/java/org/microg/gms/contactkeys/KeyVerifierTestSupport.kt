/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.contactkeys

import android.app.Activity
import android.content.Context
import android.view.View
import com.google.android.gms.contactkeys.E2eeSelfKeyParcelable
import java.util.concurrent.Executor

/** Stands in for the camera: tests hand it the text a QR code would hold. */
internal class FakeScanner(context: Context) : QrScanner {
    override val view: View = View(context)
    private var onText: ((String) -> Unit)? = null
    private var onError: ((Exception) -> Unit)? = null
    val started: Boolean get() = onText != null
    override fun start(onText: (String) -> Unit, onError: (Exception) -> Unit) {
        this.onText = onText
        this.onError = onError
    }

    fun sees(text: String) = onText!!.invoke(text)
    fun fail(error: Exception) = onError!!.invoke(error)
}

/** The screens' environment on an in-memory database, running database work right away, with fake scanners. */
internal class KeyVerifierTestEnvironment : AutoCloseable {
    val database = memoryDatabase()
    val store = ContactKeyStore(database)
    val listeners = AccountKeyListeners(store)
    val scanners = mutableListOf<FakeScanner>()

    init {
        KeyVerifierEnvironment.override = KeyVerifierEnvironment(store, listeners, Executor { it.run() }) { activity ->
            FakeScanner(activity).also { scanners += it }
        }
    }

    override fun close() {
        KeyVerifierEnvironment.override = null
        database.close()
    }
}

/** The contact's phone: its self keys, which its code lists. */
internal fun theirKey(deviceId: String, accountId: String, keyValue: ByteArray, owner: String = MESSAGES) =
    E2eeSelfKeyParcelable(deviceId, accountId, owner, 0L, keyValue, 0)

internal fun codeText(vararg keys: E2eeSelfKeyParcelable) = ContactKeyQrCodec.encode(keys.toList()).single().text

@Suppress("UNCHECKED_CAST")
internal fun <T : View> Activity.viewWithTag(tag: String): T =
    window.decorView.findViewWithTag<View>(tag) as T? ?: throw AssertionError("No view tagged $tag")
