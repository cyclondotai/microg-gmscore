/* SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.constellation

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

/** Play services' own Instance ID tokens: ID format, register3 parameters and the 7-day cache. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class ConstellationIidTokensTest {
    private var now = 1_700_000_000_000L

    private fun tokens(registrar: FakeRegistrar, prefs: android.content.SharedPreferences = testPrefs(), versionCode: Int = 264531035) =
        ConstellationIidTokens(prefs, registrar, versionCode = versionCode, versionName = "26.45.31", sdkInt = 35, now = { now })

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
    fun tokenIsRegisteredOnceAndCachedEvenWhenARefreshIsAsked() = runBlocking {
        val registrar = FakeRegistrar()
        val tokens = tokens(registrar)
        val first = tokens.token(466216207879L)
        val second = tokens.token(466216207879L, forceRefresh = true)
        assertEquals(first, second)
        assertEquals(1, registrar.registrations.size)
        assertEquals("466216207879", registrar.registrations.single().first)
        assertEquals(tokens.instanceId(), first.instanceId)
        assertTrue(first.token.startsWith("${first.instanceId}:"))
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

    @Test
    fun readOnlySenderReusesTheGcmInGmsRegistration() = runBlocking {
        val registrar = FakeRegistrar().apply { gcmInGmsToken = "legacyid:APA91-legacy" }
        val token = tokens(registrar).token(ConstellationProjects.READ_ONLY)
        assertEquals("legacyid:APA91-legacy", token.token)
        assertEquals("legacyid", token.instanceId)
        assertTrue(registrar.registrations.isEmpty())
    }

    @Test
    fun cachedTokenRoundTrip() {
        val cached = ConstellationIidTokens.CachedToken("id:tok|with|bars", 12L, 264531035, 4242L)
        assertEquals(cached, ConstellationIidTokens.CachedToken.parse(cached.serialize()))
        assertEquals(null, ConstellationIidTokens.CachedToken.parse("garbage"))
    }
}
