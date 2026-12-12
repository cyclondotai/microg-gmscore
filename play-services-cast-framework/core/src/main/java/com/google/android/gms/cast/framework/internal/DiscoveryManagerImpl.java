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

package com.google.android.gms.cast.framework.internal;

import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.RemoteException;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.mediarouter.media.MediaRouteSelector;
import androidx.mediarouter.media.MediaRouter;

import com.google.android.gms.cast.framework.IDiscoveryManager;
import com.google.android.gms.cast.framework.IDiscoveryManagerListener;
import com.google.android.gms.dynamic.IObjectWrapper;
import com.google.android.gms.dynamic.ObjectWrapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Has the {@code MediaRouter} of the client discover the routes that a session can be started on.
 * <p>
 * That {@code MediaRouter} is accessible through {@link IMediaRouter} only. The module can not use its own one, as it would
 * be created with the resources of the client.
 */
public class DiscoveryManagerImpl extends IDiscoveryManager.Stub {
    private static final String TAG = DiscoveryManagerImpl.class.getSimpleName();
    static final long AVAILABILITY_POLL_INTERVAL_MS = 1000L;

    private final CastContextImpl castContext;
    private final IMediaRouter router;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ListenerRegistry<IDiscoveryManagerListener> listeners = new ListenerRegistry<>(IDiscoveryManagerListener::getWrappedThis);
    private final IMediaRouterCallback availabilityCallback = new AvailabilityCallback();
    private final Runnable availabilityPoll = new Runnable() {
        @Override
        public void run() {
            if (!discovering) return;
            updateDevicesAvailable();
            castContext.getSessionManagerImpl().checkPendingRoute();
            if (discovering) {
                mainHandler.postDelayed(this, AVAILABILITY_POLL_INTERVAL_MS);
            }
        }
    };

    private List<MediaRouteSelector> selectors = new ArrayList<>();
    private MediaRouteSelector mergedSelector = MediaRouteSelector.EMPTY;
    private boolean discovering = false;
    private boolean devicesAvailable = false;

    DiscoveryManagerImpl(CastContextImpl castContext) {
        this.castContext = castContext;
        this.router = castContext.getRouter();
    }

    /**
     * Replaces the callbacks that will be told about the routes of each category.
     */
    void setCallbacks(Map<String, ? extends IMediaRouterCallback> callbacksByCategory) {
        List<MediaRouteSelector> selectors = new ArrayList<>();
        MediaRouteSelector.Builder merged = new MediaRouteSelector.Builder();
        try {
            router.clearCallbacks();
            for (Map.Entry<String, ? extends IMediaRouterCallback> entry : callbacksByCategory.entrySet()) {
                MediaRouteSelector selector = new MediaRouteSelector.Builder().addControlCategory(entry.getKey()).build();
                selectors.add(selector);
                merged.addSelector(selector);
                router.registerMediaRouterCallbackImpl(selector.asBundle(), entry.getValue());
            }
            this.selectors = selectors;
            this.mergedSelector = merged.build();
            router.registerMediaRouterCallbackImpl(mergedSelector.asBundle(), availabilityCallback);
        } catch (RemoteException e) {
            Log.w(TAG, "Failed to register callbacks", e);
        }
        addCallbacks();
        updateDevicesAvailable();
        if (discovering) scheduleAvailabilityPoll();
    }

    void removeCallbacks() {
        discovering = false;
        stopAvailabilityPoll();
        selectors = new ArrayList<>();
        try {
            router.clearCallbacks();
        } catch (RemoteException e) {
            Log.w(TAG, "Failed to remove callbacks", e);
        }
    }

    @NonNull
    MediaRouteSelector getMergedSelector() {
        return mergedSelector;
    }

    @Override
    public void startDiscovery() {
        if (discovering) return;
        discovering = true;
        addCallbacks();
        updateDevicesAvailable();
        scheduleAvailabilityPoll();
    }

    @Override
    public void stopDiscovery() {
        if (!discovering) return;
        discovering = false;
        stopAvailabilityPoll();
        addCallbacks();
    }

