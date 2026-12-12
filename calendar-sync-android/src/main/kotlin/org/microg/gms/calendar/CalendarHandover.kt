/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.calendar

import android.Manifest
import android.accounts.Account
import android.accounts.AccountManager
import android.content.ComponentName
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.SyncAdapterType
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.XmlResourceParser
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.CalendarContract.Calendars
import org.xmlpull.v1.XmlPullParser

/**
 * Who keeps the shared calendar store (com.android.calendar) in sync for Google accounts (CYC-2073). Android gives that slot
 * to one sync adapter, and ours wins because it is in the system image. Where the Google Calendar app can sync, its own
 * adapter (guests, push, Google's conflict rules) does it instead: ours disables its sync adapter service, removes its own rows
 * from the phone, Android then gives the slot to Google's, and ours stays the fallback for phones without that app. Never while
 * an account syncs two-way. The owner's saved choices are not changed.
 */
object CalendarHandover {
    const val GOOGLE_CALENDAR = "com.google.android.calendar"
    const val SERVICE = "org.microg.gms.calendar.CalendarSyncService"
    const val SYNC_ADAPTER = "android.content.SyncAdapter"
    /** Kill switch, "1" keeps ours: debug.* the shell can set today, until reboot; persist.* survives a reboot once Cyclon's
     * sepolicy lets the shell set it and microG read it. Read at every evaluation. */
    val FORCE_OURS = listOf("persist.cyclon.calendar.own_sync", "debug.cyclon.calendar_own_sync")
    /** Hourly checks (online, an account's sync on) after which Google's adapter must have written each such account. */
    const val LIVENESS_CHECKS = 6
    /** Android did not give the slot to Google's adapter: tries again this many times, [UNCLAIMED_RETRY_MILLIS] apart, before
     * waiting for a new version of the Google Calendar app. */
    const val UNCLAIMED_RETRIES = 4
    const val UNCLAIMED_RETRY_MILLIS = 15 * 60_000L
    /** PackageManagerService delays the PACKAGE_CHANGED broadcast for a DONT_KILL_APP component change by 10 s instead of 1 s
     * until 60 s after it started (uptime), and Android's sync-adapter cache gives the slot away only on that broadcast. A new
     * hand-over waits until this uptime, so it never races that window. */
    const val BOOT_SETTLE_UPTIME = 90_000L
    /** A hand-over a sync of ours started ([wouldHandOver]) is not started again by ours' own syncs within this time, so ours
     * keeps syncing when one fails (removal of our rows) without a hand-over attempt on every sync. */
    const val ATTEMPT_INTERVAL = 60 * 60_000L
    private const val STALLED_VERSION = "stalledVersion"
    /** Why [STALLED_VERSION] was recorded: "unclaimed" or "stalled", with [STALLED_ACCOUNT]. Absent for a record of an earlier
     * build, which recorded "unclaimed" after a single 10 s wait (see [healLegacyUnclaimed]). */
    private const val STALLED_BY = "stalledBy"
    private const val STALLED_ACCOUNT = "stalledAccount"
    private const val UNCLAIMED_COUNT = "unclaimedCount"
    private const val UNCLAIMED_VERSION = "unclaimedVersion"
    private const val UNCLAIMED_RETRY_AT = "unclaimedRetryAt"
    private const val LAST_ATTEMPT = "lastAttempt"
    enum class Owner { OURS, GOOGLE }

    /** Google's adapter syncs only while its app is installed and enabled, holds both calendar permissions, declares an
     * enabled sync adapter for Google accounts and this authority, and is not stopped: Android's SyncManager runs no sync of
     * a stopped package (force-stopped, or installed and never opened; computeSyncable gives NOT_SYNCABLE). */
    fun googleCanSync(installed: Boolean, enabled: Boolean, read: Boolean, write: Boolean, adapter: Boolean, stopped: Boolean = false) =
        installed && enabled && read && write && adapter && !stopped
    /** The slot is per account type and authority: one two-way account (or transfer hold) keeps ours for all of them. After
     * Google's adapter failed to take or use the slot, ours waits for a new version of its app ([backingOff]). */
    fun decide(googleCanSync: Boolean, forceOurs: Boolean, twoWay: Boolean, backingOff: Boolean = false): Owner =
        if (googleCanSync && !forceOurs && !twoWay && !backingOff) Owner.GOOGLE else Owner.OURS

