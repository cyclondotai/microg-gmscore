/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.contactkeys

import android.content.Context
import android.view.View
import androidx.activity.ComponentActivity
import org.microg.gms.vision.barcode.QRCodeScannerView
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/** A live camera view that reports the text of QR codes it sees. */
internal interface QrScanner {
    val view: View
    fun start(onText: (String) -> Unit, onError: (Exception) -> Unit = {})
}

/** The CameraX and ZXing scanner of play-services-vision-core; it needs a lifecycle-owning activity. */
internal class CameraQrScanner(activity: ComponentActivity) : QrScanner {
    private val scanner = QRCodeScannerView(activity)
    override val view: View get() = scanner
    override fun start(onText: (String) -> Unit, onError: (Exception) -> Unit) =
        scanner.startScanner({ barcode -> barcode?.rawValue?.let(onText) }, onError, qrOnly = true)
}

/**
 * What the key verification screens use: the store and listeners service 382 uses (same process, so apps' listeners
 * hear about verifications), a thread for database work and the camera scanner. Tests set [override].
 */
internal class KeyVerifierEnvironment(
    val store: ContactKeyStore,
    val listeners: AccountKeyListeners,
    val background: Executor,
    val scanner: (ComponentActivity) -> QrScanner,
) {
    val verifier = ContactKeyVerifier(store, listeners)

    companion object {
        @Volatile
        internal var override: KeyVerifierEnvironment? = null

        private val executor: Executor by lazy {
            Executors.newSingleThreadExecutor { task -> Thread(task, "ContactKeysUi").apply { isDaemon = true } }
        }

        fun get(context: Context): KeyVerifierEnvironment = override ?: ContactKeyStore.get(context).let { store ->
            KeyVerifierEnvironment(store, ContactKeyService.listeners(store), executor, ::CameraQrScanner)
        }
    }
}
