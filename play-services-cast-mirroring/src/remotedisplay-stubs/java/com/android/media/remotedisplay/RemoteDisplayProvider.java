/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.media.remotedisplay;

import android.content.Context;
import android.os.Binder;
import android.os.IBinder;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/** Stands in for the class in the system's library com.android.media.remotedisplay. It only does what tests need. */
public abstract class RemoteDisplayProvider {
    public static final String SERVICE_INTERFACE = "com.android.media.remotedisplay.RemoteDisplayProvider";
    public static final int DISCOVERY_MODE_NONE = 0;
    public static final int DISCOVERY_MODE_PASSIVE = 1;
    public static final int DISCOVERY_MODE_ACTIVE = 2;

    private final Context context;
    private final Binder binder = new Binder();
    private final List<RemoteDisplay> displays = new ArrayList<>();
    private int discoveryMode = DISCOVERY_MODE_NONE;

    public RemoteDisplayProvider(Context context) {
        this.context = context;
    }

    public final Context getContext() {
        return context;
    }

    public IBinder getBinder() {
        return binder;
    }

    public int getDiscoveryMode() {
        return discoveryMode;
    }

    /** Not in the system's library: what the system does to change the mode. */
    public void setDiscoveryModeForTest(int mode) {
        discoveryMode = mode;
        onDiscoveryModeChanged(mode);
    }

    public void onDiscoveryModeChanged(int mode) {
    }

    public void onConnect(RemoteDisplay display) {
    }

    public void onDisconnect(RemoteDisplay display) {
    }

    public Collection<RemoteDisplay> getDisplays() {
        return displays;
    }

    public RemoteDisplay findRemoteDisplay(String id) {
        for (RemoteDisplay display : displays) {
            if (display.getId().equals(id)) return display;
        }
        return null;
    }

    public void addDisplay(RemoteDisplay display) {
        if (displays.contains(display)) throw new IllegalArgumentException();
        displays.add(display);
    }

    public void updateDisplay(RemoteDisplay display) {
        if (!displays.contains(display)) throw new IllegalArgumentException();
    }

    public void removeDisplay(RemoteDisplay display) {
        if (!displays.remove(display)) throw new IllegalArgumentException();
    }
}
