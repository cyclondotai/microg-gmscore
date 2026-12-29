/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.passwords

import java.security.MessageDigest

/** Credential IDs are scoped to their RP. Another RP's account metadata cannot exclude registration here. */
object PasskeyExclusions {
    fun contains(rpId: String, excluded: Collection<ByteArray>, credentials: Collection<SyncedPasskey>): Boolean {
        SyncedPasskey.checkedRp(rpId)
        return credentials.any { credential -> credential.rpId == rpId && excluded.any { id -> MessageDigest.isEqual(id, credential.credentialId) } }
    }

    /**
     * Checks whether a visible (non-hidden, unshadowed) passkey already exists for the same (rpId, userId).
     * Used by silent conditional passkey creation so an automatic upgrade never silently shadows/hides a
     * working passkey for the same user if conditional response delivery later times out or fails.
     */
    fun hasVisibleSameUser(rpId: String, userId: ByteArray, credentials: Collection<SyncedPasskey>): Boolean {
        SyncedPasskey.checkedRp(rpId)
        val list = credentials.toList()
        return list.any { credential ->
            !credential.hidden &&
                credential.rpId == rpId &&
                MessageDigest.isEqual(credential.userId, userId) &&
                list.none { newer -> newer !== credential && newer.shadows(credential) }
        }
    }
}
