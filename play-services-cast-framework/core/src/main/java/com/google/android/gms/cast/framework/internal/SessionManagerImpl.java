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
import android.os.RemoteException;
import android.text.TextUtils;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.mediarouter.media.MediaRouter;

import com.google.android.gms.cast.CastStatusCodes;
import com.google.android.gms.cast.framework.CastState;
import com.google.android.gms.cast.framework.ICastStateListener;
import com.google.android.gms.cast.framework.ISessionManager;
import com.google.android.gms.cast.framework.ISessionManagerListener;
import com.google.android.gms.cast.framework.ISessionProvider;
import com.google.android.gms.dynamic.IObjectWrapper;
import com.google.android.gms.dynamic.ObjectWrapper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Starts and ends the sessions of a client when routes are selected and unselected, and tells its listeners about them.
 * <p>
 * Except for adding and removing listeners, only used on the main thread of the client.
 */
public class SessionManagerImpl extends ISessionManager.Stub {
    private static final String TAG = SessionManagerImpl.class.getSimpleName();

    private static final String EXTRA_ROUTE_ID = "CAST_INTENT_TO_CAST_ROUTE_ID_KEY";
    private static final String EXTRA_SELECTED_ROUTE_ID = "CAST_INTENT_TO_CAST_SELECTED_ROUTE_ID_KEY";
    private static final String EXTRA_SESSION_ID = "CAST_INTENT_TO_CAST_SESSION_ID_KEY";

    /**
     * How long resuming a session may take, including the discovery of its route.
     */
    public static final long RESUME_TIMEOUT_MS = 15000;

    // Status codes of sessions ended by this module
    static final int REASON_ROUTE_STOPPED = 2154;
    static final int REASON_ROUTE_CHANGED = 2155;
    static final int REASON_ROUTE_DISCONNECTED = 2156;
    static final int REASON_ROUTE_UNSELECTED = 2157;
    static final int REASON_OTHER_SESSION_STARTED = 2158;
    static final int REASON_APPLICATION_ID_CHANGED = 2160;
    static final int REASON_ENDED_BY_CLIENT = 2161;

    /**
     * A session that ended with one of these ended for good. After anything else, like a network error, it is worth
     * trying to resume the session.
     */
    private static final Set<Integer> FINAL_STATUS_CODES = new HashSet<>(Arrays.asList(
            CastStatusCodes.SUCCESS, CastStatusCodes.CANCELED, CastStatusCodes.APPLICATION_NOT_RUNNING,
            2019, 2020, 2021, 2022, 2050, 2051, 2052, 2053, 2054, 2055,
            REASON_ROUTE_STOPPED, REASON_ROUTE_CHANGED, REASON_ROUTE_DISCONNECTED, REASON_ROUTE_UNSELECTED,
            REASON_OTHER_SESSION_STARTED, 2159, REASON_APPLICATION_ID_CHANGED, REASON_ENDED_BY_CLIENT, 2300
    ));

    /**
     * A saved session is kept if resuming it fails with one of these, as the device may be back later.
     */
    private static final Set<Integer> RETRY_RESUME_STATUS_CODES = new HashSet<>(Arrays.asList(SessionImpl.ERROR_RESUME_TIMEOUT, 2473));

    // Versions of IMediaRouter that support these methods
    private static final int ROUTER_VERSION_UNSELECT = 210900000;
    private static final int ROUTER_VERSION_DISCONNECT_ROUTE = 254200000;

    private final CastContextImpl castContext;
    private final IMediaRouter router;
    private final SavedSession savedSession;
    private final ListenerRegistry<ISessionManagerListener> sessionManagerListeners = new ListenerRegistry<>(ISessionManagerListener::getWrappedThis);
    private final ListenerRegistry<ICastStateListener> castStateListeners = new ListenerRegistry<>(ICastStateListener::getWrappedThis);

