/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.vending.migration

import androidx.annotation.VisibleForTesting
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.ResultReceiver
import android.util.Log
import org.microg.gms.common.GooglePackagePermission
import org.microg.gms.utils.ExtendedPackageInfo
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Android Switch's Play setup wire contract. Installs belong to Aurora's durable download queue. */
class PlaySetupService : Service() {
    private val work = Executors.newSingleThreadScheduledExecutor()
    // The queue opens on the first binder call: its lock may be held by an install, and onBind runs on the main thread.
    private val protocol by lazy { PlaySetupProtocol({ MigrationInstallQueue(this) }, { trusted }, { task -> work.execute(task) }) }
    private val trusted: Boolean get() = runCatching {
        packageManager.getApplicationInfo(SWITCH, 0).uid == Binder.getCallingUid() && ExtendedPackageInfo(this, SWITCH)
            .hasGooglePackagePermission(GooglePackagePermission.ACCOUNT)
    }.getOrDefault(false)
    override fun onCreate() {
        super.onCreate()
        work.scheduleWithFixedDelay({ runCatching { protocol.publish() } }, 2, 2, TimeUnit.SECONDS)
    }
    override fun onBind(intent: Intent): IBinder = protocol
    override fun onDestroy() { protocol.close(); work.shutdown(); super.onDestroy() }
    companion object {
        const val DESCRIPTOR = "com.android.vending.setup.IPlaySetupServiceV2"
        internal const val SWITCH = "com.google.android.apps.restore"
        internal fun catalog(documents: List<Bundle>) = Bundle().apply {
            fun group(items: List<Bundle>) = arrayOf(Bundle().apply {
                putString("title", "Apps from your previous phone")
                putParcelableArray("documents", items.toTypedArray())
            })
            putParcelableArray("document_groups", group(documents.filter { it.getInt("availability") == 1 }))
            putParcelableArray("unrestorable_document_groups", group(documents.filter { it.getInt("availability") != 1 }))
        }
    }
}

