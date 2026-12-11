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

import android.app.Application;
import android.content.Context;
import android.os.Bundle;
import android.os.RemoteException;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.mediarouter.media.MediaRouteSelector;

import com.google.android.gms.cast.framework.CastOptions;
import com.google.android.gms.cast.framework.IAppVisibilityListener;
import com.google.android.gms.cast.framework.ICastContext;
import com.google.android.gms.cast.framework.ISessionProvider;
import com.google.android.gms.dynamic.IObjectWrapper;
import com.google.android.gms.dynamic.ObjectWrapper;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Created once per process of the client, possibly on a background thread. Otherwise only used on the main thread.
 */
public class CastContextImpl extends ICastContext.Stub {
    private static final String TAG = CastContextImpl.class.getSimpleName();

    private final Context context;
    private final CastOptions options;
    private final IMediaRouter router;
    private final SessionManagerImpl sessionManager;
    private final DiscoveryManagerImpl discoveryManager;
    private final ListenerRegistry<IAppVisibilityListener> visibilityListeners = new ListenerRegistry<>(IAppVisibilityListener::getThisObject);
    @Nullable
    private final AppVisibilityDetector visibilityDetector;

    private String receiverApplicationId;
    private SessionProviders sessionProviders;

    /**
     * @param sessionProviders the {@link ISessionProvider}s of the client by the category of the routes they are for
     */
    public CastContextImpl(IObjectWrapper context, CastOptions options, IMediaRouter router, Map<?, ?> sessionProviders) throws RemoteException {
        Context clientContext = ObjectWrapper.unwrapTyped(context, Context.class);
        if (clientContext == null || options == null || router == null) throw new RemoteException("Missing context, options or router");
        this.context = clientContext.getApplicationContext() != null ? clientContext.getApplicationContext() : clientContext;
        this.options = options;
        this.router = router;
        this.receiverApplicationId = options.getReceiverApplicationId();
        this.sessionProviders = new SessionProviders(sessionProviders);
        this.sessionManager = new SessionManagerImpl(this);
        this.discoveryManager = new DiscoveryManagerImpl(this);
        this.visibilityDetector = this.context instanceof Application ? new AppVisibilityDetector((Application) this.context, this::onVisibilityChanged) : null;
        registerRouterCallbacks();
    }

    /**
     * Starts watching the client app, as sessions are only discovered and resumed while it is in foreground.
     */
    void start() {
        if (visibilityDetector != null) {
            visibilityDetector.start();
        } else {
            Log.w(TAG, "The context has no application, can't tell whether it is visible");
        }
    }

    @Override
    public Bundle getMergedSelectorAsBundle() {
        return getMergedSelector().asBundle();
    }

    @Override
    public boolean isApplicationVisible() {
        return visibilityDetector != null && visibilityDetector.isVisible();
    }

    @Override
    public void addVisibilityChangeListener(IAppVisibilityListener listener) {
        visibilityListeners.add(listener);
    }

    @Override
    public void removeVisibilityChangeListener(IAppVisibilityListener listener) {
        visibilityListeners.remove(listener);
    }

    @Override
    public SessionManagerImpl getSessionManagerImpl() {
        return sessionManager;
    }

    @Override
    public DiscoveryManagerImpl getDiscoveryManagerImpl() {
        return discoveryManager;
    }

    @Override
    public void destroy() {
        if (visibilityDetector != null) visibilityDetector.stop();
        visibilityListeners.clear();
        discoveryManager.removeCallbacks();
    }

    @Override
    public void onActivityResumed(IObjectWrapper activity) {
        // Only known to ancient clients, AppVisibilityDetector is told by the system
    }

    @Override
    public void onActivityPaused(IObjectWrapper activity) {
    }

    @Override
    public IObjectWrapper getWrappedThis() {
        return ObjectWrapper.wrap(this);
    }

    @Override
    public void setReceiverApplicationId(String receiverApplicationId, Map sessionProvidersByCategory) {
        if (receiverApplicationId == null) receiverApplicationId = "";
        if (!receiverApplicationId.equals(this.receiverApplicationId)) {
            sessionManager.endCurrentSession(true, true, SessionManagerImpl.REASON_APPLICATION_ID_CHANGED);
        }
        this.receiverApplicationId = receiverApplicationId;
        this.sessionProviders = new SessionProviders(sessionProvidersByCategory);
        registerRouterCallbacks();
    }

    @Override
    public boolean hasActivityInRecents() {
        // Clients use this to decide whether their notification has to start an activity
        return isApplicationVisible();
    }

    @Override
    public int getSupportedVersion() {
        return CastDynamiteModuleImpl.VERSION;
    }

    @Override
    public void setCustomMediaRouteDialogFactorySetUp(boolean setUp) {
        // Only used for statistics
    }

    public Context getContext() {
        return context;
    }

    public CastOptions getOptions() {
        return options;
    }

    public IMediaRouter getRouter() {
        return router;
    }

    public MediaRouteSelector getMergedSelector() {
        return discoveryManager.getMergedSelector();
    }

    @NonNull
    SessionProviders getSessionProviders() {
        return sessionProviders;
    }

    /**
     * The session provider for sessions which are not started by selecting a route.
     */
    @Nullable
    ISessionProvider getDefaultSessionProvider() {
        return sessionProviders.findForApplication(receiverApplicationId, options.getSupportedNamespaces());
    }

    private void registerRouterCallbacks() {
        Map<String, MediaRouterCallbackImpl> callbacks = new LinkedHashMap<>();
        for (String category : sessionProviders.getCategories()) {
            callbacks.put(category, new MediaRouterCallbackImpl(sessionManager, sessionProviders.get(category)));
        }
        discoveryManager.setCallbacks(callbacks);
    }

    private void onVisibilityChanged(boolean visible) {
        if (visible) {
            discoveryManager.startDiscovery();
            sessionManager.resumeSavedSession(SessionManagerImpl.RESUME_TIMEOUT_MS);
            visibilityListeners.forEach("onAppEnteredForeground", IAppVisibilityListener::onAppEnteredForeground);
        } else {
            discoveryManager.stopDiscovery();
            visibilityListeners.forEach("onAppEnteredBackground", IAppVisibilityListener::onAppEnteredBackground);
        }
    }
}