    /**
     * The session of the selected route.
     */
    @Nullable
    private SessionImpl primarySession;
    /**
     * The sessions of routes which are connected without being selected.
     */
    private final List<SessionImpl> connectedRouteSessions = new ArrayList<>();
    /**
     * The session that is ended because another one is about to start.
     */
    @Nullable
    private SessionImpl replacedSession;
    private boolean devicesAvailable = false;
    private volatile int castState = CastState.NO_DEVICES_AVAILABLE;

    SessionManagerImpl(CastContextImpl castContext) {
        this.castContext = castContext;
        this.router = castContext.getRouter();
        this.savedSession = new SavedSession(castContext.getContext());
    }

    static boolean isGroupRoute(@Nullable String routeId) {
        return routeId != null && routeId.endsWith("-groupRoute");
    }

    // region ISessionManager

    @Override
    public IObjectWrapper getWrappedCurrentSession() {
        SessionImpl session = getCurrentSession();
        return session != null ? session.getWrappedSession() : ObjectWrapper.wrap(null);
    }

    @Override
    public void addSessionManagerListener(ISessionManagerListener listener) {
        sessionManagerListeners.add(listener);
    }

    @Override
    public void removeSessionManagerListener(ISessionManagerListener listener) {
        sessionManagerListeners.remove(listener);
    }

    @Override
    public void addCastStateListener(ICastStateListener listener) {
        castStateListeners.add(listener);
    }

    @Override
    public void removeCastStateListener(ICastStateListener listener) {
        castStateListeners.remove(listener);
    }

    @Override
    public void endCurrentSession(boolean forgetSavedSession, boolean stopCasting) {
        endCurrentSession(forgetSavedSession, stopCasting, REASON_ENDED_BY_CLIENT);
    }

    @Override
    public IObjectWrapper getWrappedThis() {
        return ObjectWrapper.wrap(this);
    }

    @Override
    public int getCastState() {
        return castState;
    }

    /**
     * Starts a session on a route which is not selected yet, or joins one that is running there.
     */
    @Override
    public void startSession(Bundle options) {
        if (options == null) return;
        String requestedRouteId = options.getString(EXTRA_ROUTE_ID);
        if (TextUtils.isEmpty(requestedRouteId)) return;
        String selectedRouteId = options.getString(EXTRA_SELECTED_ROUTE_ID);
        if (selectedRouteId == null) selectedRouteId = requestedRouteId;
        String sessionId = options.getString(EXTRA_SESSION_ID);
        SessionImpl currentSession = getCurrentSession();
        if (currentSession != null && currentSession.isActive() && !TextUtils.isEmpty(sessionId) && sessionId.equals(currentSession.getSessionId())) {
            Log.d(TAG, "Already in session " + sessionId);
            return;
        }
        ISessionProvider provider = castContext.getDefaultSessionProvider();
        if (provider == null) {
            Log.w(TAG, "Not starting session, there is no session provider for the receiver application id");
            return;
        }
        savedSession.clear();
        castContext.getDiscoveryManagerImpl().startDiscovery();
        startSession(provider, requestedRouteId, selectedRouteId, getRouteInfoExtras(requestedRouteId), sessionId, false);
    }

    // endregion

    // region Called by the other classes of this module

    /**
     * The session that the client gets to see.
     */
    @Nullable
    SessionImpl getCurrentSession() {
        return connectedRouteSessions.isEmpty() ? primarySession : connectedRouteSessions.get(0);
    }

    void endCurrentSession(boolean forgetSavedSession, boolean stopCasting, int reason) {
        SessionImpl session = getCurrentSession();
        if (session != null) {
            session.end(stopCasting, reason);
            // If it ended already, this is done. Custom sessions may take their time to end.
            if (session == getCurrentSession()) unselectRoute(session);
        }
        if (forgetSavedSession) savedSession.clear();
    }

