/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.cast.framework.internal;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.Application;
import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Tells whether the client app is in foreground. Changes are reported on the main thread.
 */
final class AppVisibilityDetector implements Application.ActivityLifecycleCallbacks {
    interface Listener {
        void onAppVisibilityChanged(boolean visible);
    }

    private final Application application;
    private final Listener listener;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable initialUpdate = this::update;
    private final Set<Activity> startedActivities = Collections.newSetFromMap(new WeakHashMap<>());
    @Nullable
    private volatile Boolean visible;

    AppVisibilityDetector(Application application, Listener listener) {
        this.application = application;
        this.listener = listener;
    }

    void start() {
        application.registerActivityLifecycleCallbacks(this);
        // Apps that get their CastContext asynchronously usually have all of their activities started by now
        handler.post(initialUpdate);
    }

    void stop() {
        application.unregisterActivityLifecycleCallbacks(this);
        handler.removeCallbacks(initialUpdate);
    }

    boolean isVisible() {
        return Boolean.TRUE.equals(visible);
    }

    @Override
    public void onActivityStarted(@NonNull Activity activity) {
        startedActivities.add(activity);
        update();
    }

    @Override
    public void onActivityStopped(@NonNull Activity activity) {
        startedActivities.remove(activity);
        update();
    }

    private void update() {
        // Activities that were started before we began to observe are only known to the system
        setVisible(!startedActivities.isEmpty() || isProcessInForeground());
    }

    private void setVisible(boolean visible) {
        Boolean previous = this.visible;
        if (previous != null && previous == visible) return;
        this.visible = visible;
        // Nothing to report if the app just remains where it is, in background
        if (previous != null || visible) listener.onAppVisibilityChanged(visible);
    }

    private boolean isProcessInForeground() {
        ActivityManager activityManager = (ActivityManager) application.getSystemService(Context.ACTIVITY_SERVICE);
        List<ActivityManager.RunningAppProcessInfo> processes = activityManager != null ? activityManager.getRunningAppProcesses() : null;
        if (processes == null) return false;
        String packageName = application.getPackageName();
        for (ActivityManager.RunningAppProcessInfo process : processes) {
            if (process.importance != ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND) continue;
            if (process.processName == null) continue;
            if (process.processName.equals(packageName) || process.processName.startsWith(packageName + ":")) return true;
        }
        return false;
    }

    @Override
    public void onActivityCreated(@NonNull Activity activity, @Nullable Bundle savedInstanceState) {
    }

    @Override
    public void onActivityResumed(@NonNull Activity activity) {
    }

    @Override
    public void onActivityPaused(@NonNull Activity activity) {
    }

    @Override
    public void onActivitySaveInstanceState(@NonNull Activity activity, @NonNull Bundle outState) {
    }

    @Override
    public void onActivityDestroyed(@NonNull Activity activity) {
    }
}
