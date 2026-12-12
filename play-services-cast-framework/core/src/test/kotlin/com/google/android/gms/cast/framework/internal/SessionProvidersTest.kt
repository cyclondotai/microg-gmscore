/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.cast.framework.internal

import com.google.android.gms.cast.CastMediaControlIntent
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class SessionProvidersTest {
    private val module = CastDynamiteModuleImpl()

    private fun find(applicationId: String?, namespaces: List<String>, vararg categories: String): String? {
        val binders = categories.associateWith { FakeSessionProvider(module, castOptions(), it).asBinder() }
        return SessionProviders(binders).findForApplication(applicationId, namespaces)?.category
    }

    @Test
    fun applicationId() {
        assertEquals(CATEGORY, find(APP_ID, emptyList(), CATEGORY))
        assertEquals(CATEGORY, find(APP_ID.lowercase(), emptyList(), CATEGORY))
        assertEquals(CATEGORY, CastMediaControlIntent.categoryForCast(APP_ID))
    }

    @Test
    fun customNamespaces() {
        val namespaces = listOf("urn:x-cast:com.example.a", "urn:x-cast:com.example.b")
        val category = "com.google.android.gms.cast.CATEGORY_CAST/CC1AD845/urn:x-cast:com.example.a,urn:x-cast:com.example.b//ALLOW_IPV6"
        assertEquals(category, find(APP_ID, namespaces, CATEGORY, category))
        assertEquals(CATEGORY, find(APP_ID, emptyList(), category, CATEGORY))
        // Namespaces in another order, or of another version of the options
        assertEquals(category, find(APP_ID, namespaces.reversed(), category))
        assertEquals(category, find(APP_ID, emptyList(), category))
        assertEquals(CATEGORY, find(APP_ID, namespaces, CATEGORY))
    }

    @Test
    fun namespacesTheCastSdkDoesNotAccept() {
        assertEquals(CATEGORY, find(APP_ID, listOf("invalid"), CATEGORY))
        assertEquals(CATEGORY, find(APP_ID, listOf("urn:x-cast:" + "a".repeat(200)), CATEGORY))
    }

    @Test
    fun categoriesOfOtherVersions() {
        for (category in listOf(
            "com.google.android.gms.cast.CATEGORY_CAST/CC1AD845",
            "com.google.android.gms.cast.CATEGORY_CAST/CC1AD845/",
            "com.google.android.gms.cast.CATEGORY_CAST/CC1AD845///ALLOW_IPV6",
            "com.google.android.gms.cast.CATEGORY_CAST/cc1ad845///SOMETHING_NEW",
        )) assertEquals(category, find(APP_ID, emptyList(), category))
    }

    @Test
    fun noMatch() {
        assertNull(find(APP_ID, emptyList()))
        assertNull(find(null, emptyList(), CATEGORY))
        assertNull(find("", emptyList(), CATEGORY, "com.google.android.gms.cast.CATEGORY_CAST////ALLOW_IPV6"))
        assertNull(find(APP_ID, emptyList(), CATEGORY.replace(APP_ID, APP_ID + "0")))
        assertNull(find(APP_ID + "0", emptyList(), CATEGORY))
        assertNull(find(APP_ID, emptyList(), "com.google.android.gms.cast.CATEGORY_CAST_REMOTE_PLAYBACK/CC1AD845", "com.example/CC1AD845"))
        assertNull(find("not hex", emptyList(), CATEGORY))
    }

    @Test
    fun applicationIdThatIsNotHexadecimal() {
        // Accepted by older versions
        val category = "com.google.android.gms.cast.CATEGORY_CAST/EXAMPLE"
        assertEquals(category, find("example", emptyList(), CATEGORY, category))
    }

    @Test
    fun byCategory() {
        val provider = FakeSessionProvider(module, castOptions(), CATEGORY)
        val providers = SessionProviders(mapOf(CATEGORY to provider.asBinder(), "missing" to null))
        assertSame(provider, providers.get(CATEGORY))
        assertNull(providers.get("missing"))
        assertNull(providers.get(null))
        assertEquals(setOf(CATEGORY), providers.categories)
        assertTrue(SessionProviders(null).categories.isEmpty())
    }
}
