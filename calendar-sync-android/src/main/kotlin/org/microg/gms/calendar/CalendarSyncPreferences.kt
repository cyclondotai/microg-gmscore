/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.calendar

import android.accounts.Account
import android.accounts.AccountManager
import android.content.ContentResolver
import android.content.Context
import android.os.Bundle

class CalendarSyncPreferences(private val context: Context, val account: Account) {
    private val prefs = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    private val prefix = "${account.type}:${account.name}:"
    /** The owner's saved choice, else the default: on for every visible Google account (CYC-2073), two-way ([defaultTwoWay]). */
    val enabled get() = prefs.getBoolean(prefix + "enabled", prefs.getBoolean(prefix + "defaultEnabled", false))
    /** Absence is different from an owner's saved off choice. Transfers must never overwrite either choice. The default is
     * stored apart ("defaultEnabled"), so it is never mistaken for an owner's choice. */
    val hasSavedChoice get() = prefs.contains(prefix + "enabled")
    /** On only by default: the owner has not chosen on this phone. */
    val onByDefault get() = !hasSavedChoice && enabled
    /** The owner's saved choice, else [defaultTwoWay]. [configure] saves it when the owner chooses two-way or download only
     * (and keeps a saved one), so an owner's saved download only stays; an account without one (on by default, from the
     * download-only default of earlier builds too, or turned off and on again) is two-way by default. */
    val twoWay get() = prefs.getBoolean(prefix + "twoWay", defaultTwoWay)
    /** Two-way as the owner's saved choice on this phone, not as the default: only this (or a transfer hold) keeps ours in
     * charge while the Google Calendar app could sync. Two-way by default hands over once nothing of ours is unsent (CYC-2073).
     * Only the owner's Two-way switch saves it: turning sync off and on or reconnecting the account does not. */
    val twoWayChosen get() = prefs.contains(prefix + "twoWay") && prefs.getBoolean(prefix + "twoWay", false)
    val uploadsHeld get() = prefs.getBoolean(prefix + "uploadsHeld", false)
    val uploadsAllowed get() = enabled && twoWay && !uploadsHeld
    val conflictResolutionGeneration get() = prefs.getLong(prefix + "conflictResolutionGeneration", 0)
    val conflictKeepLocal get() = prefs.getBoolean(prefix + "conflictKeepLocal", false)
    fun resolveConflicts(keepLocal: Boolean) {
        check(prefs.edit().putLong(prefix + "conflictResolutionGeneration", conflictResolutionGeneration + 1)
            .putBoolean(prefix + "conflictKeepLocal", keepLocal).commit())
        refresh()
    }
    fun beginMigration() { check(prefs.edit().putBoolean(prefix + "uploadsHeld", true).commit()) }
    /** Only the owner-facing settings screen releases a migration hold. */
    fun ownerResumeUploads() { check(prefs.edit().putBoolean(prefix + "uploadsHeld", false).commit()); refresh() }
    var status: String
        get() = prefs.getString(prefix + "status", "")!!
        set(value) { prefs.edit().putString(prefix + "status", value).apply() }
    var lastSuccess: Long
        get() = prefs.getLong(prefix + "lastSuccess", 0)
        set(value) { prefs.edit().putLong(prefix + "lastSuccess", value).apply() }
    /** Saves the owner's on/off choice. [chooseTwoWay]: [twoWay] is the owner's choice of two-way or download only (the Two-way
     * switch); otherwise (the Sync switch) only a mode the owner saved before is written, and an account without one stays
     * two-way by default ([twoWayChosen] false). */
    fun configure(value: Boolean, twoWay: Boolean = this.twoWay, chooseTwoWay: Boolean = true) {
        val edit = prefs.edit().putBoolean(prefix + "enabled", value)
        val saveTwoWay = chooseTwoWay || prefs.contains(prefix + "twoWay")
        if (saveTwoWay) edit.putBoolean(prefix + "twoWay", twoWay)
        // Download only stores every calendar read-only; two-way's access levels arrive with the next calendar list.
        if (saveTwoWay && twoWay && !this.twoWay) edit.putBoolean(prefix + "accessFresh", false)
        check(edit.commit())
        schedule(value)
        if (value) refresh()
    }
    /** The owner's Reconnect, after authorizing again: changes no choice. An account on by default stays on by default and
     * syncs now; a saved choice is scheduled again as turning sync on does, without saving two-way as the owner's choice. */
    fun reconnect() {
        if (onByDefault) refresh() else configure(true, twoWay, chooseTwoWay = false)
    }
    /**
     * Records the default for an account without a saved choice, once: on ([twoWay] by [defaultTwoWay]), scheduled like turning sync on. Android
     * requests the first sync itself when the account becomes syncable, following master sync. A saved choice, including off,
     * is never changed; nor is a default already recorded (Android's own account switch may have turned it off since). An
     * account Android marks not syncable for the authority (0, which only an explicit choice sets; auto-initialization sets 1)
     * gets no default and keeps that state. The caller leaves out Cyclon's device account.
     */
    fun ensureDefaults() {
        if (hasSavedChoice || prefs.contains(prefix + "defaultEnabled")) return
        if (ContentResolver.getIsSyncable(account, AUTHORITY) == 0) return
        check(prefs.edit().putBoolean(prefix + "defaultEnabled", true).commit())
        schedule(true)
    }
    /** Android's sync settings follow the choice. While Google Calendar's own adapter holds the slot they are its settings too,
     * so they stay as they are (CYC-2073). */
    private fun schedule(on: Boolean) {
        if (CalendarHandover.steppedAside(context)) return
        ContentResolver.setIsSyncable(account, AUTHORITY, if (on) 1 else 0)
        ContentResolver.setSyncAutomatically(account, AUTHORITY, on)
        if (on) schedulePeriodic() else {
            ContentResolver.cancelSync(account, AUTHORITY)
            ContentResolver.removePeriodicSync(account, AUTHORITY, Bundle.EMPTY)
            ContentResolver.removePeriodicSync(account, AUTHORITY, periodicExtras())
        }
    }
    /** Hourly, with a marker extra: the Google Calendar app removes a periodic sync with empty extras for this authority when
     * it is opened. Replaces the empty-extras schedule earlier builds registered. Called again by every sync ours runs. Never
     * while ours steps aside or is aside: the authority's periodic syncs then run on Google Calendar's adapter (CYC-2073). */
    fun schedulePeriodic() {
        if (steppingAside || CalendarHandover.steppedAside(context)) return
        ContentResolver.removePeriodicSync(account, AUTHORITY, Bundle.EMPTY)
        ContentResolver.addPeriodicSync(account, AUTHORITY, periodicExtras(), 3600)
    }
    /**
     * Android's initialization sync ([ContentResolver.SYNC_EXTRAS_INITIALIZE]) for an account it has not asked about yet, as the
     * Google Calendar app's adapter answers it: mark the account syncable (on, as that adapter does) or not (an owner's saved
     * off) and sync nothing. Android requests the real sync itself once the account is syncable. Returns whether the account
     * was uninitialized.
     */
    fun initializeSyncable(): Boolean {
        if (ContentResolver.getIsSyncable(account, AUTHORITY) >= 0) return false
        if (!enabled) { ContentResolver.setIsSyncable(account, AUTHORITY, 0); return true }
        ContentResolver.setIsSyncable(account, AUTHORITY, 1)
        ContentResolver.setSyncAutomatically(account, AUTHORITY, true)
        return true
    }
    /** Ours holds the slot again after Google Calendar's adapter: rebuild on the next sync and schedule as before. Android's
     * own account switch stays as the owner left it; only an account Android has never asked about becomes syncable. */
    fun takeBack() {
        rebuild = true
        if (!enabled) return
        if (ContentResolver.getIsSyncable(account, AUTHORITY) < 0) {
            ContentResolver.setIsSyncable(account, AUTHORITY, 1)
            ContentResolver.setSyncAutomatically(account, AUTHORITY, true)
        }
        schedulePeriodic()
        ContentResolver.requestSync(account, AUTHORITY, Bundle.EMPTY)
    }
    /** Ours is stepping aside, or aside, for Google Calendar's adapter (CYC-2073): set before its rows start to leave, so a sync
     * of ours that is still running stops at its next step and writes nothing. Phone-wide, not per account. */
    val steppingAside: Boolean get() = prefs.getBoolean(STEPPING_ASIDE, false)
    /** Ours may write to the store for this account: sync is on and ours is not stepping aside. */
    val mayWrite: Boolean get() = enabled && !steppingAside
    /** Ours has created a calendar in the store since its rows last left it (CYC-2073); read when ours cannot read the store. */
    fun markOwnRows() { if (!prefs.getBoolean(OWN_ROWS, false)) check(prefs.edit().putBoolean(OWN_ROWS, true).commit()) }
    /** The first sync after Google Calendar's adapter gave the slot back rebuilds this account from a full download. Setting
     * it (a new hand-back, or the rebuild's end) starts the next rebuild from [rebuildPrepared] false. */
    var rebuild: Boolean
        get() = prefs.getBoolean(prefix + "rebuild", false)
        set(value) { check(prefs.edit().putBoolean(prefix + "rebuild", value).remove(prefix + "rebuildPrepared").commit()) }
    /** This rebuild has dropped Google's adapter's sync state and our checkpoints, once: a sync that retries a calendar whose
     * download failed does not download every other calendar in full again. */
    var rebuildPrepared: Boolean
        get() = prefs.getBoolean(prefix + "rebuildPrepared", false)
        set(value) { check(prefs.edit().putBoolean(prefix + "rebuildPrepared", value).commit()) }
    /** Android's own switch for this account and authority is on (or not yet initialized). It is per account and authority,
     * not per adapter: while Google Calendar's adapter holds the slot, an account that is off here is off for it too. */
    val accountSyncOn: Boolean get() = ContentResolver.getSyncAutomatically(account, AUTHORITY) &&
        ContentResolver.getIsSyncable(account, AUTHORITY) != 0
    /** Google Calendar's own adapter keeps this account in sync (CYC-2073). */
    val googleSyncs: Boolean get() = CalendarHandover.steppedAside(context) && accountSyncOn
    /** Changes left after Google Calendar's adapter handed back that it had not uploaded; ours does not upload them. */
    var strandedChanges: Int
        get() = prefs.getInt(prefix + "strandedChanges", 0)
        set(value) { prefs.edit().putInt(prefix + "strandedChanges", value).apply() }
    /** Google's adapter's calendars that kept such changes at the hand-back cleanup. */
    var strandedCalendars: Set<Long>
        get() = prefs.getStringSet(prefix + "strandedCalendars", emptySet())!!.mapNotNull { it.toLongOrNull() }.toSet()
        set(value) { check(prefs.edit().putStringSet(prefix + "strandedCalendars", value.map { it.toString() }.toSet()).commit()) }
    /** The calendars' access levels were written from Google's calendar list since two-way was turned on. Unknown counts as
     * stale: an account two-way only by default (after an update from download only) still has every calendar stored
     * read-only until its next calendar list. */
    var accessFresh: Boolean
        get() = prefs.getBoolean(prefix + "accessFresh", false)
        set(value) { prefs.edit().putBoolean(prefix + "accessFresh", value).apply() }
    /** The owner's per-calendar choices (visible, syncing) by Google calendar id, kept while Google's adapter holds the slot and
     * applied when ours creates the calendar again (CYC-2073). */
    fun rememberCalendarChoices(choices: Map<String, Pair<Int, Int>>) {
        val json = org.json.JSONObject(prefs.getString(prefix + "calendarChoices", "{}")!!)
        for ((id, choice) in choices) json.put(id, org.json.JSONArray().put(choice.first).put(choice.second))
        check(prefs.edit().putString(prefix + "calendarChoices", json.toString()).commit())
    }
    /** The remembered choice for a calendar ours creates again, consumed. */
    fun takeCalendarChoice(id: String): Pair<Int, Int>? {
        val json = org.json.JSONObject(prefs.getString(prefix + "calendarChoices", "{}")!!)
        val choice = json.optJSONArray(id) ?: return null
        json.remove(id)
        check(prefs.edit().putString(prefix + "calendarChoices", json.toString()).commit())
        return choice.getInt(0) to choice.getInt(1)
    }
    /** On here, but Android's own switch for this account (Settings › Accounts › Account sync) stops it running. */
    val androidSyncOff: Boolean get() = enabled &&
        (!ContentResolver.getSyncAutomatically(account, AUTHORITY) || ContentResolver.getIsSyncable(account, AUTHORITY) <= 0)
    /** The owner's "Turn sync back on": schedules this account again as turning sync on does, keeping two-way. */
    fun resumeAndroidSync() {
        if (!enabled) return
        ContentResolver.setIsSyncable(account, AUTHORITY, 1)
        ContentResolver.setSyncAutomatically(account, AUTHORITY, true)
        schedulePeriodic()
        refresh()
    }
    fun refresh() {
        if (enabled) ContentResolver.requestSync(account, AUTHORITY, Bundle().apply {
            putBoolean(ContentResolver.SYNC_EXTRAS_MANUAL, true)
            putBoolean(ContentResolver.SYNC_EXTRAS_EXPEDITED, true)
        })
    }
    /** Transfer completion follows automatic sync settings; it does not simulate an owner pressing Refresh. */
    fun refreshAfterTransfer() {
        if (enabled && ContentResolver.getMasterSyncAutomatically() && ContentResolver.getSyncAutomatically(account, AUTHORITY))
            ContentResolver.requestSync(account, AUTHORITY, Bundle.EMPTY)
    }
    companion object {
        const val AUTHORITY = "com.android.calendar"
        const val PREFERENCES = "calendar-sync"
        const val PERIODIC = "cyclon_calendar_periodic"
        const val OWN_ROWS = "ownRows"
        const val STEPPING_ASIDE = "steppingAside"
        /** Every row of ours left the store after ours disabled itself; the hand-over is complete only with this set. */
        const val ROWS_REMOVED = "asideRowsRemoved"
        fun periodicExtras() = Bundle().apply { putBoolean(PERIODIC, true) }
        /**
         * Two-way for an account without a saved choice: on, as Google's own adapter always syncs both ways (CYC-2073). It
         * changes nothing else in the hand-over: [twoWayChosen] (an owner's saved two-way) or a transfer hold keeps ours in
         * charge, while a default two-way account hands over to the Google Calendar app once no row of ours is left unsent
         * ([CalendarHandover]). A host test may set it.
         */
        @Volatile internal var defaultTwoWay = true
        /** Removal must withdraw the old opt-in, even if the same account is added again later. */
        fun forgetRemovedAccounts(context: Context) {
            val accounts = AccountManager.get(context).accounts.toSet()
            val prefs = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            val keys = prefs.all.keys
            val removedPrefixes = keys.filter { key -> listOf(":enabled", ":defaultEnabled", ":uploadsHeld", ":rebuild").any(key::endsWith) }.mapNotNull { key ->
                val identity = key.substringBeforeLast(':')
                val separator = identity.indexOf(':')
                if (separator <= 0 || separator == identity.lastIndex) null else {
                    val account = Account(identity.substring(separator + 1), identity.substring(0, separator))
                    (identity + ":").takeIf { account !in accounts }
                }
            }
            if (removedPrefixes.isEmpty()) return
            val editor = prefs.edit()
            keys.filter { key -> removedPrefixes.any(key::startsWith) }.forEach(editor::remove)
            check(editor.commit())
        }
    }
}
