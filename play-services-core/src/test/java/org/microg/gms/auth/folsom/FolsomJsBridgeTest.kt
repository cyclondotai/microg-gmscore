/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.auth.folsom

import android.app.Activity
import com.google.android.gms.auth.folsom.SharedKey
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.auth.folsom.ui.FolsomBridgeBackend
import org.microg.gms.auth.folsom.ui.FolsomBridgeHost
import org.microg.gms.auth.folsom.ui.FolsomJsBridge
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.Executor

/** The `window.mm` interface of Google's recovery page (GMS 26.45.31 FolsomJsBridge). */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class FolsomJsBridgeTest {
    private class Backend(var accountId: String? = "1234") : FolsomBridgeBackend {
        val saved = LinkedHashMap<String, List<Pair<Int, ByteArray>>>()
        val consents = ArrayList<Pair<String, Boolean>>()
        val stale = ArrayList<String>()
        val joined = ArrayList<Triple<String, ByteArray, Int>>()
        val prompted = ArrayList<String>()
        val failingDomains = HashSet<String>()
        /** Runs before a join is recorded; a test routes it through FolsomDirect. */
        var join: ((String, ByteArray, Int) -> Unit)? = null
        override fun currentAccountId() = accountId
        override fun saveKeys(domain: String, keys: List<SharedKey>) {
            if (domain in failingDomains) throw IllegalStateException()
            saved[domain] = keys.map { it.key to it.keyMaterial!!.copyOf() }
        }
        override fun setConsent(domain: String, consent: Boolean) { consents.add(domain to consent) }
        override fun markKeysStale(domain: String) { stale.add(domain) }
        override fun joinSecurityDomain(domain: String, publicKey: ByteArray, type: Int) {
            if (domain in failingDomains) throw IllegalStateException()
            join?.invoke(domain, publicKey, type)
            joined.add(Triple(domain, publicKey, type))
        }
        override fun promptForLskfConsent(domain: String) { prompted.add(domain) }
    }

    private class Host : FolsomBridgeHost {
        val statuses = ArrayList<Int>()
        val finishes = ArrayList<Pair<Int, Int?>>()
        override fun deliverStatus(status: Int) { statuses.add(status) }
        override fun finish(resultCode: Int, errorCode: Int?) { finishes.add(resultCode to errorCode) }
    }

    private val direct = Executor { it.run() }
    private val keysJson = """{"chromesync":[{"epoch":3,"key":{"0":1,"1":-1,"2":255}}],"hw_protected":[{"epoch":1,"key":{"0":7}}]}"""

    private fun bridge(domain: String = "chromesync", backend: Backend = Backend(), host: Host = Host()) =
        Triple(FolsomJsBridge(domain, backend, host, direct), backend, host)

    @Test fun deliveredKeysAreStoredPerDomainAndReportStatusOne() {
        val (bridge, backend, host) = bridge()
        bridge.setVaultSharedKeys("1234", keysJson)
        assertEquals(listOf("chromesync", "hw_protected"), backend.saved.keys.toList())
        assertEquals(3, backend.saved["chromesync"]!!.single().first)
        assertArrayEquals("signed and unsigned byte values", byteArrayOf(1, -1, -1), backend.saved["chromesync"]!!.single().second)
        assertEquals(listOf(FolsomJsBridge.STATUS_SUCCESS), host.statuses)
        bridge.closeView()
        assertEquals(listOf(Activity.RESULT_OK to null), host.finishes)
        assertEquals("chromesync asks for screen lock consent after closing", listOf("chromesync"), backend.prompted)
    }

    @Test fun aFailedDomainReportsStatusTwo() {
        val backend = Backend().apply { failingDomains.add("hw_protected") }
        val (bridge, _, host) = bridge(backend = backend)
        bridge.setVaultSharedKeys("1234", keysJson)
        assertEquals(listOf(FolsomJsBridge.STATUS_FAILURE), host.statuses)
        bridge.closeView()
        assertEquals("the requested domain was stored", listOf(Activity.RESULT_OK to null), host.finishes)
    }

    @Test fun anotherAccountIsIgnoredWithoutCallback() {
        val (bridge, backend, host) = bridge()
        bridge.setVaultSharedKeys("9999", keysJson)
        assertTrue(backend.saved.isEmpty())
        assertTrue(host.statuses.isEmpty())
        bridge.closeView()
        assertEquals(listOf(Activity.RESULT_CANCELED to FolsomJsBridge.ERROR_INVALID_DATA), host.finishes)
        assertEquals(listOf("chromesync"), backend.stale)
    }

    @Test fun unreadableKeysFinishWithInvalidData() {
        val (bridge, backend, host) = bridge()
        bridge.setVaultSharedKeys("1234", "{not json")
        assertTrue(backend.saved.isEmpty())
        assertEquals(listOf(Activity.RESULT_CANCELED to FolsomJsBridge.ERROR_INVALID_DATA), host.finishes)
    }

    @Test fun setConsentAndDomainResetAnswerNothing() {
        val (bridge, backend, host) = bridge()
        bridge.setConsent("1234", "chromesync", true)
        bridge.notifyDomainReset("1234", "chromesync", true, "session")
        assertEquals(listOf("chromesync" to true), backend.consents)
        assertEquals(listOf("chromesync"), backend.stale)
        assertTrue(host.statuses.isEmpty())
        assertTrue(host.finishes.isEmpty())
    }

    @Test fun closingWithoutKeysCancelsWithoutError() {
        val (bridge, backend, host) = bridge()
        bridge.closeView()
        bridge.closeView()
        assertEquals("closeView finishes once", listOf(Activity.RESULT_CANCELED to null), host.finishes)
        assertEquals(listOf("chromesync"), backend.stale)
        assertTrue(backend.prompted.isEmpty())
    }

    @Test fun addEncryptionRecoveryMethodJoinsEveryDomainDirectly() {
        val (bridge, backend, host) = bridge(domain = "hw_protected")
        bridge.addEncryptionRecoveryMethod("1234", """["hw_protected","chromesync"]""", """{"0":4,"1":-128,"2":127}""", 6)
        assertEquals(listOf("hw_protected", "chromesync"), backend.joined.map { it.first })
        assertArrayEquals(byteArrayOf(4, -128, 127), backend.joined.first().second)
        assertEquals(6, backend.joined.first().third)
        assertEquals(listOf(FolsomJsBridge.STATUS_SUCCESS), host.statuses)
        bridge.closeView()
        assertEquals(listOf(Activity.RESULT_OK to null), host.finishes)
        assertTrue("only chromesync key delivery prompts for consent", backend.prompted.isEmpty())
    }

    private fun call(method: String, vararg args: Any) =
        JSONObject().put("method", method).put("args", JSONArray().apply { args.forEach { put(it) } }).toString()

    private val vaultCalls = listOf(
        call("setVaultSharedKeys", "1234", keysJson),
        call("addEncryptionRecoveryMethod", "1234", """["chromesync"]""", """{"0":4}""", 6),
        call("notifyDomainReset", "1234", "chromesync", true, "session"),
        call("setConsent", "1234", "chromesync", true),
        call("closeView"),
    )

    @Test fun untrustedOriginsAndFramesCannotReachTheVault() {
        val untrusted = listOf(
            "https://evil.example" to true,
            "https://accounts.google.com.evil.example" to true,
            "http://accounts.google.com" to true,
            "https://accounts.google.com:8443" to true,
            "https://myaccount.google.com" to true,
            "null" to true,
            "https://evil.example" to false,
            // A frame of Google's own origin is still not the page that holds the recovery session.
            "https://accounts.google.com" to false,
            "https://passwords.google.com" to false,
        )
        for ((origin, mainFrame) in untrusted) {
            val (bridge, backend, host) = bridge()
            for (message in vaultCalls) assertFalse("$origin main=$mainFrame", bridge.receive(origin, mainFrame, message))
            assertFalse(bridge.receive(null, true, vaultCalls.first()))
            assertTrue(backend.saved.isEmpty()); assertTrue(backend.joined.isEmpty()); assertTrue(backend.stale.isEmpty())
            assertTrue(backend.consents.isEmpty()); assertTrue(backend.prompted.isEmpty())
            assertTrue(host.statuses.isEmpty()); assertTrue(host.finishes.isEmpty())
        }
    }

    @Test fun googleRecoveryAndPasswordManagerTopFramesReachTheVault() {
        val (bridge, backend, host) = bridge()
        assertTrue(bridge.receive("https://accounts.google.com", true, call("setVaultSharedKeys", "1234", keysJson)))
        assertEquals(listOf("chromesync", "hw_protected"), backend.saved.keys.toList())
        assertTrue(bridge.receive("https://passwords.google.com", true, call("setConsent", "1234", "chromesync", true)))
        assertTrue(bridge.receive("https://passwords.google.com", true, call("notifyDomainReset", "1234", "hw_protected", true, "s")))
        assertTrue(bridge.receive("https://passwords.google.com", true,
            call("addEncryptionRecoveryMethod", "1234", """["chromesync"]""", """{"0":4,"1":-1}""", 6)))
        assertTrue(bridge.receive("https://accounts.google.com", true, call("closeView")))
        assertEquals(listOf("chromesync" to true), backend.consents)
        assertEquals(listOf("hw_protected"), backend.stale)
        assertEquals(Triple("chromesync", 6, 2), backend.joined.single().let { Triple(it.first, it.third, it.second.size) })
        assertEquals(listOf(FolsomJsBridge.STATUS_SUCCESS, FolsomJsBridge.STATUS_SUCCESS), host.statuses)
        assertEquals(listOf(Activity.RESULT_OK to null), host.finishes)
    }

    @Test fun malformedOrUnknownCallsAreDropped() {
        val (bridge, backend, host) = bridge()
        assertFalse(bridge.receive("https://accounts.google.com", true, "{not json"))
        assertFalse(bridge.receive("https://accounts.google.com", true, null))
        assertFalse(bridge.receive("https://accounts.google.com", true, call("eval", "1234")))
        assertFalse(bridge.receive("https://accounts.google.com", true, "x".repeat(512 * 1024 + 1)))
        assertTrue(backend.saved.isEmpty()); assertTrue(host.statuses.isEmpty()); assertTrue(host.finishes.isEmpty())
    }

    @Test fun shimDefinesWindowMmOnlyInTheTopFrame() {
        val shim = FolsomJsBridge.SHIM
        assertTrue(shim.contains("window !== window.top"))
        assertTrue(shim.contains("typeof _microgFolsom === 'undefined'"))
        for (method in listOf("setVaultSharedKeys", "setConsent", "closeView", "notifyDomainReset", "addEncryptionRecoveryMethod"))
            assertTrue(method, shim.contains("$method: function("))
        assertTrue(shim.contains("writable: false, configurable: false"))
        assertEquals("_microgFolsom", FolsomJsBridge.LISTENER)
        assertEquals(setOf("https://accounts.google.com", "https://passwords.google.com"), FolsomJsBridge.ALLOWED_ORIGINS)
    }

    @Test fun onlyGooglePagesAreToldTheOutcome() {
        assertTrue(FolsomJsBridge.allowedPage("https://accounts.google.com/encryption/unlock/android?x=1"))
        assertTrue(FolsomJsBridge.allowedPage("https://passwords.google.com/"))
        for (url in listOf(null, "", "https://evil.example/", "https://accounts.google.com.evil.example/", "http://accounts.google.com/",
            "https://user@accounts.google.com/", "https://accounts.google.com:8443/", "javascript:alert(1)"))
            assertFalse(url.toString(), FolsomJsBridge.allowedPage(url))
    }

    /** GMS JoinSecurityDomainOperation answers a screen-lock member of hw_protected without joining anything. */
    @Test fun screenLockMemberOfHwProtectedIsANoOpThroughTheBridge() {
        val context = RuntimeEnvironment.getApplication()
        val fence = FolsomAccountFence("owner@example.com", "1234") { "1234" }
        val backend = Backend().apply { join = { domain, key, type -> FolsomDirect.joinSecurityDomain(context, fence, domain, key, type) } }
        val (hw, _, host) = bridge(domain = "hw_protected", backend = backend)
        // Not a valid SecureBox key, and no account to sign in with: only the no-op can succeed.
        assertTrue(hw.receive("https://accounts.google.com", true, call("addEncryptionRecoveryMethod", "1234", """["hw_protected"]""", """{"0":1}""", 3)))
        assertEquals(listOf(FolsomJsBridge.STATUS_SUCCESS), host.statuses)
        hw.closeView()
        assertEquals(listOf(Activity.RESULT_OK to null), host.finishes)

        val (other, _, otherHost) = bridge(domain = "chromesync", backend = Backend().apply {
            join = { domain, key, type -> FolsomDirect.joinSecurityDomain(context, fence, domain, key, type) }
        })
        other.addEncryptionRecoveryMethod("1234", """["chromesync"]""", """{"0":1}""", 3)
        assertEquals("type 3 is a no-op for hw_protected only", listOf(FolsomJsBridge.STATUS_FAILURE), otherHost.statuses)
    }

    @Test fun statusScriptCallsOnKeyDataSet() {
        assertEquals("window.onKeyDataSet({\"status\":1});", FolsomJsBridge.statusScript(1))
        assertEquals("window.onKeyDataSet({\"status\":2});", FolsomJsBridge.statusScript(2))
    }

    @Test fun indexedBytesKeepsOrderAndSign() {
        assertArrayEquals(byteArrayOf(0, -1, 127, -128), FolsomJsBridge.indexedBytes(JSONObject("""{"1":-1,"0":0,"3":128,"2":127}""")))
    }

    @Test fun allowedPageHandlesUnescapedQueryCharactersAndRejectsLookalikes() {
        assertTrue(FolsomJsBridge.allowedPage("https://accounts.google.com/v3/signin?a=1|2&b={x}^`#frag"))
        assertTrue(FolsomJsBridge.allowedPage("https://passwords.google.com/embedded/encryption/enroll/intro?hl=en-US"))
        assertTrue(FolsomJsBridge.allowedPage("https://accounts.google.com"))
        assertFalse(FolsomJsBridge.allowedPage("https://accounts.google.com.evil.example/x"))
        assertFalse(FolsomJsBridge.allowedPage("https://accounts.google.com@evil.example/x"))
        assertFalse(FolsomJsBridge.allowedPage("http://accounts.google.com/x"))
        assertFalse(FolsomJsBridge.allowedPage(null))
    }
}
