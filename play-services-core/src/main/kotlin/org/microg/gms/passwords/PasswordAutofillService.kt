/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.passwords

import android.accounts.Account
import android.accounts.AccountManager
import android.os.CancellationSignal
import android.service.autofill.*
import android.view.View
import android.widget.RemoteViews
import androidx.annotation.RequiresApi
import com.google.android.gms.R
import kotlinx.coroutines.*
import org.microg.gms.cyclon.DeviceAccount

@RequiresApi(28)
class PasswordAutofillService : AutofillService() {
    private val requests = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    override fun onDestroy() { requests.cancel(); super.onDestroy() }

    private data class FillChoice(val account: Account?, val entry: PasswordView)

    override fun onFillRequest(request: FillRequest, cancellationSignal: CancellationSignal, callback: FillCallback) {
        if (android.os.Build.VERSION.SDK_INT < 28) { callback.onSuccess(null); return }
        val job = requests.launch {
            try {
                val structure = request.fillContexts.lastOrNull()?.structure ?: throw ProtocolException()
                if (isAutofillExcludedPackage(structure.activityComponent?.packageName)) {
                    if (!cancellationSignal.isCanceled) callback.onSuccess(null)
                    return@launch
                }
                val target = PasswordAutofillTarget.parse(this@PasswordAutofillService, structure)
                if (isAutofillExcludedPackage(target.packageName)) {
                    if (!cancellationSignal.isCanceled) callback.onSuccess(null)
                    return@launch
                }
                // Compatibility mode reconstructs the URL from accessibility text. Only
                // Chrome's native virtual structure may select a website credential.
                if (target.isBrowser && (request.flags and FillRequest.FLAG_COMPATIBILITY_MODE_REQUEST) != 0) throw SecurityException()

                val response = FillResponse.Builder()
                val tickets = PasswordRequestTickets(this@PasswordAutofillService)
                val targetLabel = formatAutofillTarget(this@PasswordAutofillService, target.realm, target.packageName)
                val onDeviceLabel = getString(R.string.passwords_on_device)
                val fallbackFillLabel = getString(R.string.passwords_fill)
                val vaults: List<Pair<Account?, PasswordVault>> = listOf(null to DevicePasswordVault(this@PasswordAutofillService)) +
                    DeviceAccount.visible(this@PasswordAutofillService, AccountManager.get(this@PasswordAutofillService).getAccountsByType("com.google")).mapNotNull { account ->
                        runCatching { account to PasswordRepository(this@PasswordAutofillService, account) }.getOrNull()
                    }

                val saveCandidates = mutableListOf<SaveVaultCandidate>()
                val choices = mutableListOf<FillChoice>()
                val activeVaults = linkedSetOf<String?>()

                vaults.forEach { (account, repo) ->
                    try {
                        val ready = if (repo is PasswordRepository) {
                            repo.enabled && repo.store.locked { it.load().metadata != null }
                        } else {
                            repo.enabled
                        }
                        if (ready) {
                            val entries = repo.list()
                            activeVaults += account?.name
                            val matcher = PasswordAffiliationMatcher(this@PasswordAutofillService, repo)
                            if (entries.none { it.data.blocked && it.data.realm == target.realm }) {
                                saveCandidates += SaveVaultCandidate(account?.name, hasExistingMatch = false)
                            }
                            entries.filter { matcher.canFill(it.data, target.realm) }.take(100).forEach { entry ->
                                choices += FillChoice(account, entry)
                            }
                        }
                    } catch (failure: CancellationException) { throw failure }
                    catch (_: Exception) { /* A locked account must not suppress another available vault. */ }
                }

                val multipleVaults = activeVaults.size > 1
                choices.forEach { (account, entry) ->
                    val (primary, secondary) = formatAutofillFillPresentation(
                        username = entry.data.username,
                        targetLabel = targetLabel,
                        fallbackLabel = fallbackFillLabel,
                        accountName = account?.name,
                        onDeviceLabel = onDeviceLabel,
                        multipleVaults = multipleVaults,
                    )
                    val presentation = RemoteViews(packageName, R.layout.password_autofill_item).apply {
                        setTextViewText(R.id.autofill_item_title, primary)
                        if (secondary != null) {
                            setTextViewText(R.id.autofill_item_subtitle, secondary)
                            setViewVisibility(R.id.autofill_item_subtitle, View.VISIBLE)
                        } else {
                            setViewVisibility(R.id.autofill_item_subtitle, View.GONE)
                        }
                    }
                    val auth = tickets.issueAutofill(account, entry.id, target.realm, target.caller, false, target.payload(false))
                    @Suppress("DEPRECATION")
                    val dataset = Dataset.Builder(presentation).setValue(target.passwordId, null).apply {
                        target.usernameId?.let { setValue(it, null) }
                        setAuthentication(auth.intentSender)
                    }.build()
                    response.addDataset(dataset)
                }

                val saveDecision = chooseAutofillSaveVault(saveCandidates)
                val canSave = saveDecision !is AutofillSaveDecision.None
                if (canSave) {
                    val saveTypes = SaveInfo.SAVE_DATA_TYPE_PASSWORD or
                        if (target.usernameId != null) SaveInfo.SAVE_DATA_TYPE_USERNAME else 0
                    val ids = listOfNotNull(target.usernameId, target.passwordId).toTypedArray()
                    val destination = (saveDecision as? AutofillSaveDecision.Direct)?.let { it.accountName ?: onDeviceLabel }
                    val description = formatAutofillSaveDescription(targetLabel, destination)
                    val builder = SaveInfo.Builder(saveTypes, ids)
                    if (description.isNotEmpty()) builder.setDescription(description)
                    response.setSaveInfo(builder.build())
                }
                if (!cancellationSignal.isCanceled) {
                    callback.onSuccess(if (choices.isNotEmpty() || canSave) response.build() else null)
                }
            } catch (_: Exception) { if (!cancellationSignal.isCanceled) callback.onSuccess(null) }
        }
        cancellationSignal.setOnCancelListener { job.cancel() }
    }

