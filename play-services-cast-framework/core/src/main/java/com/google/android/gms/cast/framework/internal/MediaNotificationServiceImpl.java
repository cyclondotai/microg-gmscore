/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.cast.framework.internal;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.app.TaskStackBuilder;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.IBinder;
import android.text.TextUtils;
import android.util.Log;

import androidx.annotation.Nullable;

import com.google.android.gms.cast.framework.media.CastMediaOptions;
import com.google.android.gms.cast.framework.media.IMediaNotificationService;
import com.google.android.gms.cast.framework.media.NotificationOptions;

/**
 * Clients from 19.0.0 build the media notification on their own. Like Google Play Services, this takes care of the
 * notification of older clients without posting one itself.
 */
public class MediaNotificationServiceImpl extends IMediaNotificationService.Stub {
    private static final String TAG = MediaNotificationServiceImpl.class.getSimpleName();
    private static final String ACTION_UPDATE_NOTIFICATION = "com.google.android.gms.cast.framework.action.UPDATE_NOTIFICATION";
    static final String CHANNEL_ID = "cast_media_notification";
    // Not translated by Google Play Services and clients either
    private static final String CHANNEL_NAME = "Cast";
    static final int NOTIFICATION_ID = 1;
    private static final int REQUEST_CODE = 1;

    private final Service service;
    @Nullable
    private final CastContextImpl castContext;
    /**
     * The activity to be opened by the notification.
     */
    @Nullable
    private final ComponentName targetActivity;
    private boolean receiverRegistered = false;

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            openTargetActivity();
        }
    };

    MediaNotificationServiceImpl(Service service, @Nullable CastContextImpl castContext, @Nullable CastMediaOptions options) {
        this.service = service;
        this.castContext = castContext;
        NotificationOptions notificationOptions = options != null ? options.getNotificationOptions() : null;
        String className = notificationOptions != null ? notificationOptions.getTargetActivityClassName() : null;
        this.targetActivity = !TextUtils.isEmpty(className) ? new ComponentName(service.getPackageName(), className) : null;
    }

    @Override
    public void onCreate() {
        if (targetActivity != null) {
            IntentFilter filter = new IntentFilter(targetActivity.flattenToString());
            if (Build.VERSION.SDK_INT >= 33) {
                service.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                service.registerReceiver(receiver, filter);
            }
            receiverRegistered = true;
        }
        NotificationManager notificationManager = getNotificationManager();
        if (Build.VERSION.SDK_INT >= 26 && notificationManager != null) {
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW);
            channel.setShowBadge(false);
            channel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            notificationManager.createNotificationChannel(channel);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_UPDATE_NOTIFICATION.equals(intent.getAction())) service.stopForeground(true);
        return Service.START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        if (receiverRegistered) {
            receiverRegistered = false;
            service.unregisterReceiver(receiver);
        }
        NotificationManager notificationManager = getNotificationManager();
        if (notificationManager != null) notificationManager.cancel(NOTIFICATION_ID);
    }

    private void openTargetActivity() {
        Intent intent = new Intent().setComponent(targetActivity);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        try {
            PendingIntent pendingIntent;
            if (castContext != null && castContext.isApplicationVisible()) {
                intent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                pendingIntent = PendingIntent.getActivity(service, REQUEST_CODE, intent, flags);
            } else {
                pendingIntent = TaskStackBuilder.create(service).addNextIntentWithParentStack(intent).getPendingIntent(REQUEST_CODE, flags);
            }
            pendingIntent.send(service, REQUEST_CODE, new Intent().setFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (PendingIntent.CanceledException | IllegalArgumentException e) {
            Log.w(TAG, "Failed to open " + targetActivity, e);
        }
    }

    @Nullable
    private NotificationManager getNotificationManager() {
        return (NotificationManager) service.getSystemService(Context.NOTIFICATION_SERVICE);
    }
}
