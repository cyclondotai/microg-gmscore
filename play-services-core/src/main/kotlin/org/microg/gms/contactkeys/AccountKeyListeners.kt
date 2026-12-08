/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.contactkeys

import android.os.IBinder
import android.util.Log
import com.google.android.gms.contactkeys.internal.IOnAccountContactKeysUpdatedListener

private const val TAG = "GmsContactKeys"

/**
 * Listeners an app registered for its keys of some accounts (Google Messages: a conversation's recipients, for the
 * verification badge). Each gets the app's current keys of those accounts when it registers and after every change
 * to one of them. Clients unregister on their side only, so a registration ends when its binder dies, when it fails,
 * or when the app has [MAX_PER_OWNER] newer ones.
 */
internal class AccountKeyListeners(
    private val store: ContactKeyStore,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private class Registration(
        val owner: String,
        val accountIds: Set<String>,
        val listener: IOnAccountContactKeysUpdatedListener,
        val registeredAt: Long,
    ) :
        IBinder.DeathRecipient {
        var onDeath: (Registration) -> Unit = {}
        override fun binderDied() = onDeath(this)
    }

    private val registrations = mutableListOf<Registration>()
    private val localObservers = mutableListOf<(String, Collection<String>) -> Unit>()

    fun addLocalObserver(observer: (String, Collection<String>) -> Unit) {
        synchronized(localObservers) { if (observer !in localObservers) localObservers += observer }
    }

    fun removeLocalObserver(observer: (String, Collection<String>) -> Unit) {
        synchronized(localObservers) { localObservers.remove(observer) }
    }

    fun register(owner: String, accountIds: Collection<String>, listener: IOnAccountContactKeysUpdatedListener) {
        val registration = Registration(owner, accountIds.toSet(), listener, clock())
        registration.onDeath = ::remove
        val binder = listener.asBinder()
        runCatching { binder.linkToDeath(registration, 0) }.onFailure {
            Log.w(TAG, "Listener of $owner is already dead")
            return
        }
        val dropped = synchronized(registrations) {
            val replaced = registrations.filter { it.listener.asBinder() == binder }
            registrations.removeAll(replaced)
            registrations += registration
            val ownRegistrations = registrations.filter { it.owner == owner }
            val evicted = ownRegistrations.take((ownRegistrations.size - MAX_PER_OWNER).coerceAtLeast(0))
            registrations.removeAll(evicted)
            replaced + evicted
        }
        dropped.forEach { runCatching { it.listener.asBinder().unlinkToDeath(it, 0) } }
        deliver(registration)
    }

    /** Tells the owner's listeners for any of [accountIds] about their current keys. */
    fun onChanged(owner: String, accountIds: Collection<String>) {
        if (accountIds.isEmpty()) return
        val affected = synchronized(registrations) {
            registrations.filter { it.owner == owner && accountIds.any(it.accountIds::contains) }
        }
        affected.forEach(::deliver)
        val observers = synchronized(localObservers) { localObservers.toList() }
        observers.forEach { runCatching { it(owner, accountIds) } }
    }

    /** Notifies in-process Key Verifier screens when an app updates or removes its own self keys. */
    fun onSelfKeysChanged(owner: String) {
        val observers = synchronized(localObservers) { localObservers.toList() }
        observers.forEach { runCatching { it(owner, emptyList()) } }
    }

    /**
     * Removes listeners registered by [owner] (or only those registered at or before [registeredAtOrBefore] when set),
     * unlinking their death recipients, notifies surviving listeners whose [affectedAccountIds] changed, and notifies
     * in-process screens.
     */
    fun removeOwner(owner: String, registeredAtOrBefore: Long? = null, affectedAccountIds: Collection<String> = emptyList()) {
        val (removed, survivingAffected) = synchronized(registrations) {
            val matching = registrations.filter {
                it.owner == owner && (registeredAtOrBefore == null || it.registeredAt <= registeredAtOrBefore)
            }
            registrations.removeAll(matching)
            val surviving = if (affectedAccountIds.isEmpty()) emptyList() else {
                registrations.filter { it.owner == owner && affectedAccountIds.any(it.accountIds::contains) }
            }
            matching to surviving
        }
        removed.forEach { runCatching { it.listener.asBinder().unlinkToDeath(it, 0) } }
        survivingAffected.forEach(::deliver)
        val observers = synchronized(localObservers) { localObservers.toList() }
        observers.forEach { runCatching { it(owner, affectedAccountIds) } }
    }

    val size: Int get() = synchronized(registrations) { registrations.size }

    private fun deliver(registration: Registration) {
        synchronized(registration) {
            val active = synchronized(registrations) { registrations.contains(registration) }
            if (!active) return
            try {
                registration.listener.onAccountContactKeysUpdated(store.accountKeys(registration.owner, registration.accountIds))
            } catch (e: Exception) {
                Log.w(TAG, "Listener of ${registration.owner} failed, removing it: ${e.javaClass.simpleName}")
                remove(registration)
                runCatching { registration.listener.asBinder().unlinkToDeath(registration, 0) }
            }
        }
    }

    private fun remove(registration: Registration) {
        synchronized(registrations) { registrations.remove(registration) }
    }

    companion object {
        const val MAX_PER_OWNER = 32
    }
}
