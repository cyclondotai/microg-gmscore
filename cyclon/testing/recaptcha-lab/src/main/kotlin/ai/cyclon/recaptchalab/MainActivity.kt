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
import com.google.android.recaptcha.RecaptchaException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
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
                    val api = if (BuildConfig.USE_TASKS) "Tasks" else "Coroutines"
                    Text("Android SDK ${BuildConfig.RECAPTCHA_VERSION} · $api")
                    Button(onClick = { lab.runAssessments(listOf(RecaptchaAction.LOGIN)) }, enabled = !lab.busy) {
                        Text("Run LOGIN")
                    }
                    Button(onClick = { lab.runAssessments(series) }, enabled = !lab.busy) {
                        Text("Run series (4 assessments)")
                    }
                    Text("Series order · LOGIN, LOGIN, SIGNUP, checkout")
                    Text(lab.status)
                    Text("Check the Base service log separately. The SDK can finish even if a signal is missing.")
                }
            }
        }
    }
}

private val series = listOf(
    RecaptchaAction.LOGIN, RecaptchaAction.LOGIN, RecaptchaAction.SIGNUP, RecaptchaAction.custom("checkout"),
)

private typealias Execute = suspend (RecaptchaAction) -> String

class LabModel(application: Application) : AndroidViewModel(application) {
    private var client: Execute? = null
    var status by mutableStateOf("Connect the local assessment server before running.")
        private set
    var busy by mutableStateOf(false)
        private set

    private suspend fun openClient(key: String): Execute {
        if (BuildConfig.USE_TASKS) {
            val sdk = Recaptcha.fetchTaskClient(getApplication(), key).await()
            return { action -> sdk.executeTask(action).await() }
        }
        val sdk = Recaptcha.fetchClient(getApplication(), key)
        return { action -> sdk.execute(action).getOrThrow() }
    }

    fun runAssessments(actions: List<RecaptchaAction>) {
        if (busy) return
        busy = true
        viewModelScope.launch {
            var step = "Lab configuration"
            val results = StringBuilder()
            try {
                status = "Connecting to the lab…"
                val execute = client ?: run {
                    val key = request("config").getString("siteKey")
                    step = "SDK client"
                    status = "Opening the SDK client…"
                    openClient(key).also { client = it }
                }
                actions.forEachIndexed { index, action ->
                    val label = "${index + 1}/${actions.size} ${action.action}"
                    step = "$label SDK execution"
                    status = "$step…"
                    val token = execute(action)
                    step = "$label backend assessment"
                    status = "$step…"
                    val summary = request("assess/${action.action}", token)
                    results.appendLine(label).appendLine(summary.toString(2))
                }
                status = "Assessments returned.\n$results"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val reason = (error as? RecaptchaException)?.errorCode?.name ?: error.javaClass.simpleName
                status = "$step failed ($reason)\n$results"
            } finally {
                busy = false
            }
        }
    }

    private suspend fun request(path: String, token: String? = null): JSONObject = withContext(Dispatchers.IO) {
        val port = if (BuildConfig.USE_TASKS) 8766 else 8765
        val connection = URL("http://127.0.0.1:$port/$path").openConnection(Proxy.NO_PROXY) as HttpURLConnection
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
