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

import com.google.android.gms.cast.ApplicationMetadata;
import com.google.android.gms.cast.CastStatusCodes;
import com.google.android.gms.cast.LaunchOptions;
import com.google.android.gms.cast.framework.CastOptions;
import com.google.android.gms.cast.framework.ICastConnectionController;
import com.google.android.gms.cast.framework.ICastSession;
import com.google.android.gms.common.ConnectionResult;
import com.google.android.gms.dynamic.IObjectWrapper;
import com.google.android.gms.dynamic.ObjectWrapper;

/**
 * Decides what a {@code CastSession} of the client does with its connection to the Cast device and derives the state of
 * the session from it.
 */
public class CastSessionImpl extends ICastSession.Stub {
    private static final String TAG = CastSessionImpl.class.getSimpleName();
    private static final String EXTRA_APP_NO_LONGER_RUNNING = "com.google.android.gms.cast.EXTRA_APP_NO_LONGER_RUNNING";

    private final SessionImpl session;
    private final ICastConnectionController controller;
    private final String receiverApplicationId;
    private final LaunchOptions launchOptions;
    private boolean stopReceiverApplicationWhenEndingSession;
    private boolean applicationConnected;
    private boolean applicationWasConnected;

    public CastSessionImpl(CastOptions options, IObjectWrapper session, ICastConnectionController controller) throws RemoteException {
        this.session = ObjectWrapper.unwrapTyped(session, SessionImpl.class);
        if (this.session == null) throw new RemoteException("Not a session of this module");
        this.controller = controller;
        this.receiverApplicationId = options.getReceiverApplicationId();
        this.launchOptions = options.getLaunchOptions() != null ? options.getLaunchOptions() : new LaunchOptions();
        this.stopReceiverApplicationWhenEndingSession = options.getStopReceiverApplicationWhenEndingSession();
    }

    @Override
    public void onConnected(Bundle routeInfoExtra) throws RemoteException {
        if (!session.isActive()) {
            // The session was ended while the client was still connecting
            closeConnection(CastStatusCodes.CANCELED);
        } else if (session.isSuspended() && applicationWasConnected) {
            if (routeInfoExtra != null && routeInfoExtra.getBoolean(EXTRA_APP_NO_LONGER_RUNNING)) {
                closeConnection(CastStatusCodes.SUCCESS);
                session.notifySessionEnded(CastStatusCodes.SUCCESS);
            } else {
                applicationConnected = true;
                session.notifySessionResumed(true);
            }
        } else if (TextUtils.isEmpty(session.getSessionId())) {
            // Depending on LaunchOptions.relaunchIfRunning, this joins the receiver application if it is running already
            controller.launchApplication(receiverApplicationId, launchOptions);
        } else {
            // Must not be launched if it isn't running anymore
            controller.joinApplication(receiverApplicationId, session.getSessionId());
        }
    }

    @Override
    public void onConnectionSuspended(int reason) {
        // The client keeps trying to connect again, which ends in either onConnected() or onConnectionFailed()
        applicationConnected = false;
        session.notifySessionSuspended(reason);
    }

    @Override
    public void onConnectionFailed(ConnectionResult connectionResult) {
        if (session.isDisconnected()) return;
        int error = connectionResult != null ? connectionResult.getErrorCode() : CastStatusCodes.UNKNOWN_ERROR;
        boolean wasConnected = session.isConnected() || session.isSuspended() || session.isDisconnecting();
        closeConnection(error);
        if (wasConnected) {
            session.notifySessionEnded(error);
        } else if (session.isResuming()) {
            session.notifyFailedToResumeSession(error);
        } else {
            session.notifyFailedToStartSession(error);
        }
    }

    @Override
    public void onApplicationConnectionSuccess(ApplicationMetadata applicationMetadata, String applicationStatus, String sessionId, boolean wasLaunched) {
        if (!session.isActive()) {
            // The session was ended while the receiver application was still being launched
            closeConnection(CastStatusCodes.CANCELED);
            return;
        }
        applicationConnected = true;
        applicationWasConnected = true;
        session.onApplicationConnectionSuccess(applicationMetadata, applicationStatus, sessionId, wasLaunched);
    }

    @Override
    public void onApplicationConnectionFailure(int statusCode) {
        closeConnection(statusCode);
        session.onApplicationConnectionFailure(statusCode);
    }

    @Override
    public void disconnectFromDevice(boolean stopApplication, int reason) {
        String sessionId = session.getSessionId();
        if (applicationConnected && sessionId != null && (stopApplication || stopReceiverApplicationWhenEndingSession)) {
            try {
                controller.stopApplication(sessionId);
            } catch (RemoteException e) {
                Log.w(TAG, "Failed calling stopApplication", e);
            }
        }
        closeConnection(reason);
    }

    @Override
    public void setStopReceiverApplicationWhenEndingSession(boolean stopReceiverApplicationWhenEndingSession) {
        this.stopReceiverApplicationWhenEndingSession = stopReceiverApplicationWhenEndingSession;
    }

    private void closeConnection(int reason) {
        applicationConnected = false;
        try {
            controller.closeConnection(session.getEndReason(reason));
        } catch (RemoteException e) {
            Log.w(TAG, "Failed calling closeConnection", e);
        }
    }
}
