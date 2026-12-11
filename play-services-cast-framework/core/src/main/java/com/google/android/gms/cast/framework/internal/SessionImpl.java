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

import androidx.annotation.Nullable;

import com.google.android.gms.cast.ApplicationMetadata;
import com.google.android.gms.cast.framework.ISession;
import com.google.android.gms.cast.framework.ISessionProxy;
import com.google.android.gms.dynamic.IObjectWrapper;
import com.google.android.gms.dynamic.ObjectWrapper;

/**
 * The state of a session. The session itself is implemented by the client, for a {@code CastSession} with the help of
 * {@link CastSessionImpl}. It is told what to do using {@link ISessionProxy} and reports the outcome to one of the
 * {@code notify} methods. {@link SessionManagerImpl} is told about all changes.
 * <p>
 * Only used on the main thread of the client.
 */
public class SessionImpl extends ISession.Stub {
    private static final String TAG = SessionImpl.class.getSimpleName();

    /**
     * The session was started by selecting a route.
     */
    public static final int START_TYPE_ROUTE_SELECTED = 0;
    /**
     * The session was started by {@link SessionManagerImpl#startSession(Bundle)}.
     */
    public static final int START_TYPE_REQUESTED = 1;

    /**
     * The route did not show up or the client did not connect to it in time.
     */
    public static final int ERROR_START_TIMEOUT = 2150;
    public static final int ERROR_RESUME_TIMEOUT = 2152;

    static final long START_TIMEOUT_MS = 5000;

    private static final int NO_REASON = -1;
    private static final int PROXY_VERSION_STARTING = 11600000;
    private static final int PROXY_VERSION_ROUTE_INFO = 210400000;

    private enum State {
        DISCONNECTED, STARTING, RESUMING, CONNECTED, SUSPENDED, ENDING
    }

    /**
     * A session that was not started by selecting a route has to get its route selected. It's only connected afterwards.
     */
    private enum RouteStep {
        /**
         * The route of the session is selected already.
         */
        NONE,
        /**
         * The route is not known to the client yet.
         */
        AWAITING_ROUTE,
        /**
         * The client is connecting to the device of the route.
         */
        CONNECTING,
        /**
         * The client is connected to the device and was asked to select the route.
         */
        AWAITING_SELECTION
    }

    private final String category;
    private final ISessionProxy proxy;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable onTimeout = this::onTimeout;

    @Nullable
    private SessionManagerImpl sessionManager;
    private State state = State.DISCONNECTED;
    private RouteStep routeStep = RouteStep.NONE;
    private int startType = START_TYPE_ROUTE_SELECTED;
    private int endReason = NO_REASON;
    @Nullable
    private String sessionId;
    @Nullable
    private String requestedRouteId;
    @Nullable
    private String selectedRouteId;

    public SessionImpl(String category, @Nullable String sessionId, ISessionProxy proxy) {
        this.category = category;
        this.sessionId = sessionId;
        this.proxy = proxy;
    }

    // region Called by SessionManagerImpl

    /**
     * Must be called before the session is started or resumed.
     */
    void attach(SessionManagerImpl sessionManager) {
        this.sessionManager = sessionManager;
    }

    /**
     * Forgets everything about the session, nothing will be reported about it anymore.
     */
    void detach() {
        sessionManager = null;
        reset();
        requestedRouteId = null;
        selectedRouteId = null;
    }

    /**
     * @param requestedRouteId the route the user chose
     * @param selectedRouteId  the route that is selected for this, may be a group the requested route is part of
     * @param routeInfoExtra   the extras of the route, {@code null} if they are not known yet
     * @param routeSelected    whether the route is selected already
     */
    void start(String requestedRouteId, String selectedRouteId, @Nullable Bundle routeInfoExtra, boolean routeSelected) {
        if (state != State.DISCONNECTED) {
            Log.w(TAG, "Not starting session which is " + state);
            return;
        }
        this.startType = routeSelected ? START_TYPE_ROUTE_SELECTED : START_TYPE_REQUESTED;
        this.requestedRouteId = requestedRouteId;
        this.selectedRouteId = selectedRouteId;
        this.endReason = NO_REASON;
        try {
            if (proxy.getSupportedVersion() >= PROXY_VERSION_STARTING) proxy.onStarting(routeInfoExtra);
        } catch (RemoteException e) {
            Log.w(TAG, "Failed calling onStarting", e);
        }
        state = State.STARTING;
        if (sessionManager != null) sessionManager.onSessionStarting(this);
        // A listener of the app might have ended the session already
        if (state != State.STARTING) return;
        if (!routeSelected) awaitRoute(routeInfoExtra, START_TIMEOUT_MS);
        // Without a device, the client reports that the session can not be started
        if (routeInfoExtra != null || routeSelected) connect(routeInfoExtra);
    }

