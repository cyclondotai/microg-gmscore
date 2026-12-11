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
import android.util.Log;

import androidx.mediarouter.media.MediaRouter;

import com.google.android.gms.cast.framework.ISessionProvider;

/**
 * Is told about the routes that a session provider can start a session on. Depending on their version, clients use
 * <ul>
 * <li>{@link #onRouteSelected} (19.0.0) or {@link #onRouteSelectedWithRequestedRoute} for a route that got selected</li>
 * <li>{@link #onRouteUnselected} for a route that got unselected</li>
 * <li>{@link #onRouteConnected} and {@link #onRouteDisconnected} for a route that is used without being selected</li>
 * </ul>
 * depending on {@link #getSupportedVersion}.
 */
public class MediaRouterCallbackImpl extends IMediaRouterCallback.Stub {
    private static final String TAG = MediaRouterCallbackImpl.class.getSimpleName();

    private final SessionManagerImpl sessionManager;
    private final ISessionProvider sessionProvider;

    MediaRouterCallbackImpl(SessionManagerImpl sessionManager, ISessionProvider sessionProvider) {
        this.sessionManager = sessionManager;
        this.sessionProvider = sessionProvider;
    }

    @Override
    public int getSupportedVersion() {
        return CastDynamiteModuleImpl.VERSION;
    }

    @Override
    public void onRouteAdded(String routeId, Bundle extras) {
        sessionManager.onRouteAvailable(routeId, extras);
    }

    @Override
    public void onRouteChanged(String routeId, Bundle extras) {
        sessionManager.onRouteAvailable(routeId, extras);
    }

    @Override
    public void onRouteRemoved(String routeId, Bundle extras) {
        // MediaRouter unselects the route if it is selected
    }

    @Override
    public void onRouteSelected(String routeId, Bundle extras) {
        onRouteSelectedWithRequestedRoute(routeId, routeId, extras);
    }

    @Override
    public void onRouteSelectedWithRequestedRoute(String requestedRouteId, String routeId, Bundle extras) {
        Log.d(TAG, "Route " + routeId + " selected, requested route " + requestedRouteId);
        sessionManager.onRouteSelected(sessionProvider, requestedRouteId, routeId, extras);
    }

    @Override
    public void onRouteUnselectedLegacy(String routeId, Bundle extras) {
        onRouteUnselected(routeId, extras, MediaRouter.UNSELECT_REASON_UNKNOWN);
    }

    @Override
    public void onRouteUnselected(String routeId, Bundle extras, int reason) {
        Log.d(TAG, "Route " + routeId + " unselected, reason " + reason);
        sessionManager.onRouteUnselected(routeId, reason);
    }

    @Override
    public void onRouteConnected(String requestedRouteId, String routeId, Bundle extras) {
        Log.d(TAG, "Route " + routeId + " connected, requested route " + requestedRouteId);
        sessionManager.onRouteConnected(sessionProvider, requestedRouteId, routeId, extras);
    }

    @Override
    public void onRouteDisconnected(String requestedRouteId, String routeId, Bundle extras, int reason) {
        Log.d(TAG, "Route " + routeId + " disconnected, requested route " + requestedRouteId + ", reason " + reason);
        sessionManager.onRouteDisconnected(routeId, reason);
    }
}