    override fun onSaveRequest(request: SaveRequest, callback: SaveCallback) {
        if (android.os.Build.VERSION.SDK_INT < 28) { callback.onFailure(getString(R.string.passwords_sync_failed)); return }
        requests.launch {
            try {
                val structure = request.fillContexts.last().structure
                if (isAutofillExcludedPackage(structure.activityComponent?.packageName)) {
                    callback.onFailure(getString(R.string.passwords_saving_disabled))
                    return@launch
                }
                val target = PasswordAutofillTarget.parse(this@PasswordAutofillService, structure)
                if (isAutofillExcludedPackage(target.packageName)) {
                    callback.onFailure(getString(R.string.passwords_saving_disabled))
                    return@launch
                }
                if (target.password.isEmpty() || target.password.length > 100_000 || target.username.length > 100_000) throw ProtocolException()
                val candidates = eligibleAutofillSaveVaults(this@PasswordAutofillService, target.realm, target.username)
                when (val decision = chooseAutofillSaveVault(candidates)) {
                    is AutofillSaveDecision.None -> callback.onFailure(getString(R.string.passwords_saving_disabled))
                    is AutofillSaveDecision.Direct -> {
                        val account = decision.accountName?.let { Account(it, "com.google") }
                        saveAutofillCredential(
                            context = this@PasswordAutofillService,
                            account = account,
                            realm = target.realm,
                            username = target.username,
                            password = target.password,
                        )
                        callback.onSuccess()
                    }
                    is AutofillSaveDecision.Choose -> {
                        val intent = PasswordRequestTickets(this@PasswordAutofillService).issueAutofill(
                            null, null, target.realm, target.caller, true, target.payload(true)
                        )
                        callback.onSuccess(intent.intentSender)
                    }
                }
            } catch (_: PasswordSaveBlockedException) {
                callback.onFailure(getString(R.string.passwords_saving_disabled))
            } catch (_: Exception) {
                callback.onFailure(getString(R.string.passwords_sync_failed))
            }
        }
    }
}