    /**
     * @param routeInfoExtra the extras of the route, {@code null} if they are not known yet
     * @param timeoutMs      how long this may take, including the discovery of the route
     */
    void resume(String requestedRouteId, String selectedRouteId, @Nullable Bundle routeInfoExtra, long timeoutMs) {
        if (state != State.DISCONNECTED) {
            Log.w(TAG, "Not resuming session which is " + state);
            return;
        }
        this.startType = START_TYPE_ROUTE_SELECTED;
        this.requestedRouteId = requestedRouteId;
        this.selectedRouteId = selectedRouteId;
        this.endReason = NO_REASON;
        try {
            if (proxy.getSupportedVersion() >= PROXY_VERSION_STARTING) proxy.onResuming(routeInfoExtra);
        } catch (RemoteException e) {
            Log.w(TAG, "Failed calling onResuming", e);
        }
        state = State.RESUMING;
        if (sessionManager != null) sessionManager.onSessionResuming(this, sessionId);
        if (state != State.RESUMING) return;
        awaitRoute(routeInfoExtra, timeoutMs);
        if (routeInfoExtra != null) connect(routeInfoExtra);
    }

    /**
     * Asks the client to end the session, which it reports using {@link #notifySessionEnded(int)}.
     *
     * @param reason the status code that the listeners of the app will get
     */
    void end(boolean stopCasting, int reason) {
        if (state == State.DISCONNECTED || state == State.ENDING) return;
        endReason = reason;
        cancelTimeout();
        state = State.ENDING;
        if (sessionManager != null) sessionManager.onSessionEnding(this);
        if (state != State.ENDING) return;
        try {
            proxy.end(stopCasting);
        } catch (RemoteException e) {
            Log.w(TAG, "Failed calling end", e);
            notifySessionEnded(reason);
        }
    }

    /**
     * The route was discovered or changed.
     */
    void onRouteAvailable(String routeId, @Nullable Bundle routeInfoExtra) {
        if (routeId == null) return;
        if (routeId.equals(requestedRouteId)) {
            if (routeStep == RouteStep.AWAITING_ROUTE) {
                routeStep = RouteStep.CONNECTING;
                connect(routeInfoExtra);
            } else if (routeStep == RouteStep.AWAITING_SELECTION) {
                // The route got lost while connecting to it, so it couldn't be selected
                selectRoute();
            }
        } else if (routeId.equals(selectedRouteId) && SessionManagerImpl.isGroupRoute(routeId)) {
            try {
                if (proxy.getSupportedVersion() >= PROXY_VERSION_ROUTE_INFO) proxy.onRouteInfoUpdated(routeInfoExtra);
            } catch (RemoteException e) {
                Log.w(TAG, "Failed calling onRouteInfoUpdated", e);
            }
        }
    }

    /**
     * The route that the client was asked to select is now selected.
     */
    void onRouteSelected(String selectedRouteId) {
        if (routeStep != RouteStep.AWAITING_SELECTION) return;
        boolean resuming = state == State.RESUMING;
        cancelTimeout();
        this.selectedRouteId = selectedRouteId;
        state = State.CONNECTED;
        if (sessionManager == null) return;
        if (resuming) {
            sessionManager.onSessionResumed(this, false);
        } else {
            sessionManager.onSessionStarted(this, sessionId);
        }
    }

    /**
     * Whether the route of the session is not selected yet.
     */
    boolean isAwaitingRoute() {
        return routeStep != RouteStep.NONE;
    }

    boolean isAwaitingInitialRoute() {
        return routeStep == RouteStep.AWAITING_ROUTE;
    }

    boolean isAwaitingSelectionOf(String requestedRouteId) {
        return routeStep == RouteStep.AWAITING_SELECTION && requestedRouteId != null && requestedRouteId.equals(this.requestedRouteId);
    }

    @Nullable
    String getRequestedRouteId() {
        return requestedRouteId;
    }

    /**
     * Whether the session is neither disconnected nor about to be.
     */
    boolean isActive() {
        return state != State.DISCONNECTED && state != State.ENDING;
    }

    @Nullable
    String getSelectedRouteId() {
        return selectedRouteId;
    }

    long getRemainingTimeMs() {
        try {
            return proxy.getSessionRemainingTimeMs();
        } catch (RemoteException e) {
            Log.w(TAG, "Failed calling getSessionRemainingTimeMs", e);
            return 0;
        }
    }

    /**
     * The session of the client.
     */
    IObjectWrapper getWrappedSession() {
        try {
            return proxy.getWrappedSession();
        } catch (RemoteException e) {
            Log.w(TAG, "Failed calling getWrappedSession", e);
            return ObjectWrapper.wrap(null);
        }
    }

    // endregion

    // region Called by CastSessionImpl

    /**
     * The status code to end the connection with, if the session is ended for a specific reason.
     */
    int getEndReason(int defaultReason) {
        return endReason != NO_REASON ? endReason : defaultReason;
    }