    private fun component(context: Context) = ComponentName(context.packageName, SERVICE)
    private fun state(context: Context) = context.getSharedPreferences(CalendarSyncPreferences.PREFERENCES, Context.MODE_PRIVATE)
    /** Ours has stepped aside: its sync adapter service is disabled. Readable from any process. */
    fun steppedAside(context: Context): Boolean = runCatching {
        context.packageManager.getComponentEnabledSetting(component(context)) == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
    }.getOrDefault(false)
    /** Why ours keeps the slot although the Google Calendar app could sync: "two_way", "no_access" (Android does not let that
     * app's adapter use the account), "cleanup", "unclaimed" or "stalled", with the account it concerns. Null while aside or
     * when there is nothing to say. */
    fun reason(context: Context): Pair<String, String?>? = if (steppedAside(context)) null
        else state(context).getString("reason", null)?.let { it to state(context).getString("reasonAccount", null) }

    /** Reads a service's sync-adapter declaration. Host tests replace it: they cannot load another package's resources. */
    val loadAdapterXml: (PackageManager, ServiceInfo) -> XmlPullParser? = { pm, service -> service.loadXmlMetaData(pm, SYNC_ADAPTER) }
    internal var adapterXml = loadAdapterXml
    /** Whether a sync-adapter declaration is for Google accounts and com.android.calendar, as Android's sync-adapter cache reads
     * it; [string] resolves an attribute given as a resource reference. */
    fun calendarAdapter(parser: XmlPullParser, string: (Int) -> String? = { null }): Boolean {
        val android = "http://schemas.android.com/apk/res/android"
        fun value(name: String): String? {
            val reference = (parser as? XmlResourceParser)?.getAttributeResourceValue(android, name, 0) ?: 0
            return if (reference != 0) string(reference) else parser.getAttributeValue(android, name)
        }
        while (true) when (parser.next()) {
            XmlPullParser.END_DOCUMENT -> return false
            XmlPullParser.START_TAG -> return parser.name == "sync-adapter" &&
                value("contentAuthority") == CalendarSyncPreferences.AUTHORITY && value("accountType") == "com.google"
        }
    }
    private fun declaresCalendarAdapter(pm: PackageManager): Boolean =
        // Only enabled services match: a disabled adapter never gets the slot.
        @Suppress("DEPRECATION") pm.queryIntentServices(Intent(SYNC_ADAPTER).setPackage(GOOGLE_CALENDAR), PackageManager.GET_META_DATA)
            .any { info ->
                runCatching {
                    val parser = adapterXml(pm, info.serviceInfo) ?: return@runCatching false
                    calendarAdapter(parser) { pm.getResourcesForApplication(info.serviceInfo.applicationInfo).getString(it) }
                }.getOrDefault(false)
            }

    fun googleCanSync(context: Context): Boolean {
        val pm = context.packageManager
        val app = try {
            @Suppress("DEPRECATION") pm.getApplicationInfo(GOOGLE_CALENDAR, PackageManager.GET_DISABLED_COMPONENTS)
        } catch (_: PackageManager.NameNotFoundException) { null }
        fun granted(permission: String) = app != null && pm.checkPermission(permission, GOOGLE_CALENDAR) == PackageManager.PERMISSION_GRANTED
        return googleCanSync(app != null, app?.enabled == true, granted(Manifest.permission.READ_CALENDAR),
            granted(Manifest.permission.WRITE_CALENDAR), app?.enabled == true && declaresCalendarAdapter(pm),
            app != null && app.flags and ApplicationInfo.FLAG_STOPPED != 0)
    }
    /** Android's SyncManager lets Google's adapter use [account] as its canAccessAccount does: the account is visible to the
     * Google Calendar app (as the authenticator, ours may read that), or the app is in the system image. Otherwise every sync
     * of the account is dropped (SYNCABLE_NO_ACCOUNT_ACCESS). Unreadable counts as access: the liveness check still applies.
     * Host tests replace it. */
    internal var accountAccess: (Context, Account) -> Boolean = { context, account ->
        Build.VERSION.SDK_INT < 26 || runCatching {
            @Suppress("DEPRECATION") val app = context.packageManager.getApplicationInfo(GOOGLE_CALENDAR, 0)
            app.flags and ApplicationInfo.FLAG_SYSTEM != 0 ||
                AccountManager.get(context).getAccountVisibility(account, GOOGLE_CALENDAR).let {
                    it == AccountManager.VISIBILITY_VISIBLE || it == AccountManager.VISIBILITY_USER_MANAGED_VISIBLE
                }
        }.getOrDefault(true)
    }
    private fun googleVersion(context: Context): Long = runCatching {
        @Suppress("DEPRECATION") val info = context.packageManager.getPackageInfo(GOOGLE_CALENDAR, 0)
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
    }.getOrDefault(-1)

