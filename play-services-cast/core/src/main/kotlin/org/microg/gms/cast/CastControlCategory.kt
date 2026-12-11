/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast

import androidx.mediarouter.media.MediaControlIntent
import com.google.android.gms.cast.CastMediaControlIntent
import org.microg.gms.cast.protocol.CastTcpProber

/**
 * A category that apps use to find the receivers they can work with.
 *
 * Those for a certain app are like `<category>/<app id>/<namespaces>/<flags>/<options>`, see [CastMediaControlIntent].
 */
internal class CastControlCategory private constructor(
    val name: String,
    /** What a receiver has to fulfill: ids of apps it must be able to run, or `%` and a namespace the app it runs must have. */
    val criteria: Set<String>,
    /** Whether this is one of those that are for a certain app. */
    val isAppSpecific: Boolean
) {
    companion object {
        // What the same is called by android.media.MediaRouter2
        const val FEATURE_REMOTE_PLAYBACK = "android.media.route.feature.REMOTE_PLAYBACK"
        const val FEATURE_REMOTE_VIDEO_PLAYBACK = "android.media.route.feature.REMOTE_VIDEO_PLAYBACK"
        const val FEATURE_REMOTE_AUDIO_PLAYBACK = "android.media.route.feature.REMOTE_AUDIO_PLAYBACK"
        const val FEATURE_REMOTE_GROUP_PLAYBACK = "android.media.route.feature.REMOTE_GROUP_PLAYBACK"

        /** The app that plays for those who do not have their own. */
        const val REMOTE_PLAYBACK_APP_ID = CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID

        private val REMOTE_PLAYBACK = setOf(
            CastMediaControlIntent.CATEGORY_CAST_REMOTE_PLAYBACK, MediaControlIntent.CATEGORY_REMOTE_PLAYBACK,
            FEATURE_REMOTE_PLAYBACK, FEATURE_REMOTE_VIDEO_PLAYBACK, FEATURE_REMOTE_AUDIO_PLAYBACK
        )

        /** Returns `null` if Cast has nothing to do with it. */
        fun parse(category: String): CastControlCategory? {
            if (category == CastMediaControlIntent.CATEGORY_CAST) return CastControlCategory(category, emptySet(), false)
            if (category in REMOTE_PLAYBACK) return CastControlCategory(category, setOf(REMOTE_PLAYBACK_APP_ID), false)
            val segments = category.split('/')
            if (segments.size < 2) return null
            val isRemotePlayback = when (segments[0]) {
                CastMediaControlIntent.CATEGORY_CAST -> false
                CastMediaControlIntent.CATEGORY_CAST_REMOTE_PLAYBACK -> true
                else -> return null
            }
            val criteria = LinkedHashSet<String>()
            val appId = segments[1]
            if (appId.isNotEmpty()) criteria.add(appId) else if (isRemotePlayback) criteria.add(REMOTE_PLAYBACK_APP_ID)
            segments.getOrNull(2)?.split(',')?.filter { it.isNotEmpty() }?.mapTo(criteria) {
                CastTcpProber.NAMESPACE_CRITERION_PREFIX + decodeNamespace(it)
            }
            return CastControlCategory(category, criteria, true)
        }

        private val ENCODED_CHARACTER = Regex("%([0-9A-Fa-f]{4})")

        private fun decodeNamespace(encoded: String) = ENCODED_CHARACTER.replace(encoded) { it.groupValues[1].toInt(16).toChar().toString() }
    }
}
