/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.passwords

import android.accounts.Account
import android.accounts.AccountManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.SystemClock
import android.service.autofill.*
import androidx.annotation.RequiresApi
import com.google.android.gms.R
import kotlinx.coroutines.*
import org.microg.gms.cyclon.DeviceAccount

@RequiresApi(28)
class PasswordAutofillService : AutofillService() {
    private val requests = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    override fun onDestroy() { requests.cancel(); super.onDestroy() }

    private data class FillChoice(val account: Account?, val id: String, val data: PasswordData)

    override fun onFillRequest(request: FillRequest, cancellationSignal: CancellationSignal, callback: FillCallback) {
        if (android.os.Build.VERSION.SDK_INT < 28) { callback.onSuccess(null); return }
        val job = requests.launch {
            try {
                val structure = request.fillContexts.lastOrNull()?.structure ?: throw ProtocolException()
                val target = PasswordAutofillTarget.parse(this@PasswordAutofillService, structure)
                // Never offer to save credentials under Cyclon's own launcher/core/GMS packages, while still letting
                // eligible fill datasets serve fields that opt into autofill (e.g. Launcher's SecureEntryActivity).
                val saveExcluded = isAutofillExcludedPackage(structure.activityComponent?.packageName) ||
                    isAutofillExcludedPackage(target.packageName)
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
                val budget = NetworkBudget(elapsedRealtime = SystemClock::elapsedRealtime)
                val links = PasswordAssetLinks(applicationContext)

                vaults.forEach { (account, repo) ->
                    try {
                        if (repo.enabled) {
                            val lookup = repo.readLookupSnapshot()
                            activeVaults += account?.name
                            val matcher = PasswordAffiliationMatcher(this@PasswordAutofillService, repo, lookup.snapshot, budget, links)
                            if (lookup.entries.none { it.second.blocked && it.second.realm == target.realm }) {
                                saveCandidates += SaveVaultCandidate(account?.name, hasExistingMatch = false)
                            }
                            lookup.entries.filter { matcher.canFill(it.second, target.realm) }.take(100).forEach { (tag, data) ->
                                choices += FillChoice(account, tag, data)
                            }
                        }
                    } catch (failure: CancellationException) { throw failure }
                    catch (_: Exception) { /* A locked account must not suppress another available vault. */ }
                }

                val multipleVaults = activeVaults.size > 1
                // Keyboard chips: Android uses inline UI for the whole FillResponse once any dataset carries an inline
                // presentation and skips datasets without one. Use inline chips only when every login fits and builds
                // cleanly; otherwise keep menu-only presentations so the scrollable dropdown exposes every login.
                val inlineRequest = request.inlineSuggestionsRequest
                val inlineSpecs = inlineRequest?.inlinePresentationSpecs.orEmpty()
                val inlineLimit = if (inlineSpecs.isEmpty()) 0 else inlineRequest?.maxSuggestionCount ?: 0
                val ordered = prioritizeAutofillChoices(choices) { (_, _, data) ->
                    AutofillChoiceRank(
                        exactRealm = data.realm == target.realm,
                        recencyMicros = maxOf(data.createdWindowsMicros, data.passwordModifiedWindowsMicros),
                    )
                }
                val fillTexts = ordered.map { (account, _, data) ->
                    formatAutofillFillText(
                        username = data.username,
                        targetLabel = targetLabel,
                        fallbackLabel = fallbackFillLabel,
                        accountName = account?.name,
                        onDeviceLabel = onDeviceLabel,
                        multipleVaults = multipleVaults,
                    )
                }
                val inlinePresentations = if (shouldUseAutofillInlineSuggestions(ordered.size, inlineLimit)) {
                    val attribution = autofillInlineAttribution(this@PasswordAutofillService)
                    val built = fillTexts.mapIndexed { index, text ->
                        runCatching {
                            autofillInlinePresentation(
                                this@PasswordAutofillService,
                                inlineSpecs[minOf(index, inlineSpecs.lastIndex)],
                                text,
                                attribution,
                            )
                        }.getOrNull()
                    }
                    if (built.all { it != null }) built else null
                } else null
                var addedDatasets = 0
                ordered.forEachIndexed { index, (account, entryId, data) ->
                    val text = fillTexts[index]
                    val auth = runCatching {
                        tickets.issueAutofill(account, entryId, target.realm, target.caller, false, target.payload(false))
                    }.getOrNull() ?: return@forEachIndexed
                    val inline = inlinePresentations?.get(index)
                    val presentations = Presentations.Builder()
                        .setMenuPresentation(autofillMenuPresentation(this@PasswordAutofillService, text))
                        .apply { inline?.let { setInlinePresentation(it) } }
                        .build()
                    val dataset = Dataset.Builder(presentations)
                        .setField(target.passwordId, Field.Builder().build())
                        .apply {
                            // Keeps this login on screen while the owner types the start of its username; without a
                            // filter Android hides every value-less (authenticated) dataset on the first keystroke.
                            target.usernameId?.let { id ->
                                val filter = buildUsernamePrefixFilter(data.username)
                                setField(id, Field.Builder().apply { if (filter != null) setFilter(filter) }.build())
                            }
                        }
                        .setAuthentication(auth.intentSender)
                        .build()
                    response.addDataset(dataset)
                    addedDatasets++
                }

                val saveDecision = if (saveExcluded) AutofillSaveDecision.None else chooseAutofillSaveVault(saveCandidates)
                val destination = formatAutofillSaveDestination(
                    decision = saveDecision,
                    googleAccountCount = saveCandidates.count { it.accountName != null },
                    onDeviceLabel = onDeviceLabel,
                    syncedLabel = getString(R.string.passwords_synced_to_google),
                    chooseLabel = getString(R.string.passwords_save_choose_next),
                )
                val canSave = destination != null
                if (destination != null) {
                    val saveTypes = SaveInfo.SAVE_DATA_TYPE_PASSWORD or
                        if (target.usernameId != null) SaveInfo.SAVE_DATA_TYPE_USERNAME else 0
                    val ids = listOfNotNull(target.usernameId, target.passwordId).toTypedArray()
                    val card = runCatching {
                        autofillSaveCard(
                            context = this@PasswordAutofillService,
                            targetLabel = targetLabel,
                            iconPackage = autofillPackageFromRealm(target.realm, target.packageName),
                            usernameId = target.usernameId,
                            destination = destination,
                        )
                    }.getOrNull()
                    // setDescription and setCustomDescription exclude each other: the plain line only if the card failed.
                    val builder = SaveInfo.Builder(saveTypes, ids)
                    if (card != null) builder.setCustomDescription(card)
                    else builder.setDescription(formatAutofillSaveDescription(targetLabel, destination))
                    response.setSaveInfo(builder.build())
                    // Record the promised save mode/vault so onSaveRequest never silently saves elsewhere if vault state
                    // or save-time matching differs from what the native Save sheet displayed.
                    when (saveDecision) {
                        is AutofillSaveDecision.Direct -> response.setClientState(Bundle().apply {
                            putBoolean(AUTOFILL_CLIENT_STATE_PROMISED_DIRECT, true)
                            saveDecision.accountName?.let { putString(AUTOFILL_CLIENT_STATE_PROMISED_ACCOUNT, it) }
                        })
                        is AutofillSaveDecision.Choose -> response.setClientState(Bundle().apply {
                            putBoolean(AUTOFILL_CLIENT_STATE_PROMISED_CHOOSE, true)
                        })
                        AutofillSaveDecision.None -> Unit
                    }
                    // The sheet's own 60dp provider icon only repeats the card's app icon.
                    if (Build.VERSION.SDK_INT >= 34) response.setShowSaveDialogIcon(false)
                }
                if (!cancellationSignal.isCanceled) {
                    callback.onSuccess(if (addedDatasets > 0 || canSave) response.build() else null)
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
                val clientState = request.clientState
                val hasPromisedDirect = clientState?.getBoolean(AUTOFILL_CLIENT_STATE_PROMISED_DIRECT, false) == true
                val hasPromisedChoose = clientState?.getBoolean(AUTOFILL_CLIENT_STATE_PROMISED_CHOOSE, false) == true
                val promisedAccount = if (hasPromisedDirect) clientState?.getString(AUTOFILL_CLIENT_STATE_PROMISED_ACCOUNT) else null
                val rawDecision = chooseAutofillSaveVault(candidates)
                val decision = reconcileAutofillSaveDecision(
                    rawDecision,
                    candidates,
                    hasPromisedDirect,
                    promisedAccount,
                    hasPromisedChoose = hasPromisedChoose,
                )
                fun openChooser() {
                    val intent = PasswordRequestTickets(this@PasswordAutofillService).issueAutofill(
                        null, null, target.realm, target.caller, true, target.payload(true, forceChoose = true)
                    )
                    callback.onSuccess(intent.intentSender)
                }
                when (decision) {
                    is AutofillSaveDecision.None -> callback.onFailure(getString(R.string.passwords_saving_disabled))
                    is AutofillSaveDecision.Direct -> {
                        val account = decision.accountName?.let { Account(it, "com.google") }
                        try {
                            saveAutofillCredential(
                                context = this@PasswordAutofillService,
                                account = account,
                                realm = target.realm,
                                username = target.username,
                                password = target.password,
                            )
                            callback.onSuccess()
                        } catch (blocked: PasswordSaveBlockedException) {
                            throw blocked
                        } catch (_: Exception) {
                            // Direct save failure via callback.onFailure is silent on current Android; fall back to
                            // the chooser sheet so the owner can see the failure or retry.
                            openChooser()
                        }
                    }
                    is AutofillSaveDecision.Choose -> openChooser()
                }
            } catch (_: PasswordSaveBlockedException) {
                callback.onFailure(getString(R.string.passwords_saving_disabled))
            } catch (_: Exception) {
                callback.onFailure(getString(R.string.passwords_save_failed))
            }
        }
    }
}
