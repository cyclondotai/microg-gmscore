/*
 * Copyright (C) 2013-2017 microG Project Team
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.android.gms.cast;

import android.net.Network;
import android.net.Uri;
import android.os.Bundle;
import android.os.Parcel;
import android.text.TextUtils;

import com.google.android.gms.cast.internal.CastEurekaInfo;
import com.google.android.gms.common.images.WebImage;
import com.google.android.gms.common.internal.safeparcel.AbstractSafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelableCreatorAndWriter;

import org.microg.gms.common.Hide;
import org.microg.gms.common.PublicApi;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

@PublicApi
@SafeParcelable.Class
public class CastDevice extends AbstractSafeParcelable {
    private static final String EXTRA_CAST_DEVICE = "com.google.android.gms.cast.EXTRA_CAST_DEVICE";
    /**
     * Port of the HTTP server that has the icons of a device.
     */
    private static final int ICON_PORT = 8008;
    private static final String DEVICE_ID_PREFIX_BLE = "__cast_ble__";
    private static final String DEVICE_ID_PREFIX_BETTER_TOGETHER = "__cast_bettertogether__";

    /**
     * Video-output device capability.
     */
    public static final int CAPABILITY_VIDEO_OUT = 1;

    /**
     * Video-input device capability.
     */
    public static final int CAPABILITY_VIDEO_IN = 2;

    /**
     * Audio-output device capability.
     */
    public static final int CAPABILITY_AUDIO_OUT = 4;

    /**
     * Audio-input device capability.
     */
    public static final int CAPABILITY_AUDIO_IN = 8;

    /**
     * Multizone group device capability.
     */
    public static final int CAPABILITY_MULTIZONE_GROUP = 32;

    /**
     * Device capability of devices that can be member of a multizone group.
     */
    @Hide
    public static final int CAPABILITY_MULTIZONE_SUPPORTED = 4096;

    @Field(value = 1, defaultValue = "3")
    final int versionCode;

    @Field(2)
    final String deviceId;

    @Field(3)
    final String address;

    @Field(4)
    final String friendlyName;

    @Field(5)
    final String modelName;

    @Field(6)
    final String deviceVersion;

    @Field(7)
    final int servicePort;

    @Field(8)
    final List<WebImage> icons;

    @Field(9)
    final int capabilities;

    @Field(value = 10, defaultValue = "-1")
    final int status;

    @Field(11)
    final String serviceInstanceName;

    @Field(12)
    final String receiverMetricsId;

    @Field(13)
    final int rcnEnabledStatus;

    @Field(14)
    final String hotspotBssid;

    @Field(15)
    final byte[] ipLowestTwoBytes;

    @Field(16)
    final String cloudDeviceId;

    @Field(17)
    final boolean cloudOnlyDevice;

    @Field(18)
    final CastEurekaInfo castEurekaInfo;

    @Field(19)
    final Integer wakeupServicePort;

    @Field(20)
    final Boolean selfDevice;

    @Field(21)
    final Network network;

    @Constructor
    CastDevice(@Param(1) int versionCode, @Param(2) String deviceId, @Param(3) String address, @Param(4) String friendlyName, @Param(5) String modelName, @Param(6) String deviceVersion, @Param(7) int servicePort, @Param(8) List<WebImage> icons, @Param(9) int capabilities, @Param(10) int status, @Param(11) String serviceInstanceName, @Param(12) String receiverMetricsId, @Param(13) int rcnEnabledStatus, @Param(14) String hotspotBssid, @Param(15) byte[] ipLowestTwoBytes, @Param(16) String cloudDeviceId, @Param(17) boolean cloudOnlyDevice, @Param(18) CastEurekaInfo castEurekaInfo, @Param(19) Integer wakeupServicePort, @Param(20) Boolean selfDevice, @Param(21) Network network) {
        this.versionCode = versionCode;
        this.deviceId = orEmpty(deviceId);
        this.address = orEmpty(address);
        this.friendlyName = orEmpty(friendlyName);
        this.modelName = orEmpty(modelName);
        this.deviceVersion = orEmpty(deviceVersion);
        this.servicePort = servicePort;
        this.icons = icons == null ? new ArrayList<WebImage>() : icons;
        this.capabilities = capabilities;
        this.status = status;
        this.serviceInstanceName = orEmpty(serviceInstanceName);
        this.receiverMetricsId = receiverMetricsId;
        this.rcnEnabledStatus = rcnEnabledStatus;
        this.hotspotBssid = hotspotBssid;
        this.ipLowestTwoBytes = ipLowestTwoBytes;
        this.cloudDeviceId = cloudDeviceId;
        this.cloudOnlyDevice = cloudOnlyDevice;
        this.castEurekaInfo = castEurekaInfo;
        this.wakeupServicePort = wakeupServicePort;
        this.selfDevice = selfDevice;
        this.network = network;
    }

    @Hide
    public CastDevice(String id, String name, InetAddress host, int port, String deviceVersion, String friendlyName, String modelName, String iconPath, int status, int capabilities) {
        this(3, id, hostAddress(host), friendlyName, modelName, deviceVersion, port, icons(host, iconPath), capabilities, status, name, null, 0, null, null, null, false, null, null, null, null);
    }

    @Hide
    public CastDevice(String deviceId, String address, String friendlyName, String modelName, String deviceVersion, int servicePort, List<WebImage> icons, int capabilities, int status, String serviceInstanceName, String receiverMetricsId, int rcnEnabledStatus, String hotspotBssid, byte[] ipLowestTwoBytes, String cloudDeviceId, boolean cloudOnlyDevice, CastEurekaInfo castEurekaInfo, Integer wakeupServicePort, Boolean selfDevice, Network network) {
        this(3, deviceId, address, friendlyName, modelName, deviceVersion, servicePort, icons, capabilities, status, serviceInstanceName, receiverMetricsId, rcnEnabledStatus, hotspotBssid, ipLowestTwoBytes, cloudDeviceId, cloudOnlyDevice, castEurekaInfo, wakeupServicePort, selfDevice, network);
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String hostAddress(InetAddress host) {
        return host == null ? null : host.getHostAddress();
    }

    private static List<WebImage> icons(InetAddress host, String iconPath) {
        List<WebImage> icons = new ArrayList<WebImage>();
        Uri iconUrl = iconUrl(host, iconPath);
        if (iconUrl != null) icons.add(new WebImage(iconUrl));
        return icons;
    }

    /**
     * @param iconPath either an absolute URL or a path on the device
     */
    private static Uri iconUrl(InetAddress host, String iconPath) {
        if (TextUtils.isEmpty(iconPath)) return null;
        if (iconPath.startsWith("http://") || iconPath.startsWith("https://")) return Uri.parse(iconPath);
        if (host == null || !iconPath.startsWith("/")) return null;
        String address = host.getHostAddress();
        if (host instanceof Inet6Address) {
            // URLs can not have the scope of a link-local address
            int scope = address.indexOf('%');
            if (scope >= 0) address = address.substring(0, scope);
            address = "[" + address + "]";
        }
        return Uri.parse("http://" + address + ":" + ICON_PORT + iconPath);
    }

    public String getDeviceId() {
        return deviceId;
    }

    public String getDeviceVersion() {
        return deviceVersion;
    }

    public String getFriendlyName() {
        return friendlyName;
    }

    public static CastDevice getFromBundle(Bundle extras) {
        if (extras == null) {
            return null;
        }
        extras.setClassLoader(CastDevice.class.getClassLoader());
        return extras.getParcelable(EXTRA_CAST_DEVICE);
    }

    /**
     * Returns the icon that fits the preferred size best: the smallest one that is at least as large, or otherwise the
     * largest one that is smaller, or {@code null} if this device has no icons.
     */
    public WebImage getIcon(int preferredWidth, int preferredHeight) {
        if (icons.isEmpty()) return null;
        if (preferredWidth <= 0 || preferredHeight <= 0) return icons.get(0);
        WebImage larger = null;
        WebImage smaller = null;
        for (WebImage icon : icons) {
            int width = icon.getWidth();
            int height = icon.getHeight();
            if (width >= preferredWidth && height >= preferredHeight) {
                if (larger == null || (larger.getWidth() > width && larger.getHeight() > height)) larger = icon;
            } else if (width < preferredWidth && height < preferredHeight) {
                if (smaller == null || (smaller.getWidth() < width && smaller.getHeight() < height)) smaller = icon;
            }
        }
        if (larger != null) return larger;
        if (smaller != null) return smaller;
        return icons.get(0);
    }

    public List<WebImage> getIcons() {
        return Collections.unmodifiableList(icons);
    }

    public String getAddress() {
        return address;
    }

    public String getModelName() {
        return modelName;
    }

    public int getServicePort() {
        return servicePort;
    }

    @Hide
    public int getCapabilities() {
        return capabilities;
    }

    @Hide
    public int getStatus() {
        return status;
    }

    @Hide
    public String getServiceInstanceName() {
        return serviceInstanceName;
    }

    @Hide
    public String getReceiverMetricsId() {
        return receiverMetricsId;
    }

    @Hide
    public int getRcnEnabledStatus() {
        return rcnEnabledStatus;
    }

    @Hide
    public String getHotspotBssid() {
        return hotspotBssid;
    }

    @Hide
    public byte[] getIpLowestTwoBytes() {
        return ipLowestTwoBytes;
    }

    @Hide
    public String getCloudDeviceId() {
        return cloudDeviceId;
    }

    @Hide
    public boolean isCloudOnlyDevice() {
        return cloudOnlyDevice;
    }

    @Hide
    public CastEurekaInfo getCastEurekaInfo() {
        return castEurekaInfo;
    }

    @Hide
    public Integer getWakeupServicePort() {
        return wakeupServicePort;
    }

    @Hide
    public boolean isSelfDevice() {
        return Boolean.TRUE.equals(selfDevice);
    }

    @Hide
    public Network getNetwork() {
        return network;
    }

    public boolean hasCapabilities(int[] capabilities) {
        if (capabilities == null) return false;
        for (int capability : capabilities) {
            if (!this.hasCapability(capability)) {
                return false;
            }
        }
        return true;
    }

    public boolean hasCapability(int capability) {
        return (capability & capabilities) == capability;
    }

    public boolean hasIcons() {
        return !icons.isEmpty();
    }

    /**
     * Returns {@code true} if the device is on the local network, {@code false} if it can only be reached by other means.
     */
    public boolean isOnLocalNetwork() {
        return !cloudOnlyDevice && !deviceId.startsWith(DEVICE_ID_PREFIX_BETTER_TOGETHER);
    }

    public boolean isSameDevice(CastDevice castDevice) {
        if (castDevice == null) return false;
        if (hasStableDeviceId() && castDevice.hasStableDeviceId()) return deviceId.equals(castDevice.deviceId);
        return !TextUtils.isEmpty(hotspotBssid) && hotspotBssid.equals(castDevice.hotspotBssid);
    }

    private boolean hasStableDeviceId() {
        return !deviceId.isEmpty() && !deviceId.startsWith(DEVICE_ID_PREFIX_BLE);
    }

    public void putInBundle(Bundle bundle) {
        if (bundle == null) return;
        bundle.putParcelable(EXTRA_CAST_DEVICE, this);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof CastDevice)) return false;
        CastDevice other = (CastDevice) o;
        return deviceId.equals(other.deviceId)
                && address.equals(other.address)
                && friendlyName.equals(other.friendlyName)
                && modelName.equals(other.modelName)
                && deviceVersion.equals(other.deviceVersion)
                && servicePort == other.servicePort
                && sameImages(icons, other.icons)
                && capabilities == other.capabilities
                && status == other.status
                && serviceInstanceName.equals(other.serviceInstanceName)
                && TextUtils.equals(receiverMetricsId, other.receiverMetricsId)
                && rcnEnabledStatus == other.rcnEnabledStatus
                && TextUtils.equals(hotspotBssid, other.hotspotBssid)
                && Arrays.equals(ipLowestTwoBytes, other.ipLowestTwoBytes)
                && TextUtils.equals(cloudDeviceId, other.cloudDeviceId)
                && cloudOnlyDevice == other.cloudOnlyDevice
                && (castEurekaInfo == null ? other.castEurekaInfo == null : castEurekaInfo.equals(other.castEurekaInfo))
                && isSelfDevice() == other.isSelfDevice()
                && (network == null ? other.network == null : network.equals(other.network));
    }

    // WebImage does not implement equals
    private static boolean sameImages(List<WebImage> a, List<WebImage> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            WebImage x = a.get(i);
            WebImage y = b.get(i);
            if (x.getWidth() != y.getWidth() || x.getHeight() != y.getHeight() || !String.valueOf(x.getUrl()).equals(String.valueOf(y.getUrl()))) return false;
        }
        return true;
    }

    @Override
    public int hashCode() {
        return deviceId.hashCode();
    }

    @Override
    public String toString() {
        return "CastDevice{" +
                "deviceId=" + this.deviceId +
                ", address=" + address +
                ", friendlyName=" + friendlyName +
                ", modelName=" + modelName +
                ", deviceVersion=" + deviceVersion +
                ", servicePort=" + servicePort +
                ", icons=" + icons +
                ", capabilities=" + capabilities +
                ", status=" + status +
                "}";
    }

    @Override
    public void writeToParcel(Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<CastDevice> CREATOR = findCreator(CastDevice.class);
}
