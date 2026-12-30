/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.firebase.auth

import android.app.Activity
import android.os.Bundle
import android.os.ResultReceiver
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.Continuation

/** Both verification windows can close without a token. Only the first result owns the pending request. */
internal class ReCaptchaResultReceiver(
    private val continuation: Continuation<String?>,
    private val onFinish: () -> Unit = {}
) : ResultReceiver(null) {
    private val delivered = AtomicBoolean()

    override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
        if (!delivered.compareAndSet(false, true)) return
        continuation.resumeWith(runCatching {
            onFinish()
            if (resultCode == Activity.RESULT_OK) {
                requireNotNull(resultData?.getString(EXTRA_TOKEN)) { "Missing reCAPTCHA token" }
            } else {
                null
            }
        })
    }
}