    public void onApplicationConnectionSuccess(ApplicationMetadata applicationMetadata, String applicationStatus, String sessionId, boolean wasLaunched) {
        if (state == State.RESUMING) {
            notifySessionResumed(false);
        } else {
            notifySessionStarted(sessionId);
        }
    }

    public void onApplicationConnectionFailure(int statusCode) {
        if (state == State.RESUMING) {
            notifyFailedToResumeSession(statusCode);
        } else {
            notifyFailedToStartSession(statusCode);
        }
    }

    // endregion

    @Override
    public IObjectWrapper getWrappedObject() {
        return ObjectWrapper.wrap(this);
    }

    @Override
    public String getCategory() {
        return category;
    }

    @Override
    public String getSessionId() {
        return sessionId;
    }

    @Override
    public String getRouteId() {
        return requestedRouteId;
    }

    @Override
    public boolean isConnected() {
        return state == State.CONNECTED;
    }

    @Override
    public boolean isConnecting() {
        return state == State.STARTING || state == State.RESUMING || state == State.SUSPENDED;
    }

    @Override
    public boolean isDisconnecting() {
        return state == State.ENDING;
    }

    @Override
    public boolean isDisconnected() {
        return state == State.DISCONNECTED;
    }

    @Override
    public boolean isResuming() {
        return state == State.RESUMING;
    }

    @Override
    public boolean isSuspended() {
        return state == State.SUSPENDED;
    }

    @Override
    public int getSessionStartType() {
        return startType;
    }

    @Override
    public int getSupportedVersion() {
        return CastDynamiteModuleImpl.VERSION;
    }

    @Override
    public void notifySessionStarted(String sessionId) {
        if (!isActive()) {
            Log.w(TAG, "Ignoring start of session which is " + state);
            return;
        }
        this.sessionId = sessionId;
        if (routeStep != RouteStep.NONE) {
            selectRoute();
            return;
        }
        state = State.CONNECTED;
        if (sessionManager != null) sessionManager.onSessionStarted(this, sessionId);
    }

    @Override
    public void notifyFailedToStartSession(int error) {
        if (state == State.DISCONNECTED) return;
        reset();
        if (sessionManager != null) sessionManager.onSessionStartFailed(this, error);
    }

    @Override
    public void notifySessionEnded(int error) {
        if (state == State.DISCONNECTED) return;
        reset();
        if (sessionManager != null) sessionManager.onSessionEnded(this, getEndReason(error));
    }

    @Override
    public void notifySessionResumed(boolean wasSuspended) {
        if (!isActive()) {
            Log.w(TAG, "Ignoring resume of session which is " + state);
            return;
        }
        if (wasSuspended) {
            cancelTimeout();
            state = State.CONNECTED;
            if (sessionManager != null) sessionManager.onSessionResumed(this, true);
        } else {
            state = State.RESUMING;
            selectRoute();
        }
    }

    @Override
    public void notifyFailedToResumeSession(int error) {
        if (state == State.DISCONNECTED) return;
        reset();
        if (sessionManager != null) sessionManager.onSessionResumeFailed(this, error);
    }

    @Override
    public void notifySessionSuspended(int reason) {
        if (!isActive()) {
            Log.w(TAG, "Ignoring suspension of session which is " + state);
            return;
        }
        state = State.SUSPENDED;
        if (sessionManager != null) sessionManager.onSessionSuspended(this, reason);
    }

    private void connect(@Nullable Bundle routeInfoExtra) {
        try {
            if (state == State.STARTING) {
                proxy.start(routeInfoExtra);
            } else if (state == State.RESUMING) {
                proxy.resume(routeInfoExtra);
            }
        } catch (RemoteException e) {
            Log.w(TAG, "Failed connecting session", e);
        }
    }

    private void selectRoute() {
        routeStep = RouteStep.AWAITING_SELECTION;
        if (sessionManager != null) sessionManager.selectRoute(this);
    }

    private void awaitRoute(@Nullable Bundle routeInfoExtra, long timeoutMs) {
        routeStep = routeInfoExtra != null ? RouteStep.CONNECTING : RouteStep.AWAITING_ROUTE;
        handler.removeCallbacks(onTimeout);
        handler.postDelayed(onTimeout, timeoutMs);
    }

    private void cancelTimeout() {
        routeStep = RouteStep.NONE;
        handler.removeCallbacks(onTimeout);
    }

    private void onTimeout() {
        Log.w(TAG, "Timeout while " + state + ", " + routeStep);
        if (state == State.RESUMING) {
            notifyFailedToResumeSession(ERROR_RESUME_TIMEOUT);
        } else if (state == State.STARTING) {
            notifyFailedToStartSession(ERROR_START_TIMEOUT);
        }
    }

    private void reset() {
        cancelTimeout();
        state = State.DISCONNECTED;
        startType = START_TYPE_ROUTE_SELECTED;
        sessionId = null;
    }
}
