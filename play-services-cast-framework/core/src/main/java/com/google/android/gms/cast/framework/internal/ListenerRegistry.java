/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.cast.framework.internal;

import android.os.IInterface;
import android.os.RemoteException;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.gms.dynamic.IObjectWrapper;
import com.google.android.gms.dynamic.ObjectWrapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The listeners a client added for one kind of event.
 * <p>
 * The Cast SDK wraps a listener of the app in a new binder for every call that adds or removes it, so a binder doesn't
 * tell which listener it is for. The listener of the app does, and is accessible because the module runs in its process.
 */
final class ListenerRegistry<T extends IInterface> {
    private static final String TAG = "CastListenerRegistry";

    interface Unwrapper<T> {
        IObjectWrapper getWrapped(T listener) throws RemoteException;
    }

    interface Call<T> {
        void invoke(T listener) throws RemoteException;
    }

    private final Unwrapper<T> unwrapper;
    private final Map<Object, T> listeners = new LinkedHashMap<>();

    ListenerRegistry(Unwrapper<T> unwrapper) {
        this.unwrapper = unwrapper;
    }

    void add(@Nullable T listener) {
        if (listener == null) return;
        Object key = keyOf(listener);
        synchronized (listeners) {
            listeners.put(key, listener);
        }
    }

    void remove(@Nullable T listener) {
        if (listener == null) return;
        Object key = keyOf(listener);
        synchronized (listeners) {
            listeners.remove(key);
        }
    }

    void clear() {
        synchronized (listeners) {
            listeners.clear();
        }
    }

    int size() {
        synchronized (listeners) {
            return listeners.size();
        }
    }

    /**
     * Calls all listeners in the order they were added. A listener may add and remove listeners: One that was removed is
     * not called anymore, one that was added is only called the next time.
     */
    void forEach(String event, Call<T> call) {
        List<Map.Entry<Object, T>> snapshot;
        synchronized (listeners) {
            snapshot = new ArrayList<>(listeners.entrySet());
        }
        for (Map.Entry<Object, T> entry : snapshot) {
            T listener = entry.getValue();
            synchronized (listeners) {
                if (listeners.get(entry.getKey()) != listener) continue;
            }
            try {
                call.invoke(listener);
            } catch (RemoteException e) {
                Log.w(TAG, "Failed calling " + event, e);
            }
        }
    }

    @NonNull
    private Object keyOf(T listener) {
        try {
            Object wrapped = ObjectWrapper.unwrap(unwrapper.getWrapped(listener));
            if (wrapped != null) return wrapped;
        } catch (RemoteException | IllegalArgumentException e) {
            Log.w(TAG, "Listener can not be unwrapped", e);
        }
        return listener.asBinder();
    }
}