/** Parcel layouts: Switch chc.java; transaction names: eja.java. */
internal class PlaySetupProtocol(open: () -> MigrationInstallQueue,
    private val trusted: () -> Boolean, private val execute: (() -> Unit) -> Unit) : Binder() {
    constructor(queue: MigrationInstallQueue, trusted: () -> Boolean, execute: (() -> Unit) -> Unit) : this({ queue }, trusted, execute)
    private val queue by lazy(open)
    // A Play lookup took 6.6 s (median) on customer-96's phone (10-29), so 8 at a time ran out of time on 50 apps.
    // Each lookup holds one of Aurora's (about 16) binder threads, which its token replies and status calls need too.
    private val lookups = Executors.newFixedThreadPool(LOOKUPS)
    init { attachInterface(null, PlaySetupService.DESCRIPTOR) }
    fun close() { lookups.shutdownNow() }
    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == INTERFACE_TRANSACTION) { reply?.writeString(PlaySetupService.DESCRIPTOR); return true }
        check(trusted()) { "Untrusted Play setup caller" }
        data.enforceInterface(PlaySetupService.DESCRIPTOR)
        val identity = Binder.clearCallingIdentity()
        try {
            val result = when (code) {
                3 -> { end(data); reply!!.writeNoException(); reply.writeInt(0); return true }
                7, 22 -> {
                    data.readString() // Never forward the owner's account to Aurora.
                    val names = validate(data.createStringArray()?.toList().orEmpty()); end(data)
                    compatible(names)
                }
                8 -> {
                    val docs = data.createTypedArray(Bundle.CREATOR)?.toList().orEmpty(); end(data)
                    select(docs); reply?.writeNoException(); return true
                }
                12 -> {
                    val options = readBundle(data); end(data)
                    val docs = options.getParcelableArray("documents")?.map { it as Bundle }.orEmpty()
                    queue.recordOptions(options)
                    // Only Play application documents can be installed by the Aurora bridge: the iPhone copy's matched
                    // apps (3) and the Android copy's Play backup (2, eko.c: AppDetails.y as eqc.o read them, CYC-3889).
                    if (!queue.storeReady()) storeUpdateError() else if (options.getInt("documents_type", 0) !in SETUP_DOCUMENT_TYPES) Bundle().apply {
                        putBoolean("accepted", false); putBundle("error", Bundle().apply { putString("reason", "unsupported_documents_type"); putString("exception_type", "UnsupportedOperationException") })
                    } else { select(docs); Bundle().apply { putBoolean("accepted", true) } }
                }
                9 -> {
                    val receiver = readReceiver(data); end(data)
                    val id = session()
                    queue.finishSelection(id)
                    if (receiver != null) MigrationSetupReceivers.hold(receiver, id)
                    execute { publish() }
                    reply?.writeNoException(); return true
                }
                // There is no paid account library or recommended preinstall claim.
                4, 5 -> { data.readString(); end(data); emptyDocuments() }
                6 -> { val account = data.readString(); val androidId = data.readLong(); end(data); backup(account, androidId) }
                21 -> { end(data); emptyDocuments() }
                1 -> { val r = readReceiver(data); end(data); r?.send(1, Bundle()); reply?.writeNoException(); return true }
                2 -> { end(data); reply?.writeNoException(); return true }
                13 -> {
                    val receiver = readReceiver(data); val options = readBundle(data); end(data)
                    queue.requireUpdateHold()
                    if (!queue.control(7, Bundle()).getBoolean("automatic_update_hold")) {
                        // lql checks lqm.l on this reply before awaiting a callback. Legacy async callers
                        // can ignore this error, so catalog/setup enforce the persisted requirement too.
                        reply!!.writeNoException(); reply.writeInt(1)
                        Bundle().apply { putBundle("error", Bundle().apply { putString("error", "store_update_required") }) }.writeToParcel(reply, 0)
                        return true
                    }
                    val id = queue.startPausedTransfer()
                    options.putString("session_id", id)
                    val state = queue.pause(id)
                    if (!state.getBoolean("success")) Bundle().apply {
                        putBundle("error", Bundle().apply { putString("error", "store_unavailable") })
                    } else {
                        execute { receiver?.send(0, state) }
                        Bundle()
                    }
                }
                14 -> {
                    readBundle(data); end(data)
                    queue.resume(session()).apply {
                        if (!getBoolean("success")) putBundle("error", Bundle().apply { putString("error", "store_update_required") })
                    }
                }
                15, 16 -> {
                    val receiver = readReceiver(data); readBundle(data); end(data)
                    if (receiver != null) {
                        if (code == 15) MigrationSetupReceivers.register(receiver, session()) else MigrationSetupReceivers.unregister(receiver)
                    }
                    if (code == 15) execute { publish() }
                    Bundle()
                }
                19 -> { readBundle(data); end(data); queue.summary() }
                17, 18 -> { val options = readBundle(data); end(data); queue.recordOptions(options); Bundle() }
                else -> return false
            }
            reply!!.writeNoException(); reply.writeInt(1); result.writeToParcel(reply, 0)
            return true
        } finally { Binder.restoreCallingIdentity(identity) }
    }
    private fun session() = queue.currentSessionId() ?: queue.beginTransfer()
    private fun compatible(names: List<String>): Bundle {
        queue.catalogSession()
        if (!queue.storeReady()) {
            val documents = names.map { name -> MigrationInstallQueue.unavailable(name, "store_update_required").apply { putBoolean("recoverable", true) } }
            queue.recordCatalog(documents)
            return PlaySetupService.catalog(documents).apply { putAll(storeUpdateError()) }
        }
        val prepared = queue.control(6)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(catalogSeconds)
        fun preparationFailures(results: List<Bundle>) = results.onEach { result ->
            if (result.getString("error") == "store_unavailable") result.putBoolean("recoverable", true)
            if (!prepared.getBoolean("ready") && result.getString("error") in setOf("anonymous_sign_in_required", "store_unavailable")) {
                result.putBoolean("recoverable", true)
                result.putString("error", prepared.getString("error", "store_unavailable"))
            }
        }
        val documents = preparationFailures(lookUp(names, deadline)).toMutableList()
        // One more try for apps that failed for a passing reason (Play's 429, the network, a Google account still being
        // set up, no anonymous session yet), while time is left: Switch drops whatever this batch does not list.
        val retry = documents.indices.filter { documents[it].retryable() }
        if (retry.isNotEmpty() && deadline - System.nanoTime() > TimeUnit.SECONDS.toNanos(RETRY_MIN_SECONDS)) {
            preparationFailures(lookUp(retry.map { names[it] }, deadline)).forEachIndexed { at, result -> documents[retry[at]] = result }
        }
        // Switch drops an app this batch leaves out, and the owner never sees it to choose. While the store answers,
        // one it could not check in time is listed under its package name instead: once chosen, its install looks it
        // up again with every fallback, and a real failure shows in the results with Retry. A store that answered
        // none still fails the batch below, so Switch retries it.
        if (documents.any { it.getInt("availability") == 1 }) {
            for (at in documents.indices) if (documents[at].getString("error") == "lookup_timeout") documents[at] = unchecked(names[at])
        }
        queue.recordCatalog(documents)
        return PlaySetupService.catalog(documents).apply {
            // Only a store outage fails the whole batch: Switch retries the operation and otherwise drops every app in
            // it. One app the store could not check yet is left out on its own (its result stays retryable) instead.
            if (documents.none { it.getInt("availability") == 1 } && documents.any { it.getBoolean("recoverable") }) {
                // lqm.k/lqj consumes this operation-level error instead of filtering transient outages as incompatible apps.
                putBundle("error", Bundle().apply {
                    putString("reason", "App Store is temporarily unavailable. Retry app matching.")
                    putString("exception_type", "StoreUnavailableException")
                })
            }
        }
    }
    private fun lookUp(names: List<String>, deadline: Long): List<Bundle> {
        val calls = names.map { name -> lookups.submit<Bundle> { queue.bridge(1, name) } }
        return calls.mapIndexed { index, task ->
            try { task.get((deadline - System.nanoTime()).coerceAtLeast(1), TimeUnit.NANOSECONDS) }
            catch (_: Exception) { task.cancel(true); MigrationInstallQueue.unavailable(names[index], "lookup_timeout").apply { putBoolean("recoverable", true) } }
        }
    }
    /**
     * CYC-3889: Switch's getBackupDocuments in an Android-to-Android copy. Right after the other phone's summary,
     * MigrationManager.fetchAppData asks it once for each of the phone's Google accounts with the other phone's Android ID
     * and shows the Apps row only when one lists apps; with no Google account it asks nothing. Aurora reads Play's backup
     * of that phone for the account (op 9: Play's own getBackupDocumentChoices) and the answer takes the Play Store's shape
     * (Play 50.7.37 apov, atbp.B, aprk.a). An answer Switch should ask again for (a store outage, the network, a token
     * still coming) is Play's error alone (atbp.y): Switch's client (lxp, lxt.k) throws on it and asks twice more, 4 s
     * apart (backup_max_get_packages_for_device_retry_calls). An account with no backup, or none Aurora can ask with,
     * answers no apps without an error, so Switch moves on to the next account at once.
     */
    private fun backup(account: String?, androidId: Long): Bundle {
        val session = queue.catalogSession()
        if (account.isNullOrBlank() || androidId == 0L) return emptyDocuments()
        if (!queue.storeReady()) return playError("Update App Store before transferring apps", "StoreUpdateRequiredException")
        val call = lookups.submit<Bundle> { queue.backupDocuments(account, androidId) }
        val answer = try { call.get(backupSeconds, TimeUnit.SECONDS) } catch (_: Exception) {
            call.cancel(true)
            return playError("network_failure", "TimeoutException")
        }
        if (!answer.getBoolean("success")) {
            val reason = answer.getString("error") ?: "unknown"
            // A store without the backup (an older Aurora), no such account or no backup: asking again changes nothing.
            if (answer.getBoolean("unsupported") || !answer.getBoolean("recoverable")) {
                Log.i(TAG, "No Play backup of the other phone for this account: $reason")
                return emptyDocuments()
            }
            return playError(reason, "BackupDocumentsUnavailableException")
        }
        fun documents(key: String) = answer.getParcelableArrayList<Bundle>(key).orEmpty()
            .filter {
                val pkg = it.getString("package_name")
                !pkg.isNullOrBlank() && pkg != PlaySetupService.SWITCH && pkg.length <= 255 && PACKAGE.matches(pkg) && !it.getString("title").isNullOrBlank()
            }
            .map { switchDocument(it, account) }
        val restorable = documents("documents")
        // Switch keeps the first account's answer for an app another account also lists (fetchAppData's sets): an app an
        // earlier account of this copy restores is not left out of it because a later one cannot.
        val listed = synchronized(backupLock) {
            ((if (backupSession == session) backupRestorable else emptySet()) + restorable.map { it.getString("package_name")!! })
                .also { backupSession = session; backupRestorable = it }
        }
        val unrestorable = documents("unrestorable").filter { it.getString("package_name") !in listed }
        val all = restorable + unrestorable
        queue.recordCatalog(all, expectedSession = session)
        Log.i(TAG, "Play backup of the other phone: ${restorable.size} apps, ${unrestorable.size} it cannot restore")
        return PlaySetupService.catalog(all)
    }
    private val backupLock = Any()
    private var backupSession: String? = null
    private var backupRestorable: Set<String> = emptySet()
    private fun Bundle.retryable() = getInt("availability") != 1 && getBoolean("recoverable") && getString("error") != "lookup_timeout"
    private fun unchecked(name: String) = Bundle().apply {
        putString("package_name", name); putString("title", name); putInt("availability", 1)
        putLong("install_size", 0); putBoolean("is_paid", false); putBoolean("unchecked", true)
    }
    private fun select(documents: List<Bundle>) {
        // Never allow Switch to queue a self-update over the pinned system Android Switch mid-transfer (CYC-3889).
        val filtered = documents.filter { it.getString("package_name") != PlaySetupService.SWITCH }
        validate(filtered.map { requireNotNull(it.getString("package_name")) })
        queue.select(filtered)
    }
    fun publish() = MigrationSetupReceivers.publish(queue)
    companion object {
        private val PACKAGE = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")
        /**
         * How long one batch of Switch's apps (up to 50) may take. Switch sets no limit of its own (it waits on the
         * call, AppDetailsHelper.getCompatibleDocuments); this bounds its "checking apps" wait.
         */
        @VisibleForTesting internal var catalogSeconds = 75L
        /** How long Aurora may take for one account's backup (a token for the account, then one Play request). */
        @VisibleForTesting internal var backupSeconds = 45L
        private const val TAG = "PlaySetupService"
        /** setupDocuments' documents_type for Play backup documents (2) and matched iPhone apps (3); 0 when Switch sends none. */
        private val SETUP_DOCUMENT_TYPES = setOf(0, 2, 3)
        private const val LOOKUPS = 12
        /** Time left in the catalog deadline needed for a second lookup of apps that failed for a passing reason. */
        private const val RETRY_MIN_SECONDS = 5L
        private fun validate(names: List<String>): List<String> {
            require(names.size <= 1000 && names.all { it.length <= 255 && PACKAGE.matches(it) })
            return names.distinct()
        }
        private fun end(data: Parcel) { require(data.dataAvail() == 0) { "Unexpected setup request fields" } }
        private fun readBundle(data: Parcel): Bundle = if (data.readInt() != 0) Bundle.CREATOR.createFromParcel(data) else Bundle()
        private fun readReceiver(data: Parcel): ResultReceiver? = if (data.readInt() != 0) ResultReceiver.CREATOR.createFromParcel(data) else null
        private fun storeUpdateError() = Bundle().apply {
            putBoolean("accepted", false)
            putBundle("error", Bundle().apply {
                putString("reason", "Update App Store before transferring apps")
                putString("exception_type", "StoreUpdateRequiredException")
            })
        }
        private fun emptyDocuments() = Bundle().apply { putParcelableArray("document_groups", emptyArray<Bundle>()) }
        /** Play's error answer (atbp.y): Switch's getBackupDocuments client asks again on it. */
        private fun playError(reason: String, exceptionType: String) = Bundle().apply {
            putBundle("error", Bundle().apply { putString("reason", reason); putString("exception_type", exceptionType) })
        }
        /**
         * One app of Play's backup as the Play Store hands it to Switch (atbp.B over aqzq.s): a backup document (doc_type 2)
         * of [account], default-selected, with Play's priority (1 when Play wants it before setup completes or ranks it under
         * 100, else 3) and network_type as Play sets them. Switch hands it back in setupDocuments as it is.
         */
        internal fun switchDocument(document: Bundle, account: String) = Bundle(document).apply {
            val first = document.getBoolean("install_before_setup")
            putInt("doc_type", 2)
            putString("authAccount", account)
            putBoolean("is_required", false)
            putBoolean("is_default", true)
            putBoolean("install_before_setup_complete", first)
            putInt("priority", if (first || (document.containsKey("backup_priority") && document.getInt("backup_priority") < 100)) 1 else 3)
            putInt("network_type", if (first) 1 else 0)
            putBoolean("is_visible", true)
        }
    }
}
