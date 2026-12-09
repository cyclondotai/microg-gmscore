/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.auth.folsom.ui

import android.app.Activity
import android.util.Log
import com.google.android.gms.auth.folsom.SharedKey
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.net.URI
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "FolsomJsBridge"

/** The account-bound Folsom operations the recovery page asks for. Every call may block; none runs on the main thread. */
internal interface FolsomBridgeBackend {
    /** The Gaia ID of the account this recovery was opened for, or null once that account is gone or changed. */
    fun currentAccountId(): String?
    fun saveKeys(domain: String, keys: List<SharedKey>)
    fun setConsent(domain: String, consent: Boolean)
    fun markKeysStale(domain: String)
    fun joinSecurityDomain(domain: String, publicKey: ByteArray, type: Int)
    fun promptForLskfConsent(domain: String)
}

/** The WebView side; implementations post to the main thread. */
internal interface FolsomBridgeHost {
    /** Runs `window.onKeyDataSet({"status":status})` in the page. */
    fun deliverStatus(status: Int)
    fun finish(resultCode: Int, errorCode: Int?)
}

/**
 * The `window.mm` interface Google's recovery page calls (GMS 26.45.31 FolsomJsBridge). Delivered keys are written
 * per domain as they arrive; the page learns the outcome through `onKeyDataSet` with status 1 (success) or 2
 * (failure). `setConsent` and `notifyDomainReset` answer nothing, and calls for another account are ignored.
 *
 * The page reaches it only through [SHIM]'s `window.mm`, installed in the top frame of [ALLOWED_ORIGINS] pages and
 * forwarding to a web message listener scoped to the same origins: [receive] drops anything from another origin or a
 * frame, so a page the WebView navigates to, or one it embeds, never reaches the vault.
 */
