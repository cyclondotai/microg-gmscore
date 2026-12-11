package com.google.android.gms.cast.framework.media;

import com.google.android.gms.cast.framework.media.NotificationAction;
import com.google.android.gms.dynamic.IObjectWrapper;

interface INotificationActionsProvider {
    int getSupportedVersion() = 0;
    IObjectWrapper getWrappedThis() = 1;
    List<NotificationAction> getNotificationActions() = 2;
    int[] getCompactViewActionIndices() = 3;
}