    private void scheduleAvailabilityPoll() {
        mainHandler.removeCallbacks(availabilityPoll);
        if (!selectors.isEmpty()) {
            mainHandler.postDelayed(availabilityPoll, AVAILABILITY_POLL_INTERVAL_MS);
        }
    }

    private void stopAvailabilityPoll() {
        mainHandler.removeCallbacks(availabilityPoll);
    }

    @Override
    public void addDiscoveryManagerListener(IDiscoveryManagerListener listener) {
        listeners.add(listener);
    }

    @Override
    public void removeDiscoveryManagerListener(IDiscoveryManagerListener listener) {
        listeners.remove(listener);
    }

    @Override
    public IObjectWrapper getWrappedThis() {
        return ObjectWrapper.wrap(this);
    }

    /**
     * Without discovery, the callbacks remain added to follow the selected route.
     */
    private void addCallbacks() {
        int flags = discovering ? MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY : 0;
        try {
            // Flags of a callback that is added already are only extended
            router.removeCallback(mergedSelector.asBundle());
            for (MediaRouteSelector selector : selectors) {
                if (!selector.equals(mergedSelector)) router.removeCallback(selector.asBundle());
            }
            if (selectors.isEmpty()) return;
            router.addCallback(mergedSelector.asBundle(), flags);
            for (MediaRouteSelector selector : selectors) {
                if (!selector.equals(mergedSelector)) router.addCallback(selector.asBundle(), flags);
            }
        } catch (RemoteException e) {
            Log.w(TAG, "Failed to add callbacks", e);
        }
    }

    /**
     * Callbacks are not told about routes which were discovered before they were added.
     */
    private void updateDevicesAvailable() {
        // Some clients create their CastContext on a background thread, but MediaRouter needs the main thread
        if (Looper.myLooper() == Looper.getMainLooper()) setDevicesAvailable(isRouteAvailable());
    }

    private boolean isRouteAvailable() {
        if (selectors.isEmpty()) return false;
        try {
            return router.isRouteAvailable(mergedSelector.asBundle(), MediaRouter.AVAILABILITY_FLAG_IGNORE_DEFAULT_ROUTE | MediaRouter.AVAILABILITY_FLAG_REQUIRE_MATCH);
        } catch (RemoteException e) {
            Log.w(TAG, "Failed calling isRouteAvailable", e);
            return false;
        }
    }

    private void setDevicesAvailable(boolean devicesAvailable) {
        if (this.devicesAvailable == devicesAvailable) return;
        this.devicesAvailable = devicesAvailable;
        castContext.getSessionManagerImpl().onDevicesAvailableChanged(devicesAvailable);
        listeners.forEach("onDeviceAvailabilityChanged", listener -> listener.onDeviceAvailabilityChanged(devicesAvailable));
    }

    private class AvailabilityCallback extends IMediaRouterCallback.Stub {
        @Override
        public void onRouteAdded(String routeId, Bundle extras) {
            setDevicesAvailable(true);
        }

        @Override
        public void onRouteChanged(String routeId, Bundle extras) {
            setDevicesAvailable(true);
        }

        @Override
        public void onRouteRemoved(String routeId, Bundle extras) {
            setDevicesAvailable(isRouteAvailable());
        }

        @Override
        public void onRouteSelected(String routeId, Bundle extras) {
        }

        @Override
        public void onRouteUnselectedLegacy(String routeId, Bundle extras) {
        }

        @Override
        public void onRouteUnselected(String routeId, Bundle extras, int reason) {
        }

        @Override
        public int getSupportedVersion() {
            return CastDynamiteModuleImpl.VERSION;
        }

        @Override
        public void onRouteSelectedWithRequestedRoute(String requestedRouteId, String routeId, Bundle extras) {
        }

        @Override
        public void onRouteConnected(String requestedRouteId, String routeId, Bundle extras) {
        }

        @Override
        public void onRouteDisconnected(String requestedRouteId, String routeId, Bundle extras, int reason) {
        }
    }
}
