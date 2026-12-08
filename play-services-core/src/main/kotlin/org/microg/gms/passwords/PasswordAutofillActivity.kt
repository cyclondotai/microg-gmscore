/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.passwords

import android.accounts.Account
import android.app.assist.AssistStructure
import android.content.Intent
import android.os.Bundle
import android.service.autofill.Dataset
import android.view.View
import android.view.WindowManager
import android.view.autofill.AutofillId
import android.view.autofill.AutofillManager
import android.view.autofill.AutofillValue
import android.widget.RemoteViews
import androidx.activity.compose.setContent
import androidx.annotation.RequiresApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.microg.gms.cyclon.*
import java.security.MessageDigest

@RequiresApi(28)
class PasswordAutofillActivity : PasswordOwnerActivity() {
    // Opened for the requesting app, on whatever display that app uses.
    override val ownerDisplayOnly get() = false
    private var showPicker by mutableStateOf(false)
    private var busy by mutableStateOf(false)
    private var failed by mutableStateOf(false)
    private var savingBlocked by mutableStateOf(false)
    private var targetLabel by mutableStateOf("")
    private var targetPackage by mutableStateOf<String?>(null)
    private var username by mutableStateOf("")
    /** Ordered destinations: Google accounts first, null ("On this device") last when eligible. */
    private var destinations by mutableStateOf<List<Account?>>(emptyList())
    private var selectedIndex by mutableStateOf(0)
    private var ticket: PasswordRequestTicket? = null
    private var payload: Bundle? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(RESULT_CANCELED)
        window.decorView.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        // CYC-3338 (Thomas, 2026-11-25: never block): a tap on a saved login fills it, and a save opens its choices,
        // without asking for the screen lock first. The phone's assistant could not pass that prompt and had to ask the
        // owner to unlock (founders-03), while Core's own sign-in fills the same logins without it. The ticket still
        // pins the login, the requesting app and its fields; the password goes only into the app it was saved for.
        open()
    }

    override fun onOwnerAuthenticated() = open()

    private fun open() {
        lifecycleScope.launch {
            try {
                val prepared = withContext(Dispatchers.IO) {
                    val tickets = PasswordRequestTickets(this@PasswordAutofillActivity)
                    val selected = tickets.inspect(intent.data)
                    if (selected.mode !in 2..3) throw SecurityException()
                    val fields = PasswordAutofillTarget.unpack(selected.payload ?: throw SecurityException())
                    val caller = PasswordAutofillTarget.recheck(this@PasswordAutofillActivity, fields, selected.realm)
                    val consumed = tickets.consume(intent.data, caller, selected.mode)
                    consumed to fields
                }
                ticket = prepared.first; payload = prepared.second
                if (prepared.first.mode == 2) {
                    fill(prepared.first, prepared.second)
                } else {
                    prepareSave(prepared.first, prepared.second)
                }
            } catch (_: Exception) { finish() }
        }
    }

    private suspend fun prepareSave(selected: PasswordRequestTicket, fields: Bundle) {
        val pkg = fields.getString("package")
        val enteredUsername = fields.getString("username").orEmpty()
        val enteredPassword = fields.getString("password").orEmpty()
        if (enteredPassword.isEmpty()) { finish(); return }
        val candidates = withContext(Dispatchers.IO) {
            eligibleAutofillSaveVaults(this@PasswordAutofillActivity, selected.realm, enteredUsername)
        }
        when (val decision = chooseAutofillSaveVault(candidates)) {
            is AutofillSaveDecision.None -> {
                targetLabel = withContext(Dispatchers.IO) {
                    formatAutofillTarget(this@PasswordAutofillActivity, selected.realm, pkg)
                }
                targetPackage = autofillPackageFromRealm(selected.realm, pkg)
                username = enteredUsername
                destinations = emptyList()
                savingBlocked = true
                presentSheet()
            }
            is AutofillSaveDecision.Direct -> {
                try {
                    withContext(Dispatchers.IO) {
                        PasswordAutofillTarget.recheck(this@PasswordAutofillActivity, fields, selected.realm)
                        val account = decision.accountName?.let { Account(it, "com.google") }
                        saveAutofillCredential(
                            context = this@PasswordAutofillActivity,
                            account = account,
                            realm = selected.realm,
                            username = enteredUsername,
                            password = enteredPassword,
                        )
                    }
                    setResult(RESULT_OK); finish()
                } catch (_: PasswordSaveBlockedException) {
                    targetLabel = withContext(Dispatchers.IO) {
                        formatAutofillTarget(this@PasswordAutofillActivity, selected.realm, pkg)
                    }
                    targetPackage = autofillPackageFromRealm(selected.realm, pkg)
                    username = enteredUsername
                    destinations = emptyList()
                    savingBlocked = true
                    presentSheet()
                } catch (_: Exception) { finish() }
            }
            is AutofillSaveDecision.Choose -> {
                targetLabel = withContext(Dispatchers.IO) {
                    formatAutofillTarget(this@PasswordAutofillActivity, selected.realm, pkg)
                }
                targetPackage = autofillPackageFromRealm(selected.realm, pkg)
                username = enteredUsername
                destinations = decision.accountNames.map { name -> name?.let { Account(it, "com.google") } }
                selectedIndex = 0
                savingBlocked = false
                presentSheet()
            }
        }
    }

    private fun presentSheet() {
        if (isFinishing || isDestroyed) return
        showPicker = true
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.setDimAmount(0.45f)
        setContent {
            CyclonMaterialTheme(settingsLook = true) {
                AutofillSaveSheet(
                    targetLabel = targetLabel,
                    targetPackage = targetPackage,
                    username = username,
                    destinations = destinations,
                    selectedIndex = selectedIndex,
                    busy = busy,
                    failed = failed,
                    savingBlocked = savingBlocked,
                    onSelect = { selectedIndex = it },
                    onSave = {
                        val account = destinations.getOrNull(selectedIndex)
                        if (destinations.isNotEmpty()) save(account)
                    },
                    onDismiss = { if (!busy) finish() },
                )
            }
        }
    }

    private suspend fun fill(selected: PasswordRequestTicket, fields: Bundle) {
        @Suppress("DEPRECATION")
        val structure = intent.getParcelableExtra<AssistStructure>(AutofillManager.EXTRA_ASSIST_STRUCTURE) ?: throw SecurityException()
        val current = PasswordAutofillTarget.parse(this, structure)
        @Suppress("DEPRECATION")
        val usernameId = fields.getParcelable<AutofillId>("usernameId")
        @Suppress("DEPRECATION")
        val passwordId = fields.getParcelable<AutofillId>("passwordId") ?: throw SecurityException()
        if (!MessageDigest.isEqual(current.caller, selected.caller) || current.realm != selected.realm ||
            current.usernameId != usernameId || current.passwordId != passwordId) throw SecurityException()
        val entry = withContext(Dispatchers.IO) {
            val vault: PasswordVault = selected.account?.let { PasswordRepository(this@PasswordAutofillActivity, it) }
                ?: DevicePasswordVault(this@PasswordAutofillActivity)
            val matcher = PasswordAffiliationMatcher(this@PasswordAutofillActivity, vault)
            vault.list()
                .singleOrNull { it.id == selected.tag && matcher.canFill(it.data, selected.realm) } ?: throw VaultLockedException()
        }
        val presentation = RemoteViews(packageName, android.R.layout.simple_list_item_1).apply { setTextViewText(android.R.id.text1, getString(R.string.passwords_fill)) }
        @Suppress("DEPRECATION")
        val dataset = Dataset.Builder(presentation).setValue(passwordId, AutofillValue.forText(entry.data.password)).apply {
            usernameId?.let { setValue(it, AutofillValue.forText(entry.data.username)) }
        }.build()
        setResult(RESULT_OK, Intent().putExtra(AutofillManager.EXTRA_AUTHENTICATION_RESULT, dataset)); finish()
    }

    private fun save(account: Account?) {
        if (busy) return
        val selected = ticket ?: return
        val fields = payload ?: return
        busy = true; failed = false; savingBlocked = false
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    PasswordAutofillTarget.recheck(this@PasswordAutofillActivity, fields, selected.realm)
                    val enteredUsername = fields.getString("username") ?: throw SecurityException()
                    val enteredPassword = fields.getString("password")?.takeIf { it.isNotEmpty() } ?: throw SecurityException()
                    saveAutofillCredential(
                        context = this@PasswordAutofillActivity,
                        account = account,
                        realm = selected.realm,
                        username = enteredUsername,
                        password = enteredPassword,
                    )
                }
                setResult(RESULT_OK); finish()
            } catch (_: PasswordSaveBlockedException) { savingBlocked = true }
            catch (_: Exception) { failed = true } finally { busy = false }
        }
    }

    override fun onOwnerAuthenticationFailed() { finish() }
    override fun onOwnerLocked() {
        val wasOpen = showPicker
        showPicker = false; savingBlocked = false; failed = false
        ticket?.payload?.fill(0); ticket = null; payload?.clear(); payload = null; destinations = emptyList()
        if (wasOpen && !isFinishing) finish()
    }
}

