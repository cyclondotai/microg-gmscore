/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.cast.framework.internal;

import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.NetworkInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import com.google.android.gms.cast.framework.IReconnectionService;
import com.google.android.gms.dynamic.IObjectWrapper;
import com.google.android.gms.dynamic.ObjectWrapper;

/**
 * The client runs its {@code ReconnectionService} while media is playing in a session. If its process dies or the session
 * gets lost, the session is resumed
 * <ul>
 * <li>as the system starts the service again</li>
 * <li>when the screen is turned on</li>
 * <li>when the device gets connected to Wi-Fi</li>
 * </ul>
 */
public class ReconnectionServiceImpl extends IReconnectionService.Stub {
    // The media is probably not over at the very end of the expected time
    private static final long REMAINING_TIME_MARGIN_MS = 1000;

    private final Service service;
    private final SessionManagerImpl sessionManager;
    private final DiscoveryManagerImpl discoveryManager;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable onMediaEnd = this::stopOnceMediaEnded;
    private boolean wifiConnected = true;
    private boolean receiversRegistered = false;

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_SCREEN_ON.equals(intent.getAction())) reconnect();
        }
    };

    private final BroadcastReceiver wifiReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (!WifiManager.NETWORK_STATE_CHANGED_ACTION.equals(intent.getAction())) return;
            NetworkInfo networkInfo = intent.getParcelableExtra(WifiManager.EXTRA_NETWORK_INFO);
            if (networkInfo == null) return;
            boolean wasConnected = wifiConnected;
            wifiConnected = networkInfo.isConnected();
            if (wifiConnected && !wasConnected) reconnect();
        }
    };

    ReconnectionServiceImpl(Service service, SessionManagerImpl sessionManager, DiscoveryManagerImpl discoveryManager) {
        this.service = service;
        this.sessionManager = sessionManager;
        this.discoveryManager = discoveryManager;
    }

    @Override
    public void onCreate() {
        if (!hasSession()) {
            discoveryManager.startDiscovery();
            sessionManager.resumeSavedSession(SessionManagerImpl.RESUME_TIMEOUT_MS);
        }
        registerReceiver(screenReceiver, Intent.ACTION_SCREEN_ON);
        registerReceiver(wifiReceiver, WifiManager.NETWORK_STATE_CHANGED_ACTION);
        receiversRegistered = true;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        stopOnceMediaEnded();
        return Service.START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacks(onMediaEnd);
        if (!receiversRegistered) return;
        receiversRegistered = false;
        service.unregisterReceiver(screenReceiver);
        service.unregisterReceiver(wifiReceiver);
    }

    @Override
    public IObjectWrapper getWrappedThis() {
        return ObjectWrapper.wrap(this);
    }

    private void reconnect() {
        if (!isScreenOn() || !wifiConnected || hasSession()) return;
        discoveryManager.startDiscovery();
        sessionManager.resumeSavedSession(SessionManagerImpl.RESUME_TIMEOUT_MS);
    }

    private boolean isScreenOn() {
        PowerManager powerManager = (PowerManager) service.getSystemService(Context.POWER_SERVICE);
        if (powerManager == null) return false;
        return Build.VERSION.SDK_INT >= 20 ? powerManager.isInteractive() : powerManager.isScreenOn();
    }

    private boolean hasSession() {
        SessionImpl session = sessionManager.getCurrentSession();
        return session != null && session.isActive();
    }

    private void stopOnceMediaEnded() {
        handler.removeCallbacks(onMediaEnd);
        SessionImpl session = sessionManager.getCurrentSession();
        long remainingTimeMs = session != null ? session.getRemainingTimeMs() : 0;
        if (remainingTimeMs > 0) {
            handler.postDelayed(onMediaEnd, Math.min(remainingTimeMs, Integer.MAX_VALUE) + REMAINING_TIME_MARGIN_MS);
        } else {
            service.stopSelf();
        }
    }

    private void registerReceiver(BroadcastReceiver receiver, String action) {
        IntentFilter filter = new IntentFilter(action);
        if (Build.VERSION.SDK_INT >= 33) {
            service.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            service.registerReceiver(receiver, filter);
        }
    }
}
