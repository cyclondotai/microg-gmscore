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

package org.microg.gms.cast;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.IntentFilter;
import android.net.Uri;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Bundle;
import android.os.AsyncTask;
import android.os.Handler;
import android.text.TextUtils;
import android.util.Log;

import androidx.mediarouter.media.MediaControlIntent;
import androidx.mediarouter.media.MediaRouteDescriptor;
import androidx.mediarouter.media.MediaRouteDiscoveryRequest;
import androidx.mediarouter.media.MediaRouteProvider;
import androidx.mediarouter.media.MediaRouteProviderDescriptor;
import androidx.mediarouter.media.MediaRouteSelector;
import androidx.mediarouter.media.MediaRouter;

import com.google.android.gms.common.images.WebImage;
import com.google.android.gms.cast.CastDevice;
import com.google.android.gms.cast.CastMediaControlIntent;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Inet4Address;
import java.net.UnknownHostException;
import java.io.IOException;
import java.lang.Thread;
import java.lang.Runnable;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.HashMap;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Publishes Cast devices found over DNS-SD as media routes.
 * <p>
 * Threading: {@link NsdManager} delivers {@link NsdManager.DiscoveryListener} and
 * {@link NsdManager.ResolveListener} callbacks on its own background thread, while
 * {@link MediaRouteProvider} callbacks and {@link #setDescriptor} run on the main thread.
 * All mutable state below is confined to the main thread: the NSD callbacks only parse their
 * arguments into immutable values and hand them to {@link #mainHandler}. Never read or write
 * these fields from an NSD callback directly.
 */
public class CastMediaRouteProvider extends MediaRouteProvider {
    private static final String TAG = CastMediaRouteProvider.class.getSimpleName();

    static final String SERVICE_TYPE = "_googlecast._tcp.";

    /** Posts NSD results onto the main thread, which owns all fields below. */
    private final Handler mainHandler;

    // Main thread only.
    private final Map<String, CastDevice> castDevices = new HashMap<String, CastDevice>();
    // Main thread only. Service name -> cast device id, so a lost service can drop its device.
    private final Map<String, String> serviceCastIds = new HashMap<String, String>();
    // Main thread only. Cast categories of the current discovery request, without duplicates.
    private final Set<String> customCategories = new LinkedHashSet<String>();
    // Main thread only. Service names found in the current discovery session and not yet lost.
    private final Set<String> activeServices = new HashSet<String>();
    // Incremented on the main thread when a discovery session starts or ends; read from NSD callbacks
    // to tie resolves to the session that requested them.
    private final AtomicInteger discoverySession = new AtomicInteger(0);

    private NsdManager mNsdManager;
    private NsdManager.DiscoveryListener mDiscoveryListener;

    private enum State {
        NOT_DISCOVERING,
        DISCOVERY_REQUESTED,
        DISCOVERING,
        DISCOVERY_STOP_REQUESTED,
    }
    // Main thread only.
    private State state = State.NOT_DISCOVERING;
    // Main thread only. Whether the current discovery request asks for an active scan.
    private boolean discoveryWanted = false;

    private static final ArrayList<IntentFilter> BASE_CONTROL_FILTERS = new ArrayList<IntentFilter>();
    static {
        IntentFilter filter;

        filter = new IntentFilter();
        filter.addCategory(CastMediaControlIntent.CATEGORY_CAST);
        BASE_CONTROL_FILTERS.add(filter);

        filter = new IntentFilter();
        filter.addCategory(MediaControlIntent.CATEGORY_REMOTE_PLAYBACK);
        filter.addAction(MediaControlIntent.ACTION_PLAY);
        filter.addDataScheme("http");
        filter.addDataScheme("https");
        String[] types = {
            "image/jpeg",
            "image/pjpeg",
            "image/jpg",
            "image/webp",
            "image/png",
            "image/gif",
            "image/bmp",
            "image/vnd.microsoft.icon",
            "image/x-icon",
            "image/x-xbitmap",
            "audio/wav",
            "audio/x-wav",
            "audio/mp3",
            "audio/x-mp3",
            "audio/x-m4a",
            "audio/mpeg",
            "audio/webm",
            "audio/ogg",
            "audio/x-matroska",
            "video/mp4",
            "video/x-m4v",
            "video/mp2t",
            "video/webm",
            "video/ogg",
            "video/x-matroska",
            "application/x-mpegurl",
            "application/vnd.apple.mpegurl",
            "application/dash+xml",
            "application/vnd.ms-sstr+xml",
        };
        for (String type : types) {
            try {
                filter.addDataType(type);
            } catch (IntentFilter.MalformedMimeTypeException ex) {
                Log.e(TAG, "Error adding filter type " + type);
            }
        }
        BASE_CONTROL_FILTERS.add(filter);

        filter = new IntentFilter();
        filter.addCategory(MediaControlIntent.CATEGORY_REMOTE_PLAYBACK);
        filter.addAction(MediaControlIntent.ACTION_PAUSE);
        BASE_CONTROL_FILTERS.add(filter);

        filter = new IntentFilter();
        filter.addCategory(MediaControlIntent.CATEGORY_REMOTE_PLAYBACK);
        filter.addAction(MediaControlIntent.ACTION_RESUME);
        BASE_CONTROL_FILTERS.add(filter);

        filter = new IntentFilter();
        filter.addCategory(MediaControlIntent.CATEGORY_REMOTE_PLAYBACK);
        filter.addAction(MediaControlIntent.ACTION_STOP);
        BASE_CONTROL_FILTERS.add(filter);

        filter = new IntentFilter();
        filter.addCategory(MediaControlIntent.CATEGORY_REMOTE_PLAYBACK);
        filter.addAction(MediaControlIntent.ACTION_SEEK);
        BASE_CONTROL_FILTERS.add(filter);

        filter = new IntentFilter();
        filter.addCategory(MediaControlIntent.CATEGORY_REMOTE_PLAYBACK);
        filter.addAction(MediaControlIntent.ACTION_GET_STATUS);
        BASE_CONTROL_FILTERS.add(filter);

        filter = new IntentFilter();
        filter.addCategory(MediaControlIntent.CATEGORY_REMOTE_PLAYBACK);
        filter.addAction(MediaControlIntent.ACTION_START_SESSION);
        BASE_CONTROL_FILTERS.add(filter);

        filter = new IntentFilter();
        filter.addCategory(MediaControlIntent.CATEGORY_REMOTE_PLAYBACK);
        filter.addAction(MediaControlIntent.ACTION_GET_SESSION_STATUS);
        BASE_CONTROL_FILTERS.add(filter);

        filter = new IntentFilter();
        filter.addCategory(MediaControlIntent.CATEGORY_REMOTE_PLAYBACK);
        filter.addAction(MediaControlIntent.ACTION_END_SESSION);
        BASE_CONTROL_FILTERS.add(filter);

        filter = new IntentFilter();
        filter.addCategory(CastMediaControlIntent.CATEGORY_CAST_REMOTE_PLAYBACK);
        filter.addAction(CastMediaControlIntent.ACTION_SYNC_STATUS);
        BASE_CONTROL_FILTERS.add(filter);

        filter = new IntentFilter();
        filter.addCategory(CastMediaControlIntent.CATEGORY_CAST_REMOTE_PLAYBACK);
        filter.addAction(CastMediaControlIntent.ACTION_SYNC_STATUS);
        BASE_CONTROL_FILTERS.add(filter);
    }

    @SuppressLint("NewApi")
    public CastMediaRouteProvider(Context context) {
        super(context);
        mainHandler = new Handler(context.getMainLooper());

        if (android.os.Build.VERSION.SDK_INT < 16) {
            Log.i(TAG, "Cast discovery disabled. Android SDK version 16 or higher required.");
            return;
        }

        mNsdManager = (NsdManager)context.getApplicationContext().getSystemService(Context.NSD_SERVICE);

        // NsdManager thread: every callback below only posts to mainHandler.
        mDiscoveryListener = new NsdManager.DiscoveryListener() {

            @Override
            public void onDiscoveryStarted(String regType) {
                mainHandler.post(() -> onNsdDiscoveryStarted());
            }

            @Override
            public void onServiceFound(NsdServiceInfo service) {
                final int session = discoverySession.get();
                final String name = service.getServiceName();
                mainHandler.post(() -> onServiceFoundOnMain(session, name));
                mNsdManager.resolveService(service, new NsdManager.ResolveListener() {
                    @Override
                    public void onResolveFailed(NsdServiceInfo serviceInfo, int errorCode) {
                        if (errorCode == NsdManager.FAILURE_ALREADY_ACTIVE) {
                            return;
                        }
                        Log.e(TAG, "DiscoveryListener Resolve failed. Error code " + errorCode);
                    }

                    @Override
                    public void onServiceResolved(NsdServiceInfo serviceInfo) {
                        handleServiceResolved(session, serviceInfo);
                    }
                });
            }

            @Override
            public void onServiceLost(NsdServiceInfo serviceInfo) {
                final String name = serviceInfo.getServiceName();
                mainHandler.post(() -> onChromeCastLost(name));
            }

            @Override
            public void onDiscoveryStopped(String serviceType) {
                mainHandler.post(() -> onNsdDiscoveryStopped());
            }

            @Override
            public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                Log.w(TAG, "Cast discovery failed to start. Error code " + errorCode);
                mainHandler.post(() -> {
                    discoverySession.incrementAndGet();
                    activeServices.clear();
                    state = State.NOT_DISCOVERING;
                });
            }

            @Override
            public void onStopDiscoveryFailed(String serviceType, int errorCode) {
                Log.w(TAG, "Cast discovery failed to stop. Error code " + errorCode);
                // NsdManager unregisters the listener before reporting onStopDiscoveryFailed, so
                // treat discovery as stopped and reconcile with discoveryWanted.
                mainHandler.post(() -> onNsdDiscoveryStopped());
            }
        };
    }

    // NsdManager thread: parse the record here and hand only the finished device to the main thread.
    private void handleServiceResolved(int session, NsdServiceInfo serviceInfo) {
        final String name = serviceInfo.getServiceName();
        final CastDevice castDevice;
        try {
            castDevice = parseCastDevice(serviceInfo);
        } catch (RuntimeException ex) {
            // Anything thrown out of an NsdManager callback takes down the whole process.
            Log.e(TAG, "Error getting cast details from DNS-SD response", ex);
            return;
        }
        if (castDevice != null) {
            mainHandler.post(() -> onChromeCastDiscovered(session, name, castDevice));
        }
    }

    /**
     * Builds the device a resolved DNS-SD record describes, or returns null when the record has no
     * id or no address. Optional TXT records that are missing or malformed fall back to defaults
     * instead of dropping the device.
     */
    static CastDevice parseCastDevice(NsdServiceInfo serviceInfo) {
        String name = serviceInfo.getServiceName();
        Map<String, byte[]> attributes = serviceInfo.getAttributes();
        if (attributes == null) {
            Log.e(TAG, "Error getting service attributes from DNS-SD response");
            return null;
        }
        String id = txtRecord(attributes, "id");
        if (TextUtils.isEmpty(id)) {
            Log.w(TAG, "Ignoring cast service " + name + " without an id record");
            return null;
        }
        InetAddress host = serviceInfo.getHost();
        if (host == null) {
            Log.w(TAG, "Ignoring cast service " + name + " without a host address");
            return null;
        }
        String friendlyName = txtRecord(attributes, "fn");
        if (TextUtils.isEmpty(friendlyName)) {
            friendlyName = name;
        }
        String deviceVersion = orEmpty(txtRecord(attributes, "ve"));
        String modelName = orEmpty(txtRecord(attributes, "md"));
        String iconPath = orEmpty(txtRecord(attributes, "ic"));
        int status = parseStatus(txtRecord(attributes, "st"));

        // TODO: Capabilities
        int capabilities = CastDevice.CAPABILITY_VIDEO_OUT | CastDevice.CAPABILITY_AUDIO_OUT;
        return new CastDevice(id, name, host, serviceInfo.getPort(), deviceVersion, friendlyName, modelName, iconPath, status, capabilities);
    }

    /** The "st" record is a decimal status; a missing or malformed one counts as 0 (idle). */
    static int parseStatus(String value) {
        if (value == null) {
            return 0;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException ex) {
            Log.w(TAG, "Ignoring malformed cast status record \"" + value + "\"");
            return 0;
        }
    }

    private static String txtRecord(Map<String, byte[]> attributes, String key) {
        // A key without "=" has a null value.
        byte[] value = attributes.get(key);
        return value == null ? null : new String(value, StandardCharsets.UTF_8);
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }

    // Main thread.
    private void onServiceFoundOnMain(int session, String name) {
        if (session == this.discoverySession.get() && name != null) {
            this.activeServices.add(name);
        }
    }

    // Main thread.
    private void onChromeCastDiscovered(int session, String name, CastDevice castDevice) {
        if (session != this.discoverySession.get() || !this.activeServices.contains(name)) {
            return;
        }
        String id = castDevice.getDeviceId();
        if (!this.castDevices.containsKey(id)) {
            this.castDevices.put(id, castDevice);
            this.serviceCastIds.put(name, id);
        }

        publishRoutes();
    }

    // Main thread.
    private void onChromeCastLost(String name) {
        this.activeServices.remove(name);
        String id = this.serviceCastIds.remove(name);
        if (id != null) {
            this.castDevices.remove(id);
        }

        publishRoutes();
    }

    // Main thread.
    private void onNsdDiscoveryStarted() {
        this.state = State.DISCOVERING;
        // The request may have been withdrawn while discovery was starting.
        updateDiscovery();
    }

    // Main thread.
    private void onNsdDiscoveryStopped() {
        this.discoverySession.incrementAndGet();
        this.activeServices.clear();
        this.state = State.NOT_DISCOVERING;
        // The request may have come back while discovery was stopping.
        updateDiscovery();
    }

    @SuppressLint("NewApi")
    @Override
    public void onDiscoveryRequestChanged(MediaRouteDiscoveryRequest request) {
        if (android.os.Build.VERSION.SDK_INT < 16) {
            return;
        }

        this.discoveryWanted = request != null && request.isValid() && request.isActiveScan();
        if (this.discoveryWanted && updateCustomCategories(request.getSelector()) && !this.castDevices.isEmpty()) {
            publishRoutes();
        }
        updateDiscovery();
    }

    // Main thread. Replaces the cast categories with the request's; returns whether they changed.
    private boolean updateCustomCategories(MediaRouteSelector selector) {
        Set<String> categories = new LinkedHashSet<String>();
        if (selector != null) {
            for (String category : selector.getControlCategories()) {
                if (CastMediaControlIntent.isCategoryForCast(category)) {
                    categories.add(category);
                }
            }
        }
        if (categories.equals(this.customCategories)) {
            return false;
        }
        this.customCategories.clear();
        this.customCategories.addAll(categories);
        return true;
    }

    // Main thread. Takes one step towards discoveryWanted; the listener's callbacks take the next.
    private void updateDiscovery() {
        if (mNsdManager == null || mDiscoveryListener == null) {
            return;
        }
        // Set the state before calling NsdManager: its callbacks are posted back to this thread,
        // so they always run after this method.
        if (this.discoveryWanted && this.state == State.NOT_DISCOVERING) {
            this.discoverySession.incrementAndGet();
            this.activeServices.clear();
            this.state = State.DISCOVERY_REQUESTED;
            mNsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, mDiscoveryListener);
        } else if (!this.discoveryWanted && this.state == State.DISCOVERING) {
            this.state = State.DISCOVERY_STOP_REQUESTED;
            mNsdManager.stopServiceDiscovery(mDiscoveryListener);
        }
    }

    @Override
    public RouteController onCreateRouteController(String routeId) {
        CastDevice castDevice = this.castDevices.get(routeId);
        if (castDevice == null) {
            return null;
        }
        return new CastMediaRouteController(this, routeId, castDevice.getAddress());
    }

    // Main thread.
    private void publishRoutes() {
        // Include any app-specific control filters that have been requested.
        // TODO: Do we need to check with the device?
        ArrayList<IntentFilter> controlFilters = new ArrayList<IntentFilter>(BASE_CONTROL_FILTERS);
        for (String category : this.customCategories) {
            IntentFilter filter = new IntentFilter();
            filter.addCategory(category);
            controlFilters.add(filter);
        }

        MediaRouteProviderDescriptor.Builder builder = new MediaRouteProviderDescriptor.Builder();
        for (CastDevice castDevice : this.castDevices.values()) {
            Bundle extras = new Bundle();
            castDevice.putInBundle(extras);
            MediaRouteDescriptor route = new MediaRouteDescriptor.Builder(
                castDevice.getDeviceId(),
                castDevice.getFriendlyName())
                .setDescription(castDevice.getModelName())
                .addControlFilters(controlFilters)
                .setDeviceType(MediaRouter.RouteInfo.DEVICE_TYPE_TV)
                .setPlaybackType(MediaRouter.RouteInfo.PLAYBACK_TYPE_REMOTE)
                .setVolumeHandling(MediaRouter.RouteInfo.PLAYBACK_VOLUME_FIXED)
                .setVolumeMax(20)
                .setVolume(0)
                .setEnabled(true)
                .setExtras(extras)
                .setConnectionState(MediaRouter.RouteInfo.CONNECTION_STATE_DISCONNECTED)
                .build();
            builder.addRoute(route);
        }
        this.setDescriptor(builder.build());
    }
}