    /**
     * If the process died during a session, the receiver application is still running. Returns to it, unless the app
     * doesn't want to.
     */
    void resumeSavedSession(long timeoutMs) {
        if (primarySession != null && !primarySession.isDisconnected()) return;
        SavedSession.State saved = savedSession.load();
        if (saved == null) return;
        ISessionProvider provider = castContext.getSessionProviders().get(saved.category);
        if (provider == null || !isSessionRecoverable(provider)) {
            savedSession.clear();
            return;
        }
        Log.d(TAG, "Resuming session " + saved.sessionId);
        if (primarySession != null) release(primarySession);
        SessionImpl session = createSession(provider, saved.sessionId);
        if (session == null) return;
        primarySession = session;
        session.attach(this);
        session.resume(saved.requestedRouteId, saved.routeId, getRouteInfoExtras(saved.requestedRouteId), timeoutMs);
        updateCastState();
    }

    void onDevicesAvailableChanged(boolean devicesAvailable) {
        this.devicesAvailable = devicesAvailable;
        updateCastState();
    }

    void onRouteAvailable(String routeId, @Nullable Bundle extras) {
        SessionImpl session = getCurrentSession();
        if (session != null) session.onRouteAvailable(routeId, extras);
    }

    /**
     * Recovers MR1 apps where a route gains the requested app category via onRouteChanged,
     * which Cast SDK 23 does not forward while the route is unselected.
     */
    void checkPendingRoute() {
        SessionImpl session = primarySession;
        if (session == null || !session.isAwaitingInitialRoute()) return;
        String routeId = session.getRequestedRouteId();
        if (routeId == null) return;
        Bundle extras = getRouteInfoExtras(routeId);
        if (extras != null) {
            session.onRouteAvailable(routeId, extras);
        }
    }

    /**
     * @param requestedRouteId the route the user chose
     * @param routeId          the route that is selected for this, may be a group the requested route is part of
     */
    void onRouteSelected(ISessionProvider provider, String requestedRouteId, String routeId, @Nullable Bundle extras) {
        SessionImpl session = primarySession;
        if (session != null && session.isActive()) {
            if (session.isAwaitingSelectionOf(requestedRouteId)) {
                session.onRouteSelected(routeId);
                return;
            }
            if (!session.isAwaitingRoute() && TextUtils.equals(session.getSelectedRouteId(), routeId)) {
                // Several session providers may handle the route, or several of its members may be requested
                Log.d(TAG, "There is a session on this route already");
                return;
            }
        }
        startSession(provider, requestedRouteId, routeId, extras, null, true);
    }

    /**
     * @param reason one of the reasons in {@link MediaRouter}
     */
    void onRouteUnselected(String routeId, int reason) {
        SessionImpl session = primarySession;
        if (session == null) return;
        String sessionRouteId = session.getSelectedRouteId();
        if (sessionRouteId != null && !sessionRouteId.equals(routeId)) {
            // A member of the group, or the previous route while the one of the session is yet to be selected
            if (isGroupRoute(sessionRouteId) || session.isAwaitingRoute()) return;
        }
        session.end(false, getEndReason(session, reason));
    }

    void onRouteConnected(ISessionProvider provider, String requestedRouteId, String routeId, @Nullable Bundle extras) {
        if (findConnectedRouteSession(routeId) != null) return;
        if (primarySession != null && primarySession.isActive() && TextUtils.equals(primarySession.getSelectedRouteId(), routeId)) return;
        SessionImpl session = createSession(provider, null);
        if (session == null) return;
        connectedRouteSessions.add(session);
        session.attach(this);
        session.start(requestedRouteId, routeId, extras, true);
        updateCastState();
    }

    /**
     * @param reason one of the reasons in {@link MediaRouter}
     */
    void onRouteDisconnected(String routeId, int reason) {
        SessionImpl session = findConnectedRouteSession(routeId);
        if (session != null) session.end(false, getEndReason(session, reason));
    }

    // endregion

    // region Called by SessionImpl

    void onSessionStarting(SessionImpl session) {
        updateCastState();
        notifyListeners("onSessionStarting", listener -> listener.onSessionStarting(session.getWrappedSession()));
    }

    void onSessionStarted(SessionImpl session, String sessionId) {
        if (session == primarySession) {
            savedSession.save(new SavedSession.State(session.getCategory(), session.getRouteId(), session.getSelectedRouteId(), sessionId));
        }
        updateCastState();
        notifyListeners("onSessionStarted", listener -> listener.onSessionStarted(session.getWrappedSession(), sessionId));
    }