@Composable
private fun AutofillSaveSheet(
    targetLabel: String,
    targetPackage: String?,
    username: String,
    destinations: List<Account?>,
    selectedIndex: Int,
    busy: Boolean,
    failed: Boolean,
    savingBlocked: Boolean,
    onSelect: (Int) -> Unit,
    onSave: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetShape = RoundedCornerShape(30.dp)
    val page = Cyclon.page
    val p = Cyclon.palette
    val backdropInteraction = remember { MutableInteractionSource() }
    val cardInteraction = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .clickable(interactionSource = backdropInteraction, indication = null, onClick = onDismiss)
            .navigationBarsPadding()
            .padding(horizontal = 8.dp, vertical = 8.dp),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .clip(sheetShape)
                .clickable(interactionSource = cardInteraction, indication = null, onClick = {}),
            shape = sheetShape,
            color = page.sheet,
            contentColor = p.ink,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(top = 24.dp, bottom = 16.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = CyclonTextInset),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    if (targetLabel.isNotBlank()) {
                        CyclonMonogram(targetLabel, targetPackage, size = 40.dp)
                    }
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = if (targetLabel.isNotBlank()) stringResource(R.string.passwords_save_for, targetLabel)
                            else stringResource(R.string.passwords_save_prompt_title),
                            style = MaterialTheme.typography.headlineSmall,
                            color = p.ink,
                            modifier = Modifier.semantics { heading() },
                        )
                        if (username.isNotBlank()) {
                            Text(
                                text = username,
                                style = MaterialTheme.typography.bodyMedium,
                                color = p.muted,
                                modifier = Modifier.padding(top = 2.dp),
                            )
                        }
                    }
                }
                if (destinations.isNotEmpty()) {
                    Text(
                        text = stringResource(R.string.passwords_save_choose_account),
                        style = MaterialTheme.typography.bodyMedium,
                        color = p.muted,
                        modifier = Modifier.padding(start = CyclonTextInset, end = CyclonTextInset, top = 12.dp, bottom = 6.dp),
                    )
                    CyclonGroup(Modifier.padding(top = 2.dp)) {
                        destinations.forEachIndexed { index, account ->
                            val label = account?.name ?: stringResource(R.string.passwords_on_device)
                            val summary = stringResource(
                                if (account != null) R.string.passwords_storage_account
                                else R.string.passwords_on_device_summary
                            )
                            CyclonChoiceRow(
                                title = label,
                                explanation = summary,
                                selected = index == selectedIndex,
                                enabled = !busy,
                                onSelect = { onSelect(index) },
                            )
                        }
                    }
                }
                if (failed) {
                    Text(
                        text = stringResource(R.string.passwords_sync_failed),
                        style = MaterialTheme.typography.bodyMedium,
                        color = p.error,
                        modifier = Modifier.padding(horizontal = CyclonTextInset, vertical = 8.dp),
                    )
                }
                if (savingBlocked) {
                    Text(
                        text = stringResource(R.string.passwords_saving_disabled),
                        style = MaterialTheme.typography.bodyMedium,
                        color = p.muted,
                        modifier = Modifier.padding(horizontal = CyclonTextInset, vertical = 12.dp),
                    )
                }
                CyclonProgress(busy, Modifier.padding(horizontal = CyclonTextInset, vertical = 4.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = CyclonTextInset, top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CyclonTextAction(
                        text = stringResource(android.R.string.cancel),
                        enabled = !busy,
                        onClick = onDismiss,
                    )
                    if (destinations.isNotEmpty() && !savingBlocked) {
                        CyclonInkButton(
                            text = stringResource(R.string.passwords_save),
                            enabled = !busy,
                            onClick = onSave,
                        )
                    }
                }
            }
        }
    }
}
