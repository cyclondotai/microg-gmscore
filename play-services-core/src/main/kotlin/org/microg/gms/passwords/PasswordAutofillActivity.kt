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
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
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
    /** The sheet slides up when shown and back down before the activity finishes ([closeSheet]). */
    private val sheetState = MutableTransitionState(false)
    private var closing by mutableStateOf(false)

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
        val forceChoose = fields.getBoolean(AUTOFILL_PAYLOAD_FORCE_CHOOSE, false)
        val decision = if (forceChoose) {
            val all = orderAutofillVaultAccounts(candidates.map { it.accountName })
            if (all.isNotEmpty()) AutofillSaveDecision.Choose(all) else AutofillSaveDecision.None
        } else {
            chooseAutofillSaveVault(candidates)
        }
        when (decision) {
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
        sheetState.targetState = true
        setContent {
            CyclonMaterialTheme(settingsLook = true) {
                AutofillSaveSheet(
                    visibleState = sheetState,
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
                    onDismiss = { if (!busy) closeSheet() },
                )
                // Finish once the slide-down has played, so the sheet leaves as smoothly as it came.
                if (closing && sheetState.isIdle && !sheetState.currentState) {
                    LaunchedEffect(Unit) { if (!isFinishing) finish() }
                }
            }
        }
    }

    private fun closeSheet() {
        if (closing) return
        if (!showPicker) { finish(); return }
        closing = true
        sheetState.targetState = false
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
            val matched = vault.list()
                .singleOrNull { it.id == selected.tag && matcher.canFill(it.data, selected.realm) } ?: throw VaultLockedException()
            val now = System.currentTimeMillis()
            runCatching {
                vault.upsert(Proto.field(1, matched.data.withLastUsed(now).withLastFilled(now).encode()))
            }
            matched
        }
        val presentation = RemoteViews(packageName, android.R.layout.simple_list_item_1).apply { setTextViewText(android.R.id.text1, getString(R.string.passwords_fill)) }
        @Suppress("DEPRECATION")
        val dataset = Dataset.Builder(presentation).setValue(passwordId, AutofillValue.forText(entry.data.password)).apply {
            usernameId?.let { setValue(it, AutofillValue.forText(entry.data.username)) }
        }.build()
        setResult(RESULT_OK, Intent().putExtra(AutofillManager.EXTRA_AUTHENTICATION_RESULT, dataset)); finish()
    }

    private fun save(account: Account?) {
        if (busy || closing) return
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
                setResult(RESULT_OK); closeSheet()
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


/** The Cyclon app's SecretSheet colours (cy.css --sheet2, --ink, --ink2, --ink3, --hair), so every save prompt matches. */
private class AutofillSheetColors(dark: Boolean) {
    private val tint = if (dark) Color.White else Color(0xFF0B0B14)
    val sheet = if (dark) Color(0xFF17171E) else Color.White
    val ink = if (dark) Color.White else Color(0xFF0B0B14)
    val ink2 = if (dark) Color(0xFFCFCFE0) else Color(0xFF474752)
    val ink3 = if (dark) Color(0xFF9D9DB6) else Color(0xFF6B6B7A)
    val onInk = if (dark) Color(0xFF0B0B14) else Color.White
    val hair = tint.copy(alpha = if (dark) .10f else .08f)
    val divider = tint.copy(alpha = .08f)
    val well = tint.copy(alpha = if (dark) .09f else .06f)
    val ring = tint.copy(alpha = .28f)
    val error = if (dark) Color(0xFFFF6B5E) else Color(0xFFD7392B)
}

/**
 * The save sheet, shown only when the owner must choose where a password goes (two or more synced Google accounts),
 * or when saving here is off: a floating sheet with the app's icon and question, the vaults as flat radio rows right
 * on the sheet, and Not now beside an ink Save pill. It slides up from the bottom edge and back down.
 */
@Composable
private fun AutofillSaveSheet(
    visibleState: MutableTransitionState<Boolean>,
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
    val dark = Cyclon.page.dark
    val c = remember(dark) { AutofillSheetColors(dark) }
    val sheetShape = RoundedCornerShape(32.dp)
    val backdropInteraction = remember { MutableInteractionSource() }
    val cardInteraction = remember { MutableInteractionSource() }
    val choosing = destinations.isNotEmpty() && !savingBlocked
    val label = targetLabel.trim()
    val title = when {
        savingBlocked && label.isNotEmpty() -> stringResource(R.string.passwords_saving_off_for, label)
        savingBlocked -> stringResource(R.string.passwords_saving_off)
        label.isNotEmpty() -> stringResource(R.string.passwords_save_where, label)
        else -> stringResource(R.string.passwords_save_where_generic)
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .clickable(interactionSource = backdropInteraction, indication = null, onClick = onDismiss)
            .navigationBarsPadding()
            .padding(8.dp),
        contentAlignment = Alignment.BottomCenter,
    ) {
        AnimatedVisibility(
            visibleState = visibleState,
            enter = slideInVertically(tween(300, easing = LinearOutSlowInEasing)) { it } + fadeIn(tween(200)),
            exit = slideOutVertically(tween(200, easing = FastOutLinearInEasing)) { it } + fadeOut(tween(180)),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(sheetShape)
                    .background(c.sheet)
                    .border(1.dp, c.hair, sheetShape)
                    .clickable(interactionSource = cardInteraction, indication = null, onClick = {})
                    .verticalScroll(rememberScrollState())
                    .padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 16.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    SheetAppIcon(label, targetPackage, 42.dp, c)
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = title,
                            style = sheetText(19.5f, FontWeight.SemiBold, lineHeight = 24f, tracking = -.022f),
                            color = c.ink,
                            modifier = Modifier.semantics { heading() },
                        )
                        if (username.isNotBlank()) {
                            Text(
                                text = username,
                                style = sheetText(14f, lineHeight = 19f),
                                color = c.ink3,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(top = 3.dp),
                            )
                        }
                    }
                }
                if (choosing) {
                    Column(Modifier.padding(top = 16.dp).selectableGroup()) {
                        SheetDivider(c)
                        destinations.forEachIndexed { index, account ->
                            if (index > 0) SheetDivider(c)
                            SheetAccountRow(account, selected = index == selectedIndex, enabled = !busy, c = c) { onSelect(index) }
                        }
                    }
                }
                if (failed) {
                    Text(
                        text = stringResource(R.string.passwords_save_failed),
                        style = sheetText(14f, lineHeight = 19f),
                        color = c.error,
                        modifier = Modifier
                            .padding(start = 2.dp, top = 14.dp)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = if (choosing) 16.dp else 20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (!choosing) {
                        SheetInkPill(stringResource(R.string.passwords_close), Modifier.weight(1f), enabled = true, c = c, onClick = onDismiss)
                    } else {
                        SheetQuietButton(stringResource(R.string.passwords_not_now), enabled = !busy, c = c, onClick = onDismiss)
                        SheetInkPill(
                            text = stringResource(if (failed) R.string.passwords_try_again else R.string.passwords_save),
                            modifier = Modifier.weight(1f),
                            enabled = !busy,
                            c = c,
                            onClick = onSave,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun sheetText(size: Float, weight: FontWeight = FontWeight.Normal, lineHeight: Float = size * 1.3f, tracking: Float = 0f) =
    MaterialTheme.typography.bodyLarge.copy(fontSize = size.sp, fontWeight = weight, lineHeight = lineHeight.sp, letterSpacing = tracking.em)

/** The app's own icon in a rounded square, or the first letter of [label] (a website) in a quiet tile. */
@Composable
private fun SheetAppIcon(label: String, packageName: String?, size: Dp, c: AutofillSheetColors) {
    val context = LocalContext.current
    val px = with(LocalDensity.current) { size.roundToPx() }
    var icon by remember(packageName, px) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(packageName, px) {
        if (packageName != null) icon = withContext(Dispatchers.IO) { renderAppIconBitmap(context, packageName, px)?.asImageBitmap() }
    }
    val shape = RoundedCornerShape(size * .28f)
    val bitmap = icon
    if (bitmap != null) {
        Image(bitmap, contentDescription = null, modifier = Modifier.size(size).clip(shape))
    } else {
        Box(Modifier.size(size).clip(shape).background(c.well).border(1.dp, c.hair, shape), contentAlignment = Alignment.Center) {
            Text(autofillMonogramLetter(label), style = sheetText(17f, FontWeight.SemiBold, lineHeight = 20f), color = c.ink2)
        }
    }
}

@Composable
private fun SheetDivider(c: AutofillSheetColors) {
    Box(Modifier.fillMaxWidth().height(1.dp).background(c.divider))
}

/** One vault as a flat radio row: its letter (or a phone), its name, and "Only on this phone" for this device only. */
@Composable
private fun SheetAccountRow(account: Account?, selected: Boolean, enabled: Boolean, c: AutofillSheetColors, onSelect: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = onSelect)
            .heightIn(min = 52.dp)
            .padding(horizontal = 2.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.size(28.dp).clip(CircleShape).background(c.well), contentAlignment = Alignment.Center) {
            if (account != null) {
                Text(autofillMonogramLetter(account.name), style = sheetText(12.5f, FontWeight.SemiBold, lineHeight = 14f), color = c.ink2)
            } else {
                SheetPhoneGlyph(c.ink2)
            }
        }
        Column(Modifier.weight(1f)) {
            Text(
                text = account?.name ?: stringResource(R.string.passwords_on_device),
                style = sheetText(15f, FontWeight.Medium, lineHeight = 19f),
                color = if (enabled) c.ink else c.ink3,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (account == null) {
                Text(
                    text = stringResource(R.string.passwords_on_device_summary),
                    style = sheetText(12.5f, lineHeight = 16f),
                    color = c.ink3,
                    modifier = Modifier.padding(top = 1.dp),
                )
            }
        }
        Box(Modifier.size(20.dp).border(1.5.dp, if (selected) c.ink else c.ring, CircleShape), contentAlignment = Alignment.Center) {
            if (selected) Box(Modifier.size(10.dp).clip(CircleShape).background(c.ink))
        }
    }
}

/** A 14dp phone outline: "On this device" where an account shows its letter. */
@Composable
private fun SheetPhoneGlyph(color: Color) {
    Canvas(Modifier.size(14.dp)) {
        val unit = size.width / 24f
        val stroke = 2f * unit
        drawRoundRect(color, Offset(6f * unit, 3f * unit), Size(12f * unit, 18f * unit), CornerRadius(2f * unit), style = Stroke(stroke))
        drawLine(color, Offset(10f * unit, 17f * unit), Offset(14f * unit, 17f * unit), stroke)
    }
}

/** The primary action, as SecretSheet's: a full 54dp ink pill with on-ink text. */
@Composable
private fun SheetInkPill(text: String, modifier: Modifier, enabled: Boolean, c: AutofillSheetColors, onClick: () -> Unit) {
    Box(
        modifier = modifier
            .heightIn(min = 54.dp)
            .alpha(if (enabled) 1f else .38f)
            .clip(RoundedCornerShape(27.dp))
            .background(c.ink)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 22.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = sheetText(16.5f, FontWeight.SemiBold, lineHeight = 18f, tracking = -.008f), color = c.onInk)
    }
}

/** The quiet action beside the pill, as SecretSheet's Not now: text only, a 48dp target. */
@Composable
private fun SheetQuietButton(text: String, enabled: Boolean, c: AutofillSheetColors, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = sheetText(15.5f, FontWeight.SemiBold, lineHeight = 18f), color = if (enabled) c.ink2 else c.ink3)
    }
}
