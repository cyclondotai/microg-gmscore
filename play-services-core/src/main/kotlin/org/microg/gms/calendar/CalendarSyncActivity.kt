/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.calendar

import org.microg.gms.cyclon.DeviceAccount
import android.Manifest
import android.accounts.*
import android.content.ContentResolver
import android.content.Intent
import android.provider.Settings
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.R
import kotlinx.coroutines.*
import org.microg.gms.cyclon.CyclonMaterialTheme
import org.microg.gms.cyclon.CyclonOutlinedButton
import org.microg.gms.cyclon.CyclonTextButton
import java.util.concurrent.TimeUnit
import java.text.DateFormat
import java.util.Date

class CalendarSyncActivity : ComponentActivity() {
    private var pending: Account? = null
    private var pendingTwoWay = false
    /** What the pending authorization completes: the Two-way switch (saves the owner's two-way choice), Reconnect (changes no
     * choice), or the Sync switch (saves on, keeps two-way by default unless the owner chose a mode). */
    private enum class Action { SYNC, TWO_WAY, RECONNECT }
    private var pendingAction = Action.SYNC
    private var busy by mutableStateOf(false)
    private var failed by mutableStateOf(false)
    private var revision by mutableStateOf(0)
    /** The account whose switch to download only was refused because of unsent changes (CYC-2073). */
    private var leaveRefused: Account? by mutableStateOf(null)
    private var authFuture: AccountManagerFuture<Bundle>? = null
    private val permissions = arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
    private val permissionRequest = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val account = pending
        if (account != null && permissions.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }) authorize(account, pendingTwoWay, pendingAction)
        else { pending = null; busy = false; failed = true }
    }
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContent { CyclonMaterialTheme { Surface(Modifier.fillMaxSize()) {
            LaunchedEffect(Unit) { while (true) { delay(3_000); revision++ } }
            // Opening this screen also decides again who keeps the calendar in sync (CYC-2073).
            LaunchedEffect(Unit) { withContext(Dispatchers.IO) { runCatching { CalendarHandoverWorker.evaluate(this@CalendarSyncActivity) } }; revision++ }
            Column(Modifier.verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                CyclonTextButton(onClick = { finish() }) { Text(stringResource(R.string.cyclon_back)) }
                Text(stringResource(R.string.cyclon_calendar_title), style = MaterialTheme.typography.headlineSmall)
                Text(stringResource(R.string.cyclon_calendar_description))
                if (failed) Text(stringResource(R.string.cyclon_calendar_enable_failed))
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                @Suppress("UNUSED_EXPRESSION")
                revision
                // Google Calendar's own adapter keeps the store in sync: ours has no switches until it hands back, and each account
                // shows Android's own switch for it, which that adapter follows too. The owner's saved choices for ours stay.
                val google = CalendarHandover.steppedAside(this@CalendarSyncActivity)
                if (google) Text(stringResource(R.string.cyclon_calendar_google_sync))
                CalendarHandover.reason(this@CalendarSyncActivity)?.let { (reason, account) ->
                    when (reason) {
                        "two_way" -> Text(stringResource(R.string.cyclon_calendar_google_two_way, account ?: ""))
                        "no_access" -> Text(stringResource(R.string.cyclon_calendar_google_no_access, account ?: ""))
                        "cleanup" -> Text(stringResource(R.string.cyclon_calendar_google_cleanup))
                        "unclaimed" -> Text(stringResource(R.string.cyclon_calendar_google_unclaimed))
                        "stalled" -> Text(stringResource(R.string.cyclon_calendar_google_stalled, account ?: ""))
                    }
                }
                val accounts = DeviceAccount.visible(this@CalendarSyncActivity, AccountManager.get(this@CalendarSyncActivity).getAccountsByType("com.google"))
                    .sortedBy { it.name != intent.getStringExtra("account_name") }
                if (accounts.isEmpty()) Text(stringResource(R.string.contacts_sync_no_accounts))
                if (google) for (account in accounts.take(100)) {
                    val prefs = CalendarSyncPreferences(this@CalendarSyncActivity, account)
                    Text(account.name, style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(if (prefs.googleSyncs) R.string.cyclon_calendar_google_account_on else R.string.cyclon_calendar_google_account_off))
                    if (!prefs.googleSyncs) CyclonOutlinedButton(onClick = {
                        runCatching { startActivity(Intent(Settings.ACTION_SYNC_SETTINGS)) }
                    }) { Text(stringResource(R.string.cyclon_sync_open_android_sync)) }
                    HorizontalDivider()
                }
                if (!google) for (account in accounts.take(100)) {
                    val prefs = CalendarSyncPreferences(this@CalendarSyncActivity, account)
                    Text(account.name, style = MaterialTheme.typography.titleMedium)
                    Row {
                        Switch(checked = prefs.enabled, enabled = !busy, onCheckedChange = { enabled ->
                            // Turning sync off or on saves that choice only: a default two-way account stays two-way by default.
                            if (!enabled) { prefs.configure(false, chooseTwoWay = false); revision++ }
                            else {
                                pending = account; pendingTwoWay = prefs.twoWay; pendingAction = Action.SYNC; failed = false; busy = true
                                if (permissions.all { ContextCompat.checkSelfPermission(this@CalendarSyncActivity, it) == PackageManager.PERMISSION_GRANTED }) authorize(account, pendingTwoWay, Action.SYNC)
                                else permissionRequest.launch(permissions)
                            }
                        })
                        Text(stringResource(R.string.cyclon_calendar_download), Modifier.padding(12.dp))
                    }
                    if (prefs.onByDefault) Text(stringResource(if (prefs.twoWay) R.string.cyclon_calendar_default_on
                        else R.string.cyclon_calendar_default_on_download))
                    if (prefs.enabled) {
                        Row {
                            Switch(checked = prefs.twoWay, enabled = !busy, onCheckedChange = { twoWay ->
                                // Download only lets Google's copy replace a local edit: leave two-way only with nothing left to send.
                                if (!twoWay) lifecycleScope.launch {
                                    val clear = withContext(Dispatchers.IO) { CalendarHandover.canLeaveTwoWay(this@CalendarSyncActivity, account) }
                                    if (clear) { prefs.configure(true, false); leaveRefused = null } else leaveRefused = account
                                    revision++
                                }
                                else {
                                    pending = account; pendingTwoWay = true; pendingAction = Action.TWO_WAY; busy = true; failed = false
                                    if (permissions.all { ContextCompat.checkSelfPermission(this@CalendarSyncActivity, it) == PackageManager.PERMISSION_GRANTED }) authorize(account, true, Action.TWO_WAY)
                                    else permissionRequest.launch(permissions)
                                }
                            })
                            Text(stringResource(R.string.cyclon_calendar_two_way), Modifier.padding(12.dp))
                        }
                        if (leaveRefused == account && prefs.twoWay) Text(stringResource(R.string.cyclon_calendar_two_way_unsent))
                        if (prefs.strandedChanges > 0) Text(pluralStringResource(R.plurals.cyclon_calendar_stranded, prefs.strandedChanges, prefs.strandedChanges))
                        if (prefs.uploadsHeld) {
                            Text(stringResource(R.string.cyclon_calendar_upload_hold))
                            CyclonOutlinedButton(onClick = { prefs.ownerResumeUploads(); revision++ }, enabled = !busy) {
                                Text(stringResource(R.string.cyclon_calendar_resume_uploads))
                            }
                        }
                        Text(stringResource(when {
                            !ContentResolver.getMasterSyncAutomatically() || prefs.androidSyncOff -> R.string.cyclon_health_sync_paused
                            permissions.any { ContextCompat.checkSelfPermission(this@CalendarSyncActivity, it) != PackageManager.PERMISSION_GRANTED } -> R.string.cyclon_calendar_permissions
                            prefs.status == "success" -> R.string.cyclon_calendar_success
                            prefs.status == "conflict" -> R.string.cyclon_calendar_conflict
                            prefs.status == "partial" -> R.string.cyclon_calendar_partial
                            prefs.status == "authorization" -> R.string.contacts_sync_authorization
                            prefs.status == "network" -> R.string.contacts_sync_network
                            prefs.status == "local" -> R.string.cyclon_calendar_local
                            else -> R.string.contacts_sync_ready
                        }))
                        // A paused sync says how to resume it: Android's Auto-sync (all apps, so in Android's settings)
                        // or this account's own switch, which is turned back on here.
                        if (!ContentResolver.getMasterSyncAutomatically()) {
                            CyclonOutlinedButton(onClick = {
                                runCatching { startActivity(Intent(Settings.ACTION_SYNC_SETTINGS)) }
                            }, enabled = !busy) { Text(stringResource(R.string.cyclon_sync_open_android_sync)) }
                        } else if (prefs.androidSyncOff) {
                            CyclonOutlinedButton(onClick = { prefs.resumeAndroidSync(); revision++ }, enabled = !busy) {
                                Text(stringResource(R.string.cyclon_sync_turn_back_on))
                            }
                        }
                        if (prefs.lastSuccess > 0) Text(stringResource(R.string.cyclon_health_last_success, DateFormat.getDateTimeInstance().format(Date(prefs.lastSuccess))))
                        CyclonOutlinedButton(onClick = { prefs.refresh(); revision++ }, enabled = !busy) { Text(stringResource(R.string.contacts_sync_refresh)) }
                        CyclonTextButton(onClick = {
                            pending = account; pendingTwoWay = prefs.twoWay; pendingAction = Action.RECONNECT; busy = true; failed = false
                            if (permissions.all { ContextCompat.checkSelfPermission(this@CalendarSyncActivity, it) == PackageManager.PERMISSION_GRANTED }) authorize(account, pendingTwoWay, Action.RECONNECT)
                            else permissionRequest.launch(permissions)
                        }, enabled = !busy) { Text(stringResource(R.string.contacts_sync_reconnect)) }
                    }
                    HorizontalDivider()
                }
            }
        } } }
    }
    private fun authorize(account: Account, twoWay: Boolean, action: Action) {
        lifecycleScope.launch {
            try {
                val future = AccountManager.get(this@CalendarSyncActivity).getAuthToken(account,
                    "oauth2:${CalendarSyncService.scope(twoWay)}", null, this@CalendarSyncActivity, null, null)
                authFuture = future
                val token = withContext(Dispatchers.IO) { future.getResult(60, TimeUnit.SECONDS).getString(AccountManager.KEY_AUTHTOKEN) }
                check(!token.isNullOrBlank() && pending == account)
                // Authorization is completed before background scheduling is enabled. Only the Two-way switch saves two-way
                // as the owner's choice, which keeps ours in charge over the Google Calendar app (CYC-2073).
                val prefs = CalendarSyncPreferences(this@CalendarSyncActivity, account)
                when (action) {
                    Action.TWO_WAY -> prefs.configure(true, twoWay)
                    Action.SYNC -> prefs.configure(true, twoWay, chooseTwoWay = false)
                    Action.RECONNECT -> prefs.reconnect()
                }
            } catch (_: Exception) { failed = true }
            finally { authFuture?.cancel(true); authFuture = null; pending = null; busy = false; revision++ }
        }
    }
    override fun onDestroy() { pending = null; authFuture?.cancel(true); super.onDestroy() }
}