    void onSessionStartFailed(SessionImpl session, int error) {
        updateCastState();
        notifyListeners("onSessionStartFailed", listener -> listener.onSessionStartFailed(session.getWrappedSession(), error));
        finish(session, true);
    }

    void onSessionEnding(SessionImpl session) {
        updateCastState();
        notifyListeners("onSessionEnding", listener -> listener.onSessionEnding(session.getWrappedSession()));
    }

    void onSessionEnded(SessionImpl session, int error) {
        updateCastState();
        notifyListeners("onSessionEnded", listener -> listener.onSessionEnded(session.getWrappedSession(), error));
        finish(session, FINAL_STATUS_CODES.contains(error));
    }

    void onSessionResuming(SessionImpl session, String sessionId) {
        updateCastState();
        notifyListeners("onSessionResuming", listener -> listener.onSessionResuming(session.getWrappedSession(), sessionId));
    }

    void onSessionResumed(SessionImpl session, boolean wasSuspended) {
        updateCastState();
        notifyListeners("onSessionResumed", listener -> listener.onSessionResumed(session.getWrappedSession(), wasSuspended));
    }

    void onSessionResumeFailed(SessionImpl session, int error) {
        updateCastState();
        notifyListeners("onSessionResumeFailed", listener -> listener.onSessionResumeFailed(session.getWrappedSession(), error));
        finish(session, !RETRY_RESUME_STATUS_CODES.contains(error));
    }

    void onSessionSuspended(SessionImpl session, int reason) {
        updateCastState();
        notifyListeners("onSessionSuspended", listener -> listener.onSessionSuspended(session.getWrappedSession(), reason));
    }

    /**
     * Selects the route of a session that wasn't started by selecting it.
     */
    void selectRoute(SessionImpl session) {
        updateCastState();
        String requestedRouteId = session.getRouteId();
        try {
            String currentRouteId = router.getSelectedRouteId();
            if (currentRouteId != null && (currentRouteId.equals(requestedRouteId) || currentRouteId.equals(session.getSelectedRouteId()))) {
                // There won't be a callback
                session.onRouteSelected(currentRouteId);
                return;
            }
            router.selectRouteById(requestedRouteId);
        } catch (RemoteException e) {
            Log.w(TAG, "Failed selecting route", e);
        }
    }

    // endregion

    private void startSession(ISessionProvider provider, String requestedRouteId, String selectedRouteId, @Nullable Bundle extras, @Nullable String sessionId, boolean routeSelected) {
        if (primarySession != null) replace(primarySession);
        // A listener of the app might have started a session when the other one ended
        if (primarySession != null) release(primarySession);
        SessionImpl session = createSession(provider, sessionId);
        if (session != null) {
            primarySession = session;
            session.attach(this);
            session.start(requestedRouteId, selectedRouteId, extras, routeSelected);
        }
        updateCastState();
    }

    @Nullable
    private SessionImpl createSession(ISessionProvider provider, @Nullable String sessionId) {
        try {
            SessionImpl session = ObjectWrapper.unwrapTyped(provider.getSession(sessionId), SessionImpl.class);
            if (session == null) Log.w(TAG, "Session provider of the client didn't create a session");
            return session;
        } catch (RemoteException e) {
            Log.w(TAG, "Failed calling getSession", e);
            return null;
        }
    }

    private static boolean isSessionRecoverable(ISessionProvider provider) {
        try {
            return provider.isSessionRecoverable();
        } catch (RemoteException e) {
            Log.w(TAG, "Failed calling isSessionRecoverable", e);
            return false;
        }
    }

    /**
     * Ends a session because another one is about to start.
     */
    private void replace(@NonNull SessionImpl session) {
        replacedSession = session;
        try {
            session.end(false, REASON_OTHER_SESSION_STARTED);
            // Custom sessions may take their time to end
            session.notifySessionEnded(REASON_OTHER_SESSION_STARTED);
        } finally {
            replacedSession = null;
        }
        release(session);
        savedSession.clear();
    }

