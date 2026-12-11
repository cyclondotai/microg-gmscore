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

import android.app.Service;
import android.content.Context;
import android.content.res.Resources;
import android.os.AsyncTask;
import android.os.RemoteException;

import androidx.annotation.Keep;

import com.google.android.gms.cast.framework.CastOptions;
import com.google.android.gms.cast.framework.ICastConnectionController;
import com.google.android.gms.cast.framework.ICastContext;
import com.google.android.gms.cast.framework.ICastSession;
import com.google.android.gms.cast.framework.IReconnectionService;
import com.google.android.gms.cast.framework.ISession;
import com.google.android.gms.cast.framework.ISessionProxy;
import com.google.android.gms.cast.framework.media.CastMediaOptions;
import com.google.android.gms.cast.framework.media.IMediaNotificationService;
import com.google.android.gms.cast.framework.media.internal.IFetchBitmapTask;
import com.google.android.gms.cast.framework.media.internal.IFetchBitmapTaskProgressPublisher;
import com.google.android.gms.dynamic.IObjectWrapper;
import com.google.android.gms.dynamic.ObjectWrapper;
import com.google.android.gms.dynamite.descriptors.com.google.android.gms.cast.framework.dynamite.ModuleDescriptor;

import java.util.Map;

/**
 * Runs in the process of the client: Contexts and {@link Resources} are those of the client, so resources of this app are
 * not accessible. Any {@link RuntimeException} crashes the client.
 */
@Keep
public class CastDynamiteModuleImpl extends ICastDynamiteModule.Stub {
    /**
     * Clients use newer transactions only if the module has the version they were added in.
     */
    static final int VERSION = ModuleDescriptor.MODULE_VERSION;

    @Override
    public ICastContext newCastContextImpl(IObjectWrapper context, CastOptions options, IMediaRouter router, Map sessionProviders) throws RemoteException {
        CastContextImpl castContext = new CastContextImpl(context, options, router, sessionProviders);
        castContext.start();
        return castContext;
    }

    @Override
    public ISession newSessionImpl(String category, String sessionId, ISessionProxy proxy) throws RemoteException {
        return new SessionImpl(category, sessionId, proxy);
    }

    @Override
    public ICastSession newCastSessionImpl(CastOptions options, IObjectWrapper session, ICastConnectionController controller) throws RemoteException {
        return new CastSessionImpl(options, session, controller);
    }

    @Override
    public IMediaNotificationService newMediaNotificationServiceImpl(IObjectWrapper service, IObjectWrapper castContext, IObjectWrapper resources, CastMediaOptions options) throws RemoteException {
        return new MediaNotificationServiceImpl(required(service, Service.class), ObjectWrapper.unwrapTyped(castContext, CastContextImpl.class), options);
    }

    @Override
    public IReconnectionService newReconnectionServiceImpl(IObjectWrapper service, IObjectWrapper sessionManager, IObjectWrapper discoveryManager) throws RemoteException {
        return new ReconnectionServiceImpl(required(service, Service.class), required(sessionManager, SessionManagerImpl.class), required(discoveryManager, DiscoveryManagerImpl.class));
    }

    @Override
    public IFetchBitmapTask newFetchBitmapTaskImpl(IObjectWrapper asyncTask, IFetchBitmapTaskProgressPublisher progressPublisher, int width, int height, boolean exactSize, long maxBytes, int maxRetries, int retryDelayMs, int maxRetryDelayMs) throws RemoteException {
        return new FetchBitmapTaskImpl(required(asyncTask, AsyncTask.class), progressPublisher, width, height, exactSize, maxBytes, maxRetries, retryDelayMs, maxRetryDelayMs);
    }

    @Override
    public IFetchBitmapTask newFetchBitmapTaskImplV2(IObjectWrapper context, IObjectWrapper asyncTask, IFetchBitmapTaskProgressPublisher progressPublisher, int width, int height, boolean exactSize, long maxBytes, int maxRetries, int retryDelayMs, int maxRetryDelayMs) throws RemoteException {
        // The context would be used to share the HTTP stack of the client
        return newFetchBitmapTaskImpl(asyncTask, progressPublisher, width, height, exactSize, maxBytes, maxRetries, retryDelayMs, maxRetryDelayMs);
    }

    @Override
    public int getVersion() {
        return VERSION;
    }

    private static <T> T required(IObjectWrapper wrapper, Class<T> clazz) throws RemoteException {
        T value = ObjectWrapper.unwrapTyped(wrapper, clazz);
        if (value == null) throw new RemoteException("Missing " + clazz.getSimpleName());
        return value;
    }
}
