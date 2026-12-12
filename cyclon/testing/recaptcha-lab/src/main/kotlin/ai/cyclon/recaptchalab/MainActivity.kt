/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.cyclon.recaptchalab

import android.app.Application
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.google.android.recaptcha.Recaptcha
import com.google.android.recaptcha.RecaptchaAction
import com.google.android.recaptcha.RecaptchaClient
import com.google.android.recaptcha.RecaptchaException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL

class MainActivity : ComponentActivity() {
    private val lab by viewModels<LabModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Column(
                    modifier = Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Text("reCAPTCHA Lab", style = MaterialTheme.typography.headlineMedium)
                    Text("Android SDK 18.8.0 · LOGIN")
                    Button(onClick = lab::runAssessment, enabled = !lab.busy) {
                        Text(if (lab.busy) "Checking…" else "Run assessment")
                    }
                    Text(lab.status)
                    Text("Check the Base service log separately. The SDK can finish even if a signal is missing.")
                }
            }
        }
    }
}

class LabModel(application: Application) : AndroidViewModel(application) {
    private var client: RecaptchaClient? = null
    var status by mutableStateOf("Connect the local assessment server before running.")
        private set
    var busy by mutableStateOf(false)
        private set

    fun runAssessment() {
        if (busy) return
        busy = true
        viewModelScope.launch {
            var step = "Lab configuration"
            try {
                status = "Connecting to the lab…"
                val sdk = client ?: run {
                    val key = request("config").getString("siteKey")
                    step = "SDK client"
                    status = "Opening the SDK client…"
                    Recaptcha.fetchClient(getApplication(), key).also { client = it }
                }
                step = "SDK execution"
                status = "Client ready. Running LOGIN…"
                val token = sdk.execute(RecaptchaAction.LOGIN).getOrThrow()
                step = "Backend assessment"
                status = "SDK returned a token. Checking the assessment…"
                val summary = request("assess", token)
                status = "SDK execution succeeded.\n" + summary.toString(2)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val reason = (error as? RecaptchaException)?.errorCode?.name ?: error.javaClass.simpleName
                status = "$step failed ($reason)"
            } finally {
                busy = false
            }
        }
    }

    private suspend fun request(path: String, token: String? = null): JSONObject = withContext(Dispatchers.IO) {
        val connection = URL("http://127.0.0.1:8765/$path").openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 3_000
            connection.readTimeout = 30_000
            connection.useCaches = false
            if (token != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                val bytes = JSONObject().put("token", token).toString().toByteArray()
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
            }
            check(connection.responseCode == 200)
            JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
        } finally {
            connection.disconnect()
        }
    }
}
