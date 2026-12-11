/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.cast

import android.net.Uri
import android.os.Bundle
import com.google.android.gms.cast.*
import com.google.android.gms.cast.internal.CastEurekaInfo
import com.google.android.gms.common.images.WebImage
import com.google.android.gms.common.internal.safeparcel.SafeParcelWriter.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import java.net.InetAddress

/**
 * The parcelables of play-services-cast 19.0.0 to 23.0.0.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class CastParcelableTest {
    private val icon = WebImage(Uri.parse("http://192.0.2.1:8008/setup/icon.png"), 98, 55)
    private val eurekaInfo = CastEurekaInfo().apply {
        version = 9
        multizoneSupported = true
        manufacturer = "Google Inc."
        productName = "sabrina"
        interactiveCastSupported = true
    }

    private fun device(
        id: String? = "0123456789abcdef", icons: List<WebImage>? = listOf(icon), capabilities: Int = 4101, hotspotBssid: String? = null, cloudOnly: Boolean = false
    ) = CastDevice(
        id, "192.0.2.1", "Living Room", "Chromecast", "05", 8009, icons, capabilities, 0, "Chromecast-0123", "metrics", 1, hotspotBssid,
        byteArrayOf(2, 1), "cloud", cloudOnly, eurekaInfo, 8010, true, ShadowNetwork.newInstance(7)
    )

    @Test
    fun castDeviceRoundTrip() {
        val device = device(hotspotBssid = "00:11:22:33:44:55", cloudOnly = true)
        assertEquals((2..21).toList(), fieldIds(device))
        val copy = parcelRoundTrip(device, CastDevice.CREATOR)
        assertEquals(device, copy)
        assertEquals(device.hashCode(), copy.hashCode())
        assertEquals("http://192.0.2.1:8008/setup/icon.png", copy.icons.single().url.toString())
        assertEquals(eurekaInfo, copy.castEurekaInfo)
        assertEquals(8010, copy.wakeupServicePort)
        assertEquals(device.network, copy.network)
    }

    @Test
    fun castDeviceFromSdk() {
        val device = readFields(CastDevice.CREATOR) {
            write(it, 2, "id", false)
            write(it, 3, "192.0.2.1", false)
            write(it, 4, "Living Room", false)
            write(it, 5, "Chromecast", false)
            write(it, 6, "05", false)
            write(it, 7, 8009)
            write(it, 8, listOf(icon), 0, false)
            write(it, 9, 5)
            write(it, 10, 1)
            write(it, 11, "Chromecast-0123", false)
            write(it, 12, "metrics", false)
            write(it, 13, 2)
            write(it, 14, "00:11:22:33:44:55", false)
            write(it, 15, byteArrayOf(2, 1), false)
            write(it, 16, "cloud", false)
            write(it, 17, true)
            write(it, 18, eurekaInfo, 0, false)
            write(it, 19, 8010)
            write(it, 20, true)
            write(it, 21, ShadowNetwork.newInstance(7), 0, false)
            write(it, 99, "from a newer SDK", false)
        }
        assertEquals("id", device.deviceId)
        assertEquals("192.0.2.1", device.address)
        assertEquals("Living Room", device.friendlyName)
        assertEquals("Chromecast", device.modelName)
        assertEquals("05", device.deviceVersion)
        assertEquals(8009, device.servicePort)
        assertEquals(98, device.icons.single().width)
        assertEquals(5, device.capabilities)
        assertEquals(1, device.status)
        assertEquals("Chromecast-0123", device.serviceInstanceName)
        assertEquals("metrics", device.receiverMetricsId)
        assertEquals(2, device.rcnEnabledStatus)
        assertEquals("00:11:22:33:44:55", device.hotspotBssid)
        assertArrayEquals(byteArrayOf(2, 1), device.ipLowestTwoBytes)
        assertEquals("cloud", device.cloudDeviceId)
        assertTrue(device.isCloudOnlyDevice)
        assertEquals(eurekaInfo, device.castEurekaInfo)
        assertEquals(8010, device.wakeupServicePort)
        assertTrue(device.isSelfDevice)
        assertEquals(ShadowNetwork.newInstance(7), device.network)
    }

    @Test
    fun castDeviceWithoutFields() {
        val device = readFields(CastDevice.CREATOR) {}
        assertEquals("", device.deviceId)
        assertEquals(-1, device.status)
        assertFalse(device.hasIcons())
        assertNull(device.getIcon(100, 100))
        assertTrue(device.isOnLocalNetwork)
        assertFalse(device.isSelfDevice)
        assertEquals(device, readFields(CastDevice.CREATOR) {})
        assertFalse(device.isSameDevice(null))
        assertFalse(device.hasCapabilities(null))
        device.toString()
    }

    @Test
    fun castDeviceFromBundle() {
        val device = device()
        val bundle = Bundle().also { device.putInBundle(it) }
        assertEquals(device, CastDevice.getFromBundle(withParcel { bundle.writeToParcel(it, 0); it.setDataPosition(0); Bundle.CREATOR.createFromParcel(it) }))
    }

    @Test
    fun castDeviceIsOnLocalNetwork() {
        assertTrue(device().isOnLocalNetwork)
        assertFalse(device(cloudOnly = true).isOnLocalNetwork)
        assertFalse(device(id = "__cast_bettertogether__abc").isOnLocalNetwork)
        assertTrue(device(id = null).isOnLocalNetwork)
    }

    @Test
    fun castDeviceIsSameDevice() {
        assertTrue(device(id = "a", hotspotBssid = "x").isSameDevice(device(id = "a", hotspotBssid = "y")))
        assertFalse(device(id = "a", hotspotBssid = "x").isSameDevice(device(id = "b", hotspotBssid = "x")))
        // Devices found with BLE do not have the same id every time
        assertTrue(device(id = "__cast_ble__1", hotspotBssid = "x").isSameDevice(device(id = "b", hotspotBssid = "x")))
        assertFalse(device(id = "__cast_ble__1").isSameDevice(device(id = "__cast_ble__1")))
    }

    @Test
    fun castDeviceCapabilities() {
        assertEquals(32, CastDevice.CAPABILITY_MULTIZONE_GROUP)
        assertEquals(4096, CastDevice.CAPABILITY_MULTIZONE_SUPPORTED)
        val device = device(capabilities = CastDevice.CAPABILITY_MULTIZONE_SUPPORTED or CastDevice.CAPABILITY_AUDIO_OUT)
        assertTrue(device.hasCapability(CastDevice.CAPABILITY_AUDIO_OUT))
        assertFalse(device.hasCapability(CastDevice.CAPABILITY_VIDEO_OUT))
        assertTrue(device.hasCapabilities(intArrayOf(CastDevice.CAPABILITY_MULTIZONE_SUPPORTED, CastDevice.CAPABILITY_AUDIO_OUT)))
        assertFalse(device.hasCapabilities(intArrayOf(CastDevice.CAPABILITY_MULTIZONE_GROUP, CastDevice.CAPABILITY_AUDIO_OUT)))
    }

    @Test
    fun castDeviceIcon() {
        fun image(size: Int) = WebImage(icon.url, size, size)
        val icons = listOf(image(48), image(96), image(192), image(384))
        val device = device(icons = icons)
        assertSame(icons[2], device.getIcon(100, 100))
        assertSame(icons[1], device.getIcon(96, 96))
        assertSame(icons[3], device.getIcon(500, 500))
        assertSame(icons[0], device.getIcon(0, 100))
        assertNull(device(icons = emptyList()).getIcon(100, 100))
        assertNull(device(icons = null).getIcon(100, 100))
    }

    @Test
    fun castDeviceIconUrl() {
        fun iconUrl(host: String, path: String?) =
            CastDevice("id", "name", InetAddress.getByName(host), 8009, "05", "Living Room", "Chromecast", path, 0, 5).icons.firstOrNull()?.url?.toString()
        assertEquals("http://192.0.2.1:8008/setup/icon.png", iconUrl("192.0.2.1", "/setup/icon.png"))
        assertEquals("http://[2001:db8:0:0:0:0:0:1]:8008/setup/icon.png", iconUrl("2001:db8::1", "/setup/icon.png"))
        assertEquals("http://[fe80:0:0:0:0:0:0:1]:8008/setup/icon.png", iconUrl("fe80::1%2", "/setup/icon.png"))
        assertEquals("https://example.com/icon.png", iconUrl("192.0.2.1", "https://example.com/icon.png"))
        assertNull(iconUrl("192.0.2.1", ""))
        assertNull(iconUrl("192.0.2.1", null))
    }

    @Test
    fun castDeviceStatusRoundTrip() {
        val status = CastDeviceStatus(0.5, true, 1, metadata(), 0, EqualizerSettings(EqualizerBandSettings(150f, 0.7f, -3f), EqualizerBandSettings(4500f, 0.7f, 2f)), 0.02)
        assertEquals((2..8).toList(), fieldIds(status))
        assertEquals(status, parcelRoundTrip(status, CastDeviceStatus.CREATOR))
    }

    @Test
    fun castDeviceStatusFromSdk() {
        val status = readFields(CastDeviceStatus.CREATOR) {
            write(it, 2, 0.5)
            write(it, 3, true)
            write(it, 4, 1)
            write(it, 5, metadata(), 0, false)
            write(it, 6, 0)
            write(it, 7, EqualizerSettings(EqualizerBandSettings(150f, 0.7f, -3f), null), 0, false)
            write(it, 8, 0.02)
        }
        assertEquals(0.5, status.volume, 0.0)
        assertTrue(status.isMute)
        assertEquals(1, status.activeInputState)
        assertEquals(metadata(), status.applicationMetadata)
        assertEquals(0, status.standbyState)
        assertEquals(-3f, status.equalizerSettings.lowShelf.gainDb)
        assertNull(status.equalizerSettings.highShelf)
        assertEquals(0.02, status.stepInterval, 0.0)
    }

    @Test
    fun castDeviceStatusDefaults() {
        val status = CastDeviceStatus()
        assertTrue(status.volume.isNaN())
        assertFalse(status.isMute)
        assertEquals(Cast.ACTIVE_INPUT_STATE_UNKNOWN, status.activeInputState)
        assertNull(status.applicationMetadata)
        assertEquals(Cast.STANDBY_STATE_UNKNOWN, status.standbyState)
        assertNull(status.equalizerSettings)
        assertTrue(status.stepInterval.isNaN())
        assertEquals(status, parcelRoundTrip(status, CastDeviceStatus.CREATOR))
    }

    private fun metadata() = ApplicationMetadata().apply {
        applicationId = "CC1AD845"
        name = "Default Media Receiver"
        namespaces = listOf("urn:x-cast:com.google.cast.media", "urn:x-cast:com.google.cast.broadcast")
        senderAppIdentifier = "com.example.app"
        senderAppLaunchUri = Uri.parse("https://example.com/launch")
        iconUrl = "https://example.com/icon.png"
        applicationType = "WEB"
        senderConnected = true
        launchedFromCloud = false
        receiverVersion = 3
    }

    @Test
    fun applicationMetadataRoundTrip() {
        val metadata = metadata().apply { images = listOf(icon) }
        assertEquals((2..12).toList(), fieldIds(metadata))
        val copy = parcelRoundTrip(metadata, ApplicationMetadata.CREATOR)
        assertEquals(metadata, copy)
        assertEquals(icon.url, copy.images.single().url)
        assertEquals(true, copy.senderConnected)
        assertEquals(false, copy.launchedFromCloud)
    }

    @Test
    fun applicationMetadataFromSdk() {
        val metadata = readFields(ApplicationMetadata.CREATOR) {
            write(it, 2, "CC1AD845", false)
            write(it, 3, "Default Media Receiver", false)
            writeStringList(it, 5, listOf("urn:x-cast:com.google.cast.media"), false)
            write(it, 6, "com.example.app", false)
            write(it, 7, Uri.parse("https://example.com/launch"), 0, false)
            write(it, 8, "https://example.com/icon.png", false)
            write(it, 9, "WEB", false)
            write(it, 10, true)
            write(it, 11, false)
            write(it, 12, 3)
        }
        assertEquals("CC1AD845", metadata.applicationId)
        assertEquals("Default Media Receiver", metadata.name)
        assertNull(metadata.images)
        assertEquals(listOf("urn:x-cast:com.google.cast.media"), metadata.supportedNamespaces)
        assertTrue(metadata.isNamespaceSupported("urn:x-cast:com.google.cast.media"))
        assertFalse(metadata.areNamespacesSupported(listOf("urn:x-cast:com.google.cast.media", "urn:x-cast:other")))
        assertEquals("com.example.app", metadata.senderAppIdentifier)
        assertEquals(Uri.parse("https://example.com/launch"), metadata.senderAppLaunchUri)
        assertEquals("https://example.com/icon.png", metadata.iconUrl)
        assertEquals("WEB", metadata.applicationType)
        assertEquals(true, metadata.senderConnected)
        assertEquals(false, metadata.launchedFromCloud)
        assertEquals(3, metadata.receiverVersion)
    }

    @Test
    fun applicationMetadataWithoutFields() {
        val metadata = ApplicationMetadata()
        assertEquals(1, metadata.receiverVersion)
        // The Cast SDK fails to read metadata without a list of namespaces
        assertEquals(listOf(5, 12), fieldIds(metadata))
        assertFalse(metadata.isNamespaceSupported("urn:x-cast:com.google.cast.media"))
        metadata.toString()
    }

    @Test
    fun applicationStatusRoundTrip() {
        val status = ApplicationStatus("Ready To Cast")
        assertEquals(listOf(2), fieldIds(status))
        assertEquals("Ready To Cast", parcelRoundTrip(status, ApplicationStatus.CREATOR).applicationStatus)
    }

    @Test
    fun joinOptionsRoundTrip() {
        assertEquals(listOf(2), fieldIds(JoinOptions()))
        assertEquals(0, parcelRoundTrip(JoinOptions(), JoinOptions.CREATOR).connectionType)
        assertEquals(2, parcelRoundTrip(JoinOptions(2), JoinOptions.CREATOR).connectionType)
    }

    @Test
    fun launchOptionsRoundTrip() {
        val options = LaunchOptions.Builder()
            .setRelaunchIfRunning(true)
            .setLocale(java.util.Locale.GERMANY)
            .setAndroidReceiverCompatible(true)
            .setCredentialsData(CredentialsData.Builder().setCredentials("token").build())
            .build()
        assertEquals((2..5).toList(), fieldIds(options))
        val copy = parcelRoundTrip(options, LaunchOptions.CREATOR)
        assertEquals(options, copy)
        assertTrue(copy.relaunchIfRunning)
        assertEquals("de-DE", copy.language)
        assertTrue(copy.androidReceiverCompatible)
        assertEquals("token", copy.credentialsData.credentials)
        assertEquals("android", copy.credentialsData.credentialsType)
    }

    @Test
    fun launchOptionsFromSdk() {
        val options = readFields(LaunchOptions.CREATOR) {
            write(it, 2, true)
            write(it, 3, "de-DE", false)
            write(it, 4, true)
        }
        assertTrue(options.relaunchIfRunning)
        assertEquals("de-DE", options.language)
        assertTrue(options.androidReceiverCompatible)
        assertNull(options.credentialsData)
    }

    @Test
    fun mediaMetadataRoundTrip() {
        val metadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply {
            addImage(icon)
            putString("com.google.android.gms.cast.metadata.TITLE", "Title")
        }
        assertEquals((2..4).toList(), fieldIds(metadata))
        val copy = parcelRoundTrip(metadata, MediaMetadata.CREATOR)
        assertEquals(MediaMetadata.MEDIA_TYPE_MOVIE, copy.mediaType)
        assertEquals("Title", copy.getString("com.google.android.gms.cast.metadata.TITLE"))
        assertEquals(icon.url, copy.images.single().url)
    }

    @Test
    fun categoryForCast() {
        // The Cast SDK uses the category as the key for its session providers, so this has to be what the Cast SDK returns
        assertEquals("com.google.android.gms.cast.CATEGORY_CAST/CC1AD845///ALLOW_IPV6", CastMediaControlIntent.categoryForCast("CC1AD845"))
        assertEquals("com.google.android.gms.cast.CATEGORY_CAST/CC1AD845///ALLOW_IPV6", CastMediaControlIntent.categoryForCast("cc1ad845"))
        assertEquals(
            "com.google.android.gms.cast.CATEGORY_CAST/CC1AD845/urn:x-cast:a.b,urn:x-cast:c//ALLOW_IPV6",
            CastMediaControlIntent.categoryForCast("CC1AD845", listOf("urn:x-cast:a.b", "urn:x-cast:c"))
        )
        assertEquals("com.google.android.gms.cast.CATEGORY_CAST//urn:x-cast:a%002fb//ALLOW_IPV6", CastMediaControlIntent.categoryForCast(listOf("urn:x-cast:a/b")))
        assertTrue(CastMediaControlIntent.isCategoryForCast(CastMediaControlIntent.categoryForCast("CC1AD845")))
        assertTrue(CastMediaControlIntent.isCategoryForCast(CastMediaControlIntent.categoryForCast(listOf("urn:x-cast:a"))))
        for (invalid in listOf<() -> String>(
            { CastMediaControlIntent.categoryForCast("not hex") },
            { CastMediaControlIntent.categoryForCast("") },
            { CastMediaControlIntent.categoryForCast("CC1AD845", emptyList()) },
            { CastMediaControlIntent.categoryForCast(listOf("urn:x-cast:")) },
            { CastMediaControlIntent.categoryForCast(listOf("media")) },
        )) assertThrows(IllegalArgumentException::class.java) { invalid() }
    }

    @Test
    fun categoryForRemotePlayback() {
        assertEquals("com.google.android.gms.cast.CATEGORY_CAST_REMOTE_PLAYBACK////ALLOW_IPV6", CastMediaControlIntent.categoryForRemotePlayback())
        assertEquals("com.google.android.gms.cast.CATEGORY_CAST_REMOTE_PLAYBACK/CC1AD845///ALLOW_IPV6", CastMediaControlIntent.categoryForRemotePlayback("CC1AD845"))
        assertFalse(CastMediaControlIntent.isCategoryForCast(CastMediaControlIntent.categoryForRemotePlayback("CC1AD845")))
    }
}