internal class FolsomJsBridge(
    private val requestedDomain: String,
    private val backend: FolsomBridgeBackend,
    private val host: FolsomBridgeHost,
    private val executor: Executor,
) {
    private val requestedStored = AtomicBoolean(false)
    private val failed = AtomicBoolean(false)
    private val promptLskf = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    private fun accountMatches(accountId: String?): Boolean =
        accountId != null && try { backend.currentAccountId() == accountId } catch (_: Exception) { false }

    /**
     * One `window.mm` call posted by [SHIM] as `{"method": name, "args": [...]}`. Returns whether it was accepted;
     * calls from another origin or from any frame but the top one are dropped. Main thread.
     */
    fun receive(sourceOrigin: String?, isMainFrame: Boolean, message: String?): Boolean {
        if (!isMainFrame || sourceOrigin == null || sourceOrigin !in ALLOWED_ORIGINS) {
            Log.w(TAG, "Ignoring a recovery bridge call from an untrusted frame")
            return false
        }
        if (message == null || message.length > MAX_MESSAGE_LENGTH) return false
        val call = try { JSONObject(message) } catch (_: JSONException) { return false }
        val args = call.optJSONArray("args") ?: JSONArray()
        fun string(index: Int): String? = if (args.isNull(index)) null else args.optString(index)
        when (call.optString("method")) {
            "setVaultSharedKeys" -> setVaultSharedKeys(string(0), string(1))
            "setConsent" -> setConsent(string(0), string(1), args.optBoolean(2))
            "closeView" -> closeView()
            "notifyDomainReset" -> notifyDomainReset(string(0), string(1), args.optBoolean(2), string(3))
            "addEncryptionRecoveryMethod" -> addEncryptionRecoveryMethod(string(0), string(1), string(2), args.optInt(3))
            else -> return false
        }
        return true
    }

    fun setVaultSharedKeys(accountId: String?, keysJson: String?) = executor.execute {
        if (!accountMatches(accountId)) { Log.w(TAG, "JSBridge account does not match."); failed.set(true); return@execute }
        val delivered = try { parseSharedKeys(keysJson) } catch (e: JSONException) {
            Log.w(TAG, "Couldn't parse key material.")
            host.finish(Activity.RESULT_CANCELED, ERROR_INVALID_DATA); return@execute
        }
        var success = true
        for ((domain, keys) in delivered) {
            try {
                backend.saveKeys(domain, keys)
                if (domain == requestedDomain) requestedStored.set(true)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to store keys for a delivered domain: ${e::class.simpleName}")
                success = false
            } finally { keys.forEach { it.keyMaterial?.fill(0) } }
        }
        if (!requestedStored.get()) failed.set(true)
        else if (requestedDomain == "chromesync") promptLskf.set(true)
        host.deliverStatus(if (success) STATUS_SUCCESS else STATUS_FAILURE)
    }

    fun setConsent(accountId: String?, domain: String?, consent: Boolean) = executor.execute {
        if (!accountMatches(accountId) || domain == null) { Log.w(TAG, "JSBridge account does not match."); return@execute }
        try { backend.setConsent(domain, consent) } catch (e: Exception) { Log.w(TAG, "Failed to set LSKF usage consent: ${e::class.simpleName}") }
    }

    fun notifyDomainReset(accountId: String?, domain: String?, isReset: Boolean, sessionId: String?) = executor.execute {
        if (!accountMatches(accountId) || domain == null) { Log.w(TAG, "JSBridge account does not match."); return@execute }
        try { backend.markKeysStale(domain) } catch (e: Exception) { Log.w(TAG, "Failed to mark keys stale: ${e::class.simpleName}") }
    }

    fun addEncryptionRecoveryMethod(accountId: String?, domainsJson: String?, publicKeyJson: String?, type: Int) = executor.execute {
        if (!accountMatches(accountId)) { Log.w(TAG, "JSBridge account does not match."); failed.set(true); return@execute }
        val (domains, publicKey) = try {
            val key = indexedBytes(JSONObject(publicKeyJson ?: throw JSONException("Missing public key")))
            val array = JSONArray(domainsJson ?: throw JSONException("Missing domains"))
            List(array.length()) { array.getString(it) } to key
        } catch (e: JSONException) {
            Log.w(TAG, "Couldn't parse JSON object.")
            host.finish(Activity.RESULT_CANCELED, ERROR_INVALID_DATA); return@execute
        }
        var success = true
        for (domain in domains) {
            try {
                backend.joinSecurityDomain(domain, publicKey, type)
                if (domain == requestedDomain) requestedStored.set(true)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to add the recovery method to a domain: ${e::class.simpleName}")
                success = false
            }
        }
        if (!requestedStored.get()) failed.set(true)
        host.deliverStatus(if (success) STATUS_SUCCESS else STATUS_FAILURE)
    }

    fun closeView() = executor.execute {
        if (!closed.compareAndSet(false, true)) return@execute
        if (requestedStored.get()) {
            host.finish(Activity.RESULT_OK, null)
        } else {
            try { backend.markKeysStale(requestedDomain) } catch (e: Exception) { Log.w(TAG, "Failed to mark keys stale: ${e::class.simpleName}") }
            host.finish(Activity.RESULT_CANCELED, if (failed.get()) ERROR_INVALID_DATA else null)
        }
        if (promptLskf.get()) {
            try { backend.promptForLskfConsent(requestedDomain) } catch (e: Exception) { Log.w(TAG, "Failed to prompt for lskf consent: ${e::class.simpleName}") }
        }
    }

    companion object {
        const val STATUS_SUCCESS = 1
        const val STATUS_FAILURE = 2
        /** GenericActivity error codes (`com.google.android.gms.auth.folsom.EXTRA_ERROR_CODE`). */
        const val ERROR_PAGE_LOAD = 7
        const val ERROR_INVALID_DATA = 8

        /** The only pages that get `window.mm`: Google's recovery page and the Password Manager it may hand over to. */
        val ALLOWED_ORIGINS = setOf("https://accounts.google.com", "https://passwords.google.com")
        /** The web message listener object [SHIM] posts to. */
        const val LISTENER = "_microgFolsom"
        private const val MAX_MESSAGE_LENGTH = 512 * 1024

        /**
         * Document-start script for [ALLOWED_ORIGINS]: the top frame gets a frozen `window.mm` with the five methods
         * of Google's page contract, each posting its arguments to [LISTENER]. All of them return nothing, as the
         * original Java bridge does; results reach the page through `window.onKeyDataSet`.
         */
        val SHIM = """
            (function() {
              if (window !== window.top || typeof $LISTENER === 'undefined') return;
              var listener = $LISTENER;
              function text(value) {
                if (value === undefined || value === null) return null;
                return typeof value === 'object' ? JSON.stringify(value) : String(value);
              }
              function post(method, args) { listener.postMessage(JSON.stringify({method: method, args: args})); }
              Object.defineProperty(window, 'mm', {value: Object.freeze({
                setVaultSharedKeys: function(accountId, keys) { post('setVaultSharedKeys', [text(accountId), text(keys)]); },
                setConsent: function(accountId, domain, consent) { post('setConsent', [text(accountId), text(domain), !!consent]); },
                closeView: function() { post('closeView', []); },
                notifyDomainReset: function(accountId, domain, isReset, sessionId) {
                  post('notifyDomainReset', [text(accountId), text(domain), !!isReset, text(sessionId)]);
                },
                addEncryptionRecoveryMethod: function(accountId, domains, publicKey, type) {
                  post('addEncryptionRecoveryMethod', [text(accountId), text(domains), text(publicKey), Number(type) | 0]);
                }
              }), writable: false, configurable: false});
            })();
        """.trimIndent()

        /** True when [url] is a page of [ALLOWED_ORIGINS], the only ones told the outcome of a bridge call. */
        fun allowedPage(url: String?): Boolean = try {
            val uri = URI(url ?: return false)
            uri.userInfo == null && uri.port in setOf(-1, 443) && "${uri.scheme}://${uri.host}" in ALLOWED_ORIGINS
        } catch (_: Exception) { false }

        fun statusScript(status: Int): String = "window.onKeyDataSet(" + JSONObject().put("status", status) + ");"

        /** `{"<domain>": [{"epoch": 1, "key": {"0": 12, "1": -3, ...}}, ...], ...}` */
        fun parseSharedKeys(json: String?): LinkedHashMap<String, List<SharedKey>> {
            val root = JSONObject(json ?: throw JSONException("Missing keys"))
            val result = LinkedHashMap<String, List<SharedKey>>()
            try {
                for (domain in root.keys()) {
                    val array = root.getJSONArray(domain)
                    result[domain] = List(array.length()) { i ->
                        val entry = array.getJSONObject(i)
                        SharedKey(entry.getInt("epoch"), indexedBytes(entry.getJSONObject("key")))
                    }
                }
            } catch (e: JSONException) {
                result.values.flatten().forEach { it.keyMaterial?.fill(0) }; throw e
            }
            return result
        }

        /** Google serializes byte arrays as `{"0": b0, "1": b1, ...}`, with signed or unsigned byte values. */
        fun indexedBytes(json: JSONObject): ByteArray = ByteArray(json.length()) { json.getInt(it.toString()).toByte() }
    }
}