    fun forceOurs(): Boolean = FORCE_OURS.any { name ->
        runCatching {
            Class.forName("android.os.SystemProperties").getMethod("get", String::class.java, String::class.java)
                .invoke(null, name, "") as String == "1"
        }.getOrDefault(false)
    }

    /** Who holds the slot, as Android's sync-adapter cache says: SyncAdapterType's package is not public API, but its
     * toString() names it since Android 10 (without it, not checked). Host tests replace this. */
    internal var slotHolder: () -> String? = {
        ContentResolver.getSyncAdapterTypes().firstOrNull { it.accountType == "com.google" && it.authority == CalendarSyncPreferences.AUTHORITY }
            ?.let { packageOf(it) ?: GOOGLE_CALENDAR }
    }
    internal fun packageOf(type: SyncAdapterType): String? = Regex("packageName=([^,} ]+)").find(type.toString())?.groupValues?.get(1)
    /** Above PackageManagerService's broadcast delay for a DONT_KILL_APP change (1 s; 10 s in its first minute) plus the
     * rebuild of Android's sync-adapter cache. Host tests shorten it. */
    internal var settleMillis = 25_000L
    /** Android has given the slot to the Google Calendar app's adapter, within [settleMillis] of disabling ours. The wait is not
     * interruptible: a cancelled sync of ours interrupting its thread must not end it early (CYC-2073). */
    private fun claimed(): Boolean {
        val deadline = SystemClock.elapsedRealtime() + settleMillis
        while (slotHolder() != GOOGLE_CALENDAR) if (SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(250) else return false
        return true
    }
    /** Uptime, the clock PackageManagerService's startup broadcast delay follows. Host tests replace it. */
    internal var uptime: () -> Long = { SystemClock.uptimeMillis() }
    /** A validated network, so Google's adapter could have synced. Host tests replace it. */
    internal var online: (Context) -> Boolean = { context ->
        runCatching {
            val connectivity = context.getSystemService(ConnectivityManager::class.java)
            connectivity.getNetworkCapabilities(connectivity.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        }.getOrDefault(false)
    }

    private fun permitted(context: Context) = listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
        .all { context.checkPermission(it, Process.myPid(), Process.myUid()) == PackageManager.PERMISSION_GRANTED }
    private fun <T> withStore(context: Context, account: Account, prefs: CalendarSyncPreferences, block: (AndroidCalendarStore) -> T): T {
        val client = requireNotNull(context.contentResolver.acquireContentProviderClient(CalendarSyncPreferences.AUTHORITY))
        try { return block(AndroidCalendarStore(client, account, prefs)) } finally { @Suppress("DEPRECATION") client.release() }
    }
    /** Download only lets Google's copy replace a local edit, so leaving two-way waits until nothing is left to upload or
     * resolve (CYC-2073). Unreadable counts as unsent. */
    fun canLeaveTwoWay(context: Context, account: Account): Boolean {
        val prefs = CalendarSyncPreferences(context, account)
        return !prefs.enabled || !prefs.twoWay || prefs.status != "conflict" &&
            runCatching { withStore(context, account, prefs) { !it.hasUnsentChanges() } }.getOrDefault(false)
    }
    /** The owner's two-way choice or a transfer hold keeps ours while sync is on: Google's adapter has neither. Two-way only by
     * default ([CalendarSyncPreferences.defaultTwoWay]), or either with sync off for the account, keeps ours only while our
     * calendars still hold rows that never reached Google: the hand-over would remove them. Download only keeps ours while an
     * event Google refused to create is on the phone ([AndroidCalendarStore.hasFailedCreates]), for the same reason.
     * Unreadable counts as holding some; without permission [rowsOutOfReach] keeps ours instead. */
    private fun keepsOurs(context: Context, account: Account): Boolean {
        val prefs = CalendarSyncPreferences(context, account)
        if (!prefs.twoWay && !prefs.uploadsHeld)
            return permitted(context) && runCatching { withStore(context, account, prefs) { it.hasFailedCreates() } }.getOrDefault(true)
        if (prefs.enabled && (prefs.twoWayChosen || prefs.uploadsHeld)) return true
        return permitted(context) && runCatching { withStore(context, account, prefs) { it.hasLocalChanges() } }.getOrDefault(true)
    }
    /** Without calendar permission ours cannot remove its rows: it may hold some unless it created none since they last left
     * (before this flag existed: unless no account ever synced). */
    private fun rowsOutOfReach(context: Context, accounts: Array<Account>): Boolean = !permitted(context) && state(context).let { state ->
        if (state.contains(CalendarSyncPreferences.OWN_ROWS)) state.getBoolean(CalendarSyncPreferences.OWN_ROWS, true)
        else accounts.any { CalendarSyncPreferences(context, it).lastSuccess > 0 }
    }
    /** Every calendar of ours, of every Google account, leaves the phone ([AndroidCalendarStore.removeOwnRows]). */
    private fun removeOurRows(context: Context, accounts: Array<Account>): Boolean = !permitted(context) || accounts.all { account ->
        runCatching { withStore(context, account, CalendarSyncPreferences(context, account)) { it.removeOwnRows() } }.getOrDefault(false)
    }.also { if (it) check(state(context).edit().putBoolean(CalendarSyncPreferences.OWN_ROWS, false).commit()) }
    /** Google's adapter would sync this account: Android's switches for it and master sync are on. */
    private fun syncOn(account: Account) = ContentResolver.getMasterSyncAutomatically() &&
        ContentResolver.getSyncAutomatically(account, CalendarSyncPreferences.AUTHORITY) &&
        ContentResolver.getIsSyncable(account, CalendarSyncPreferences.AUTHORITY) != 0
    /** The newest calendar row of the store, or of [account]: after the hand-over only Google's adapter creates calendars. A
     * calendar with our marker is never evidence that Google's adapter syncs. */
    private fun newestCalendar(context: Context, account: Account? = null): Long = runCatching {
        val notOurs = "(${Calendars.CAL_SYNC1} IS NULL OR ${Calendars.CAL_SYNC1}!=?)"
        requireNotNull(context.contentResolver.query(Calendars.CONTENT_URI, arrayOf(Calendars._ID),
            if (account == null) notOurs else "${Calendars.ACCOUNT_NAME}=? AND ${Calendars.ACCOUNT_TYPE}=? AND $notOurs",
            if (account == null) arrayOf(AndroidCalendarStore.MARKER) else arrayOf(account.name, account.type, AndroidCalendarStore.MARKER),
            "${Calendars._ID} DESC")).use { if (it.moveToFirst()) it.getLong(0) else 0L }
    }.getOrDefault(-1L)

    /** Google's adapter has written each of [accounts] whose sync is on (a calendar created after the hand-over finished, as the
     * liveness check reads it). False while the hand-over is unfinished; null when ours is not aside or the store is
     * unreadable. Read-only. */
    fun googleSynced(context: Context, accounts: List<Account>): Boolean? {
        if (!steppedAside(context)) return null
        val state = state(context)
        if (!state.getBoolean(CalendarSyncPreferences.ROWS_REMOVED, false)) return false
        val since = state.getLong("asideNewest", 0)
        val newest = accounts.filter(::syncOn).map { newestCalendar(context, it) }
        return if (newest.any { it < 0 }) null else newest.all { it > since }
    }

    /** The clock of the unclaimed retries and of [ATTEMPT_INTERVAL]. Host tests replace it. */
    internal var now: () -> Long = { System.currentTimeMillis() }
    /** A record of an earlier build ([STALLED_BY] absent, reason not "stalled"): it gave up after one 10 s wait, which a
     * hand-over in PackageManagerService's first minute always loses. It no longer holds ours back, also when a later
     * evaluation overwrote its reason "unclaimed" (with "two_way", say). Only that build's liveness record ("stalled") stays. */
    private fun legacyUnclaimed(state: SharedPreferences) =
        !state.contains(STALLED_BY) && state.getString("reason", null) != "stalled"
    /** When the next unclaimed retry is due, while one waits for this [version] of the Google Calendar app; else 0. A due time
     * further away than one interval (the clock went back) is due now. */
    private fun unclaimedRetryAt(state: SharedPreferences, version: Long): Long {
        if (state.getLong(UNCLAIMED_VERSION, Long.MIN_VALUE) != version) return 0
        val at = state.getLong(UNCLAIMED_RETRY_AT, 0)
        return if (at > now() && at <= now() + UNCLAIMED_RETRY_MILLIS) at else 0
    }

    /** What [evaluate] decides, before it applies anything. Only an [hourly] check while aside writes (its liveness count). */
    private class Plan(val accounts: Array<Account>, val aside: Boolean, val unfinished: Boolean, val version: Long,
        val owner: Owner, val why: Pair<String, String?>?, val stalled: Account?, val retryAt: Long)
    private fun plan(context: Context, hourly: Boolean): Plan {
        val accounts = AccountManager.get(context).getAccountsByType("com.google")
        val state = state(context)
        val aside = steppedAside(context)
        // Disabled, but the removal of our rows never completed (a process death in between): not handed over yet.
        val unfinished = aside && !state.getBoolean(CalendarSyncPreferences.ROWS_REMOVED, false)
        val can = googleCanSync(context) && !forceOurs()
        val version = googleVersion(context)
        val twoWay = if (can) accounts.firstOrNull { keepsOurs(context, it) } else null
        // An account ours syncs that Android would not let Google's adapter use keeps ours, for every account (one slot).
        val noAccess = if (can && twoWay == null)
            accounts.firstOrNull { CalendarSyncPreferences(context, it).enabled && !accountAccess(context, it) } else null
        val retryAt = if (aside) 0 else unclaimedRetryAt(state, version)
        val backingOff = !aside && (retryAt > 0 || !legacyUnclaimed(state) &&
            state.contains(STALLED_VERSION) && state.getLong(STALLED_VERSION, -1) == version)
        var stalled: Account? = null
        // Only a finished hand-over counts: the counter and recorded _id may still be from an earlier time aside.
        if (aside && !unfinished && can) {
            var checks = state.getInt("checks", 0)
            if (hourly && online(context) && accounts.any(::syncOn)) state.edit().putInt("checks", ++checks).apply()
            val since = state.getLong("asideNewest", 0)
            if (checks >= LIVENESS_CHECKS && permitted(context))
                stalled = accounts.firstOrNull { syncOn(it) && newestCalendar(context, it) in 0..since }
        }
        val outOfReach = (!aside || unfinished) && can && rowsOutOfReach(context, accounts)
        val owner = if (stalled != null || outOfReach || noAccess != null) Owner.OURS else decide(can, false, twoWay != null, backingOff)
        val why: Pair<String, String?>? = when {
            !can -> null
            twoWay != null -> "two_way" to twoWay.name
            noAccess != null -> "no_access" to noAccess.name
            backingOff -> if (retryAt > 0) "unclaimed" to null
                else state.getString(STALLED_BY, null)?.let { it to state.getString(STALLED_ACCOUNT, null) } ?: reason(context)
            stalled != null -> "stalled" to stalled.name
            outOfReach -> "cleanup" to null
            else -> null
        }
        return Plan(accounts, aside, unfinished, version, owner, why, stalled, retryAt)
    }

    /** A sync of ours would start a hand-over now ([evaluate] would step aside), decided without applying anything, so the
     * sync can leave the hand-over to [evaluate] on another thread (stepping aside cancels ours' syncs, which interrupts the
     * sync's thread). False while aside, and within [ATTEMPT_INTERVAL] of an attempt: a hand-over that failed (removal of our
     * rows) must not keep ours from syncing. */
    fun wouldHandOver(context: Context): Boolean {
        if (steppedAside(context)) return false
        if (now() - state(context).getLong(LAST_ATTEMPT, 0) in 0 until ATTEMPT_INTERVAL) return false
        return plan(context, hourly = false).owner == Owner.GOOGLE
    }

    /**
     * Decides and applies; returns who holds the slot now. Changes something only on a transition, so it is safe to call
     * often, but never on a sync thread of ours ([wouldHandOver]). Only the [hourly] check counts towards liveness.
     * [beforeAside] schedules that check before ours disables itself, so a process death cannot leave ours disabled with
     * nothing to decide again; [retryIn] asks for another evaluation after that many milliseconds. Stepping aside: ours sets its
     * "stepping aside" flag (its running sync stops and its store writes refuse), stops its syncs, removes its periodic sync and
     * disables its service, removes every calendar of its own (undone if that fails), checks that Android gave the slot to
     * Google's adapter, removes any calendar of ours that appeared meanwhile, records that the removal is complete, then
     * requests a forced sync. A new hand-over waits for [BOOT_SETTLE_UPTIME]. A hand-over found disabled without that record (a
     * process death in between) finishes the removal first, or is undone. Taking back restores ours to its manifest default,
     * clears the flag and marks every account for a rebuild. When Android did not give Google's adapter the slot, ours tries
     * again [UNCLAIMED_RETRIES] times, [UNCLAIMED_RETRY_MILLIS] apart; after that, or after Google's adapter did not use the
     * slot, ours waits for a new version of its app.
     */
    @Synchronized fun evaluate(context: Context, hourly: Boolean = false, retryIn: (Long) -> Unit = {}, beforeAside: () -> Unit = {}): Owner {
        val state = state(context)
        if (state.contains(STALLED_VERSION) && legacyUnclaimed(state))
            check(state.edit().remove(STALLED_VERSION).remove("reason").remove("reasonAccount").commit())
        val plan = plan(context, hourly)
        val accounts = plan.accounts
        val aside = plan.aside
        var owner = plan.owner
        var why = plan.why
        fun enable(state: Int) = context.packageManager.setComponentEnabledSetting(component(context), state, PackageManager.DONT_KILL_APP)
        fun release() = check(state.edit().remove(CalendarSyncPreferences.STEPPING_ASIDE).remove(CalendarSyncPreferences.ROWS_REMOVED).commit())
        fun takeBack() {
            release(); enable(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
            accounts.forEach { CalendarSyncPreferences(context, it).takeBack() }
        }
        fun removeOurPeriodic() {
            // Only ours: the Google Calendar app registers its own periodic sync.
            for (account in accounts) ContentResolver.removePeriodicSync(account, CalendarSyncPreferences.AUTHORITY, CalendarSyncPreferences.periodicExtras())
        }
        if (owner == Owner.GOOGLE && !aside && uptime() < BOOT_SETTLE_UPTIME) {
            // Disabling ours now races PackageManagerService's startup broadcast delay: decide again once that is over.
            retryIn(BOOT_SETTLE_UPTIME - uptime())
            owner = Owner.OURS
        } else if (owner == Owner.GOOGLE && (!aside || plan.unfinished)) {
            if (!aside) beforeAside()
            // Ours first stops writing, then its rows leave; Google's adapter never sees a row of ours. The flag also stops a
            // sync of ours that already passed its checks: its next step and every store write refuse.
            check(state.edit().putBoolean(CalendarSyncPreferences.STEPPING_ASIDE, true).remove(CalendarSyncPreferences.ROWS_REMOVED)
                .putLong(LAST_ATTEMPT, now()).commit())
            if (!aside) for (account in accounts) ContentResolver.cancelSync(account, CalendarSyncPreferences.AUTHORITY)
            // Also when finishing a hand-over cut short: a sync of ours may have scheduled it again meanwhile.
            removeOurPeriodic()
            if (!aside) enable(PackageManager.COMPONENT_ENABLED_STATE_DISABLED)
            fun removalReason(): Pair<String, String?> =
                accounts.firstOrNull { keepsOurs(context, it) }?.let { "two_way" to it.name } ?: ("cleanup" to null)
            when {
                // A removal that leaves a row of ours behind is undone like a taking back: a calendar of ours that already
                // left (one removed before the failing batch) downloads again at once, and the rebuild cleans up what Google's
                // adapter wrote while it may have held the slot. No retry loop: a sync of ours does not start a hand-over
                // again within ATTEMPT_INTERVAL of this attempt (LAST_ATTEMPT).
                !removeOurRows(context, accounts) -> { takeBack(); owner = Owner.OURS; why = removalReason() }
                !claimed() -> {
                    takeBack(); owner = Owner.OURS; why = "unclaimed" to null
                    unclaimed(state, plan.version, retryIn)
                }
                // Once more: a write of ours that was already under way when the flag was set has landed by now.
                !removeOurRows(context, accounts) -> { takeBack(); owner = Owner.OURS; why = removalReason() }
                else -> {
                    check(state.edit().putBoolean(CalendarSyncPreferences.ROWS_REMOVED, true).putInt("checks", 0)
                        .putLong("asideNewest", newestCalendar(context)).remove(STALLED_VERSION).remove(STALLED_BY).remove(STALLED_ACCOUNT)
                        .remove(UNCLAIMED_COUNT).remove(UNCLAIMED_VERSION).remove(UNCLAIMED_RETRY_AT).commit())
                    // Forced, so Google's adapter also refills what an earlier hand-back removed; never for an account that is off.
                    for (account in accounts) if (syncOn(account)) ContentResolver.requestSync(account, CalendarSyncPreferences.AUTHORITY, Bundle().apply {
                        putBoolean(ContentResolver.SYNC_EXTRAS_MANUAL, true); putBoolean(ContentResolver.SYNC_EXTRAS_EXPEDITED, true)
                    })
                }
            }
        } else if (owner == Owner.OURS && aside) {
            plan.stalled?.let { state.edit().putLong(STALLED_VERSION, plan.version).putString(STALLED_BY, "stalled").putString(STALLED_ACCOUNT, it.name).apply() }
            takeBack()
        } else if (owner == Owner.OURS && state.getBoolean(CalendarSyncPreferences.STEPPING_ASIDE, false)) release() // left before ours was disabled
        else if (owner == Owner.GOOGLE) removeOurPeriodic() // aside: a periodic sync of ours would run on Google's adapter
        if (owner == Owner.OURS && plan.retryAt > 0) retryIn(plan.retryAt - now())
        state.edit().putString("reason", why?.first).putString("reasonAccount", why?.second).apply()
        return owner
    }
    /** Android kept the slot with ours: another try after [UNCLAIMED_RETRY_MILLIS], up to [UNCLAIMED_RETRIES] for this version
     * of the Google Calendar app, then ours waits for a new one. */
    private fun unclaimed(state: SharedPreferences, version: Long, retryIn: (Long) -> Unit) {
        val strikes = (if (state.getLong(UNCLAIMED_VERSION, Long.MIN_VALUE) == version) state.getInt(UNCLAIMED_COUNT, 0) else 0) + 1
        val edit = state.edit().putLong(UNCLAIMED_VERSION, version).putInt(UNCLAIMED_COUNT, strikes)
        val retry = strikes <= UNCLAIMED_RETRIES
        if (retry) edit.putLong(UNCLAIMED_RETRY_AT, now() + UNCLAIMED_RETRY_MILLIS)
        else edit.remove(UNCLAIMED_RETRY_AT).putLong(STALLED_VERSION, version).putString(STALLED_BY, "unclaimed").remove(STALLED_ACCOUNT)
        check(edit.commit())
        if (retry) retryIn(UNCLAIMED_RETRY_MILLIS)
    }
}
