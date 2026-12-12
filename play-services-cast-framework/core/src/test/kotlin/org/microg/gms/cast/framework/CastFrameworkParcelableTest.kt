/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast.framework

import com.google.android.gms.cast.CredentialsData
import com.google.android.gms.cast.LaunchOptions
import com.google.android.gms.cast.framework.CastExperimentOptions
import com.google.android.gms.cast.framework.CastFeatureVersions
import com.google.android.gms.cast.framework.CastOptions
import com.google.android.gms.cast.framework.media.*
import com.google.android.gms.common.internal.safeparcel.SafeParcelWriter.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The parcelables of play-services-cast-framework 19.0.0 to 23.0.0.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class CastFrameworkParcelableTest {
    private val imagePicker = object : IImagePicker.Stub(), IImagePicker by IImagePicker.Default() {
        override fun asBinder() = this
    }
    private val actionsProvider = object : INotificationActionsProvider.Stub(), INotificationActionsProvider by INotificationActionsProvider.Default() {
        override fun asBinder() = this
    }

    private val launchOptions = LaunchOptions().apply {
        relaunchIfRunning = true
        language = "de-DE"
        credentialsData = CredentialsData.Builder().setCredentials("token").build()
    }

    /** With every field set, as written by play-services-cast-framework 23.0.0. */
    private fun notificationOptions() = readFields(NotificationOptions.CREATOR) {
        writeStringList(it, 2, listOf("play", "stop"), false)
        write(it, 3, intArrayOf(0, 1), false)
        write(it, 4, 30000L)
        write(it, 5, "com.example.Activity", false)
        for (id in 6..32) write(it, id, 1000 + id)
        write(it, 33, actionsProvider, false)
        write(it, 34, true)
        write(it, 35, true)
    }

    private fun castMediaOptions() = readFields(CastMediaOptions.CREATOR) {
        write(it, 2, "com.example.Receiver", false)
        write(it, 3, "com.example.Expanded", false)
        write(it, 4, imagePicker, false)
        write(it, 5, notificationOptions(), 0, false)
        write(it, 6, true)
        write(it, 7, true)
    }

    private fun castOptions() = readFields(CastOptions.CREATOR) {
        write(it, 2, "CC1AD845", false)
        writeStringList(it, 3, listOf("urn:x-cast:a"), false)
        write(it, 4, true)
        write(it, 5, launchOptions, 0, false)
        write(it, 6, true)
        write(it, 7, castMediaOptions(), 0, false)
        write(it, 8, true)
        write(it, 9, 0.05)
        write(it, 10, true)
        write(it, 11, true)
        write(it, 12, true)
        writeStringList(it, 13, listOf("233637DE"), false)
        write(it, 14, true)
        write(it, 15, 0)
        write(it, 16, true)
        write(it, 17, CastExperimentOptions().apply { appVisibilityDetectorFixed = true }, 0, false)
        write(it, 18, CastFeatureVersions().apply { persistentCastIconVersion = 2 }, 0, false)
        write(it, 19, true)
        write(it, 20, true)
        write(it, 21, true)
        write(it, 99, "from a newer SDK", false)
    }

    @Test
    fun notificationOptionsRoundTrip() {
        assertEquals((2..35).toList(), fieldIds(notificationOptions()))
        assertNotificationOptions(notificationOptions())
        assertNotificationOptions(parcelRoundTrip(notificationOptions(), NotificationOptions.CREATOR))
    }

    private fun assertNotificationOptions(options: NotificationOptions) {
        assertEquals(listOf("play", "stop"), options.actions)
        assertArrayEquals(intArrayOf(0, 1), options.compatActionIndices)
        assertEquals(30000L, options.skipStepMs)
        assertEquals("com.example.Activity", options.targetActivityClassName)
        assertEquals((1006..1032).toList(), options.run {
            listOf(
                smallIconDrawableResId, stopLiveStreamDrawableResId, pauseDrawableResId, playDrawableResId, skipNextDrawableResId, skipPrevDrawableResId,
                forwardDrawableResId, forward10DrawableResId, forward30DrawableResId, rewindDrawableResId, rewind10DrawableResId, rewind30DrawableResId,
                disconnectDrawableResId, imageSizeDimenResId, castingToDeviceStringResId, stopLiveStreamTitleResId, pauseTitleResId, playTitleResId,
                skipNextTitleResId, skipPrevTitleResId, forwardTitleResId, forward10TitleResId, forward30TitleResId, rewindTitleResId, rewind10TitleResId,
                rewind30TitleResId, disconnectTitleResId
            )
        })
        assertSame(actionsProvider, options.notificationActionsProvider)
        assertTrue(options.isSkipToPrevSlotReserved)
        assertTrue(options.isSkipToNextSlotReserved)
    }

    @Test
    fun castMediaOptionsRoundTrip() {
        assertEquals((2..7).toList(), fieldIds(castMediaOptions()))
        assertCastMediaOptions(castMediaOptions())
        assertCastMediaOptions(parcelRoundTrip(castMediaOptions(), CastMediaOptions.CREATOR))
    }

    private fun assertCastMediaOptions(options: CastMediaOptions) {
        assertEquals("com.example.Receiver", options.mediaIntentReceiverClassName)
        assertEquals("com.example.Expanded", options.expandedControllerActivityClassName)
        assertSame(imagePicker, options.imagePicker)
        assertNotificationOptions(options.notificationOptions)
        assertTrue(options.isRemoteControlNotificationDisabled)
        assertTrue(options.mediaSessionEnabled)
    }

    @Test
    fun castOptionsRoundTrip() {
        assertEquals((2..21).toList(), fieldIds(castOptions()))
        assertCastOptions(castOptions())
        assertCastOptions(parcelRoundTrip(castOptions(), CastOptions.CREATOR))
    }

    private fun assertCastOptions(options: CastOptions) {
        assertEquals("CC1AD845", options.receiverApplicationId)
        assertEquals(listOf("urn:x-cast:a"), options.supportedNamespaces)
        assertTrue(options.stopReceiverApplicationWhenEndingSession)
        assertEquals(launchOptions, options.launchOptions)
        assertTrue(options.resumeSavedSession)
        assertCastMediaOptions(options.castMediaOptions)
        assertTrue(options.enableReconnectionService)
        assertEquals(0.05, options.volumeDeltaBeforeIceCreamSandwich, 0.0)
        assertTrue(options.isIpv6SupportEnabled)
        assertTrue(options.showSystemOutputSwitcherOnCastIconClick)
        assertTrue(options.isRemoteToLocalEnabled)
        assertEquals(listOf("233637DE"), options.routeDiscoveryReceiverApplicationIds)
        assertTrue(options.isSessionTransferEnabled)
        assertTrue(options.isResumeSessionAfterTransferEnabled)
        assertTrue(options.experimentOptions.appVisibilityDetectorFixed)
        assertEquals(2, options.featureVersions.persistentCastIconVersion)
        assertTrue(options.isRemoteToRemoteTransferEnabled)
        assertTrue(options.isMediaTransferRestrictedToSelfProviders)
        assertEquals(true, options.configuredSessionTransferEnabled)
    }

    @Test
    fun castOptionsOfOldSdk() {
        // play-services-cast-framework 19.0.0 does not have the fields from 11 on
        val options = readFields(CastOptions.CREATOR) {
            write(it, 2, "CC1AD845", false)
            writeStringList(it, 3, emptyList(), false)
            write(it, 9, 0.05)
            write(it, 10, false)
        }
        assertEquals("CC1AD845", options.receiverApplicationId)
        assertEquals(emptyList<String>(), options.supportedNamespaces)
        assertEquals(emptyList<String>(), options.routeDiscoveryReceiverApplicationIds)
        assertFalse(options.isSessionTransferEnabled)
        assertNull(options.castMediaOptions)
        assertNull(options.experimentOptions)
        assertNull(options.configuredSessionTransferEnabled)
        assertEquals(emptyList<String>(), readFields(CastOptions.CREATOR) {}.supportedNamespaces)
    }

    @Test
    fun notificationActionRoundTrip() {
        val action = NotificationAction("com.example.ACTION", 1234, "Description")
        assertEquals(listOf(2, 3, 4), fieldIds(action))
        val copy = parcelRoundTrip(action, NotificationAction.CREATOR)
        assertEquals("com.example.ACTION", copy.action)
        assertEquals(1234, copy.iconResId)
        assertEquals("Description", copy.contentDescription)
    }

    @Test
    fun imageHintsRoundTrip() {
        val hints = ImageHints(1, 256, 128)
        assertEquals(listOf(2, 3, 4), fieldIds(hints))
        val copy = parcelRoundTrip(hints, ImageHints.CREATOR)
        assertEquals(1, copy.type)
        assertEquals(256, copy.widthInPixels)
        assertEquals(128, copy.heightInPixels)
    }
}
