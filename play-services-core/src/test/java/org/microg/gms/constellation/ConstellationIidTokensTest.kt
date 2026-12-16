/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.constellation

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.gcm.GcmConstants
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException

/** Play services' own Instance ID tokens: ID format, register3 parameters, the 7-day cache, refreshes and resets. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class ConstellationIidTokensTest {
    private var now = 1_700_000_000_000L

    private fun tokens(registrar: IidRegistrar, prefs: android.content.SharedPreferences = testPrefs(), versionCode: Int = 264531035) =
        ConstellationIidTokens(prefs, registrar, versionCode = versionCode, versionName = "26.45.31", sdkInt = 35, now = { now })

    /** Answers register3 with [answers] in order (null: a normal token), then with `<appid>:token-<sender>-<n>`. */
    private class ScriptedRegistrar(vararg answers: String?) : IidRegistrar {
        private val answers = ArrayDeque(answers.toList())
        val appIds = mutableListOf<String>()

        override suspend fun androidId(): Long = 4242L

        override suspend fun register(sender: String, extras: Map<String, String>): String {
            appIds += extras.getValue("appid")
            return answers.removeFirstOrNull() ?: "${extras["appid"]}:token-$sender-${appIds.size}"
        }
    }

    @Test
    fun instanceIdOfAKnownKey() {
        assertEquals("dlZvvNqrbrk", ConstellationIidTokens.instanceIdFor("constellation-test-key".toByteArray()))
    }

    @Test
    fun instanceIdIsStableAndShaped() {
        val prefs = testPrefs()
        val id = tokens(FakeRegistrar(), prefs).instanceId()
        assertEquals(id, tokens(FakeRegistrar(), prefs).instanceId())
        assertEquals(11, id.length)
        assertTrue("first character carries the 0x7 nibble: $id", id[0] in "cdef")
        assertTrue(id.all { it.isLetterOrDigit() || it == '-' || it == '_' })
        assertNotEquals(id, tokens(FakeRegistrar()).instanceId())
    }

    @Test
    fun registerExtrasMatchPlayServices() {
        assertEquals(
            linkedMapOf(
                "subscription" to "466216207879",
                "X-subscription" to "466216207879",
                "subtype" to "466216207879",
                "X-subtype" to "466216207879",
                "scope" to "GCM",
                "appid" to "dlZvvNqrbrk",
                "gmsv" to "264531035",
                "osv" to "35",
                "app_ver" to "264531035",
                "app_ver_name" to "26.45.31",
                "cliv" to "iid-264531000",
            ),
            ConstellationIidTokens.registerExtras("466216207879", "dlZvvNqrbrk", 264531035, "26.45.31", 35)
        )
    }

    @Test
    fun tokenIsRegisteredOnceAndCached() = runBlocking {
        val registrar = FakeRegistrar()
        val tokens = tokens(registrar)
        val first = tokens.token(466216207879L)
        val second = tokens.token(466216207879L)
        assertEquals(first, second)
        assertEquals(1, registrar.registrations.size)
        assertEquals("466216207879", registrar.registrations.single().first)
        assertEquals(tokens.instanceId(), first.instanceId)
        assertTrue(first.token.startsWith("${first.instanceId}:"))
    }

    @Test
    fun forcedRefreshRegistersAgainForTheSameInstanceId() = runBlocking {
        val registrar = FakeRegistrar()
        val tokens = tokens(registrar)
        val first = tokens.token(ConstellationProjects.MESSAGES_RCS)
        now += IID_FORCE_REFRESH_MIN_AGE_MILLIS
        val refreshed = tokens.token(ConstellationProjects.MESSAGES_RCS, forceRefresh = true)
        assertEquals(2, registrar.registrations.size)
        assertNotEquals(first.token, refreshed.token)
        assertEquals(first.instanceId, refreshed.instanceId)
        // The new token is the cached one from now on.
        assertEquals(refreshed, tokens.token(ConstellationProjects.MESSAGES_RCS))
        assertEquals(2, registrar.registrations.size)
    }

    @Test
    fun forcedRefreshOfATokenJustRegisteredReturnsIt() = runBlocking {
        val registrar = FakeRegistrar()
        val tokens = tokens(registrar)
        val first = tokens.token(ConstellationProjects.MESSAGES_RCS)
        now += IID_FORCE_REFRESH_MIN_AGE_MILLIS - 1
        assertEquals(first, tokens.token(ConstellationProjects.MESSAGES_RCS, forceRefresh = true))
        assertEquals(1, registrar.registrations.size)
    }

    @Test
    fun tokensArePerSender() = runBlocking {
        val registrar = FakeRegistrar()
        val tokens = tokens(registrar)
        val messages = tokens.token(ConstellationProjects.MESSAGES_RCS)
        val asterism = tokens.token(ConstellationProjects.DEFAULT)
        assertNotEquals(messages.token, asterism.token)
        assertEquals(listOf("466216207879", "496232013492"), registrar.registrations.map { it.first })
    }

    @Test
    fun tokenIsRenewedAfterSevenDays() = runBlocking {
        val registrar = FakeRegistrar()
        val tokens = tokens(registrar)
        tokens.token(1L)
        now += IID_TOKEN_MAX_AGE_MILLIS - 1
        tokens.token(1L)
        assertEquals(1, registrar.registrations.size)
        now += 1
        tokens.token(1L)
        assertEquals(2, registrar.registrations.size)
    }

    @Test
    fun tokenIsRenewedForANewAndroidIdOrVersion() = runBlocking {
        val prefs = testPrefs()
        val registrar = FakeRegistrar()
        tokens(registrar, prefs).token(1L)
        registrar.checkinAndroidId = 5151L
        tokens(registrar, prefs).token(1L)
        assertEquals(2, registrar.registrations.size)
        tokens(registrar, prefs, versionCode = 264600000).token(1L)
        assertEquals(3, registrar.registrations.size)
        tokens(registrar, prefs, versionCode = 264600000).token(1L)
        assertEquals(3, registrar.registrations.size)
    }

    @Test
    fun noCheckinIsAnError() {
        val tokens = tokens(FakeRegistrar(checkinAndroidId = 0L))
        assertThrows(IOException::class.java) { runBlocking { tokens.token(1L) } }
    }

    @Test
    fun registrationFailureIsNotCached() = runBlocking {
        val registrar = FakeRegistrar().apply { failure = IOException("PHONE_REGISTRATION_ERROR") }
        val tokens = tokens(registrar)
        assertThrows(IOException::class.java) { runBlocking { tokens.token(1L) } }
        registrar.failure = null
        tokens.token(1L)
        assertEquals(1, registrar.registrations.size)
    }

    /**
     * CYC-4248: the read-only token must be an Instance ID token of the same Instance ID as the Sync token (appid set),
     * not GcmInGmsService's appid-less registration, or GetVerifiedPhoneNumbers answers "could not verify iid_token".
     */
    @Test
    fun readOnlySenderGetsAnInstanceIdTokenOfTheSyncInstance() = runBlocking {
        val registrar = FakeRegistrar()
        val tokens = tokens(registrar)
        val readOnly = tokens.token(ConstellationProjects.READ_ONLY)
        val sync = tokens.token(ConstellationProjects.DEFAULT)
        assertEquals(readOnly.instanceId, sync.instanceId)
        assertTrue(readOnly.token.startsWith("${tokens.instanceId()}:"))
        assertTrue(sync.token.startsWith("${tokens.instanceId()}:"))
        val (sender, extras) = registrar.registrations.first()
        assertEquals(ConstellationProjects.READ_ONLY.toString(), sender)
        assertEquals(tokens.instanceId(), extras["appid"])
        assertEquals("GCM", extras["scope"])
    }

    @Test
    fun readOnlyTokenIsRegisteredAgainForANewInstanceId() = runBlocking {
        val prefs = testPrefs()
        prefs.edit().putString("invalidated_gcm_token", "legacy:APA91-legacy").commit()
        val registrar = FakeRegistrar()
        val tokens = tokens(registrar, prefs)
        val before = tokens.token(ConstellationProjects.READ_ONLY)
        assertTrue("an old build's reuse marker is dropped", !prefs.contains("invalidated_gcm_token"))
        tokens.onInstanceIdEvent(IidEvent.RESET)
        val after = tokens.token(ConstellationProjects.READ_ONLY)
        assertNotEquals(before.instanceId, after.instanceId)
        assertTrue(after.token.startsWith("${after.instanceId}:"))
        assertEquals(2, registrar.registrations.size)
    }

    @Test
    fun anRstAnswerMakesANewInstanceIdAndRegistersIt() = runBlocking {
        val prefs = testPrefs()
        val registrar = ScriptedRegistrar("RST|1700000000")
        val tokens = tokens(registrar, prefs)
        val oldId = tokens.instanceId()
        val token = tokens.token(ConstellationProjects.MESSAGES_RCS)
        val newId = tokens.instanceId()
        assertNotEquals(oldId, newId)
        assertEquals(listOf(oldId, newId), registrar.appIds)
        assertEquals(newId, token.instanceId)
        assertTrue(token.token.startsWith("$newId:"))
        // The new Instance ID and its token survive a restart.
        assertEquals(token, tokens(registrar, prefs).token(ConstellationProjects.MESSAGES_RCS))
        assertEquals(2, registrar.appIds.size)
    }

    @Test
    fun anRstAnswerDropsTheOtherSendersTokens() = runBlocking {
        val registrar = ScriptedRegistrar(null, "RST")
        val tokens = tokens(registrar)
        val asterism = tokens.token(ConstellationProjects.DEFAULT)
        tokens.token(ConstellationProjects.MESSAGES_RCS)
        val renewed = tokens.token(ConstellationProjects.DEFAULT)
        assertEquals(4, registrar.appIds.size)
        assertNotEquals(asterism.instanceId, renewed.instanceId)
        assertEquals(tokens.instanceId(), renewed.instanceId)
    }

    @Test
    fun repeatedRstAnswersFailAsServiceNotAvailableAndCacheNothing() = runBlocking {
        val registrar = ScriptedRegistrar("RST", "RST")
        val tokens = tokens(registrar)
        val e = assertThrows(IOException::class.java) { runBlocking { tokens.token(ConstellationProjects.MESSAGES_RCS) } }
        assertEquals("SERVICE_NOT_AVAILABLE", e.message)
        assertEquals(2, registrar.appIds.size)
        val token = tokens.token(ConstellationProjects.MESSAGES_RCS)
        assertEquals(3, registrar.appIds.size)
        assertTrue(token.token.startsWith("${tokens.instanceId()}:"))
    }

    @Test
    fun instanceIdMessagesAreClassifiedLikeTheInstanceIdLibrary() {
        assertEquals(IidEvent.RESET, IidEvent.of("google.com/iid", "RST"))
        assertEquals(IidEvent.RESET_IF_REGISTERED, IidEvent.of("google.com/iid", "RST_FULL"))
        assertEquals(IidEvent.DROP_TOKENS, IidEvent.of("google.com/iid", "SYNC"))
        assertEquals(IidEvent.DROP_TOKENS, IidEvent.of("google.com/iid", null))
        assertEquals(IidEvent.DROP_TOKENS, IidEvent.of("gcm.googleapis.com/refresh", null))
        assertNull(IidEvent.of("466216207879", "RST"))
        assertNull(IidEvent.of(null, "RST"))
    }

    @Test
    fun aResetMessageMakesANewInstanceIdAndDropsEveryToken() = runBlocking {
        val registrar = FakeRegistrar()
        val tokens = tokens(registrar)
        val old = tokens.token(ConstellationProjects.MESSAGES_RCS)
        tokens.token(ConstellationProjects.DEFAULT)
        tokens.onInstanceIdEvent(IidEvent.RESET)
        val renewed = tokens.token(ConstellationProjects.MESSAGES_RCS)
        assertNotEquals(old.instanceId, renewed.instanceId)
        assertTrue(renewed.token.startsWith("${renewed.instanceId}:"))
        tokens.token(ConstellationProjects.DEFAULT)
        assertEquals(4, registrar.registrations.size)
    }

    @Test
    fun aFullResetMessageResetsOnlyARegisteredInstanceId() = runBlocking {
        val registrar = FakeRegistrar()
        val tokens = tokens(registrar)
        val unregistered = tokens.instanceId()
        tokens.onInstanceIdEvent(IidEvent.RESET_IF_REGISTERED)
        assertEquals(unregistered, tokens.instanceId())
        tokens.token(ConstellationProjects.MESSAGES_RCS)
        tokens.onInstanceIdEvent(IidEvent.RESET_IF_REGISTERED)
        assertNotEquals(unregistered, tokens.instanceId())
    }

    @Test
    fun aSyncMessageDropsTokensButKeepsTheInstanceId() = runBlocking {
        val registrar = FakeRegistrar()
        val tokens = tokens(registrar)
        val old = tokens.token(ConstellationProjects.MESSAGES_RCS)
        tokens.onInstanceIdEvent(IidEvent.DROP_TOKENS)
        val renewed = tokens.token(ConstellationProjects.MESSAGES_RCS)
        assertEquals(old.instanceId, renewed.instanceId)
        assertNotEquals(old.token, renewed.token)
        assertEquals(2, registrar.registrations.size)
    }

    @Test
    fun theReceiverAppliesInstanceIdMessages() {
        val context = RuntimeEnvironment.getApplication()
        val tokens = ConstellationIidTokens.get(context)
        val before = tokens.instanceId()
        context.registerReceiver(ConstellationIidEventReceiver(), IntentFilter(GcmConstants.ACTION_C2DM_RECEIVE), Context.RECEIVER_NOT_EXPORTED)
        context.sendBroadcast(Intent(GcmConstants.ACTION_C2DM_RECEIVE).apply {
            setPackage(context.packageName)
            putExtra(GcmConstants.EXTRA_FROM, GcmConstants.GCMID_INSTANCE_ID)
            putExtra(EXTRA_IID_COMMAND, "RST")
        })
        awaitOnMain { tokens.instanceId() != before }
    }

    @Test
    fun theReceiverIgnoresOtherMessages() {
        val context = RuntimeEnvironment.getApplication()
        val tokens = ConstellationIidTokens.get(context)
        val before = tokens.instanceId()
        val receiver = ConstellationIidEventReceiver()
        receiver.onReceive(context, Intent(GcmConstants.ACTION_C2DM_RECEIVE).putExtra(GcmConstants.EXTRA_FROM, "466216207879").putExtra(EXTRA_IID_COMMAND, "RST"))
        receiver.onReceive(context, Intent("org.microg.gms.gcm.CONNECTED").putExtra(GcmConstants.EXTRA_FROM, GcmConstants.GCMID_INSTANCE_ID))
        assertEquals(before, tokens.instanceId())
    }

    @Test
    fun cachedTokenRoundTrip() {
        val cached = ConstellationIidTokens.CachedToken("id:tok|with|bars", 12L, 264531035, 4242L)
        assertEquals(cached, ConstellationIidTokens.CachedToken.parse(cached.serialize()))
        assertEquals(null, ConstellationIidTokens.CachedToken.parse("garbage"))
        assertTrue(!ConstellationIidTokens.CachedToken("RST", 12L, 264531035, 4242L).isValid(12L, 264531035, 4242L))
    }

    @Test
    fun gcmCryptAuthConstellationAndAppCertShareOneInstanceIdWithoutClobbering() = runBlocking {
        val registrar = FakeRegistrar()
        val tokens = tokens(registrar)
        val gcm745 = tokens.token("745476177629", "GCM")
        val constellationReadOnly = tokens.token(ConstellationProjects.READ_ONLY)
        val cryptAuth165 = tokens.token("16502139086", "GCM")
        val appCert745 = tokens.token("745476177629", "DeviceKeyRequest")

        assertEquals(gcm745, constellationReadOnly)
        assertEquals(gcm745.instanceId, cryptAuth165.instanceId)
        assertEquals(gcm745.instanceId, appCert745.instanceId)
        assertNotEquals(gcm745.token, appCert745.token)
        assertEquals(3, registrar.registrations.size)
        assertEquals("DeviceKeyRequest", registrar.registrations[2].second["scope"])

        assertEquals(gcm745, tokens.cachedToken("745476177629", "GCM", 4242L))
        assertEquals(cryptAuth165, tokens.cachedToken("16502139086", "GCM", 4242L))
        assertEquals(appCert745, tokens.cachedToken("745476177629", "DeviceKeyRequest", 4242L))

        tokens.dropToken("16502139086", "GCM")
        assertNull(tokens.cachedToken("16502139086", "GCM", 4242L))
        assertEquals(gcm745, tokens.cachedToken("745476177629", "GCM", 4242L))
    }

    @Test
    fun gmsInstanceIdProviderServesPersistentInstanceId() {
        val context = RuntimeEnvironment.getApplication()
        val provider = org.robolectric.Robolectric.setupContentProvider(
            GmsInstanceIdProvider::class.java,
            "${context.packageName}.cyclon.iid",
        )
        val reply = provider.call("instance_id", null, null)
        assertEquals(ConstellationIidTokens.get(context).instanceId(), reply.getString("instance_id"))
        val bad = provider.call("unknown", null, null)
        assertEquals("Unsupported method", bad.getString("error"))
    }
}
