/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast

import androidx.mediarouter.media.MediaControlIntent
import com.google.android.gms.cast.CastMediaControlIntent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class CastControlCategoryTest {
    private fun criteria(category: String) = CastControlCategory.parse(category)!!.criteria

    @Test
    fun `categories of apps`() {
        val category = CastControlCategory.parse(CastMediaControlIntent.categoryForCast("233637de"))!!
        assertEquals("com.google.android.gms.cast.CATEGORY_CAST/233637DE///ALLOW_IPV6", category.name)
        assertEquals(setOf("233637DE"), category.criteria)
        assertTrue(category.isAppSpecific)

        assertEquals(setOf("AB12", "%urn:x-cast:a", "%urn:x-cast:b/ü"), criteria(CastMediaControlIntent.categoryForCast("AB12", listOf("urn:x-cast:a", "urn:x-cast:b/ü"))))
        assertEquals(setOf("%urn:x-cast:a"), criteria(CastMediaControlIntent.categoryForCast(listOf("urn:x-cast:a"))))
        assertEquals(setOf("AB12"), criteria(CastMediaControlIntent.categoryForRemotePlayback("AB12")))
        assertEquals(setOf("CC1AD845"), criteria(CastMediaControlIntent.categoryForRemotePlayback()))
        // As old versions of the SDK have it
        assertEquals(setOf("AB12"), criteria("com.google.android.gms.cast.CATEGORY_CAST/AB12"))
    }

    @Test
    fun `categories of everyone`() {
        assertEquals(emptySet<String>(), criteria(CastMediaControlIntent.CATEGORY_CAST))
        assertEquals(setOf("CC1AD845"), criteria(CastMediaControlIntent.CATEGORY_CAST_REMOTE_PLAYBACK))
        assertEquals(setOf("CC1AD845"), criteria(MediaControlIntent.CATEGORY_REMOTE_PLAYBACK))
        assertEquals(setOf("CC1AD845"), criteria("android.media.route.feature.REMOTE_AUDIO_PLAYBACK"))
    }

    @Test
    fun `malformed categories`() {
        for (category in listOf("", "/", "//", "com.example/AB12", "com.google.android.gms.cast.CATEGORY_CASTLE/AB12", MediaControlIntent.CATEGORY_LIVE_AUDIO)) {
            assertNull(category, CastControlCategory.parse(category))
        }
        assertEquals(emptySet<String>(), criteria("com.google.android.gms.cast.CATEGORY_CAST/"))
        assertEquals(setOf("%a%", "%%zzzz"), criteria("com.google.android.gms.cast.CATEGORY_CAST//,a%,,%zzzz"))
    }
}