    /**
     * Cleans up after a session that ended.
     */
    private void finish(SessionImpl session, boolean forgetSavedSession) {
        if (session != primarySession && !connectedRouteSessions.contains(session)) return;
        if (forgetSavedSession && session == primarySession) savedSession.clear();
        // If another session is about to start, this would be its route
        if (session != replacedSession) unselectRoute(session);
        release(session);
    }

    private void release(SessionImpl session) {
        session.detach();
        if (session == primarySession) primarySession = null;
        connectedRouteSessions.remove(session);
        updateCastState();
    }

    private void unselectRoute(SessionImpl session) {
        String routeId = session.getSelectedRouteId();
        if (routeId == null) return;
        try {
            int routerVersion = router.getSupportedVersion();
            // All clients that report connected routes can disconnect them, but don't tell in their version
            if (routerVersion >= ROUTER_VERSION_DISCONNECT_ROUTE || connectedRouteSessions.contains(session)) {
                router.disconnectRoute(routeId);
            } else if (!router.isDefaultRouteSelected() && routeId.equals(router.getSelectedRouteId())) {
                if (routerVersion < ROUTER_VERSION_UNSELECT) {
                    router.selectDefaultRoute();
                } else if (!router.isBluetoothRouteSelected()) {
                    router.unselect(MediaRouter.UNSELECT_REASON_UNKNOWN);
                }
            }
        } catch (RemoteException e) {
            Log.w(TAG, "Failed unselecting route", e);
        }
    }

    @Nullable
    private Bundle getRouteInfoExtras(String routeId) {
        try {
            return router.getRouteInfoExtrasById(routeId);
        } catch (RemoteException e) {
            Log.w(TAG, "Failed calling getRouteInfoExtrasById", e);
            return null;
        }
    }

    @Nullable
    private SessionImpl findConnectedRouteSession(String routeId) {
        for (SessionImpl session : connectedRouteSessions) {
            if (TextUtils.equals(session.getSelectedRouteId(), routeId)) return session;
        }
        return null;
    }

    private static int getEndReason(SessionImpl session, int unselectReason) {
        switch (unselectReason) {
            case MediaRouter.UNSELECT_REASON_DISCONNECTED:
                return REASON_ROUTE_DISCONNECTED;
            case MediaRouter.UNSELECT_REASON_STOPPED:
                return REASON_ROUTE_STOPPED;
            case MediaRouter.UNSELECT_REASON_ROUTE_CHANGED:
                return REASON_ROUTE_CHANGED;
            default:
                // The route of a suspended session probably got lost along with the connection, the session can be resumed
                return session.isSuspended() ? CastStatusCodes.INTERRUPTED : REASON_ROUTE_UNSELECTED;
        }
    }

    private void updateCastState() {
        int newState = devicesAvailable ? CastState.NOT_CONNECTED : CastState.NO_DEVICES_AVAILABLE;
        SessionImpl session = getCurrentSession();
        if (session != null && session.isConnecting()) {
            newState = CastState.CONNECTING;
        } else if (session != null && session.isConnected()) {
            newState = session == primarySession && isDefaultRouteSelected() ? CastState.CONNECTING : CastState.CONNECTED;
        }
        if (newState == castState) return;
        Log.d(TAG, "Cast state changed from " + CastState.toString(castState) + " to " + CastState.toString(newState));
        castState = newState;
        castStateListeners.forEach("onCastStateChanged", listener -> listener.onCastStateChanged(castState));
    }

    private boolean isDefaultRouteSelected() {
        try {
            return router.isDefaultRouteSelected();
        } catch (RemoteException e) {
            Log.w(TAG, "Failed calling isDefaultRouteSelected", e);
            return false;
        }
    }

    private void notifyListeners(String event, ListenerRegistry.Call<ISessionManagerListener> call) {
        sessionManagerListeners.forEach(event, call);
    }
}
