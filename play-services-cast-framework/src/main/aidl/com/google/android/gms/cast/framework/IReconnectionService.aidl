package com.google.android.gms.cast.framework;

import com.google.android.gms.dynamic.IObjectWrapper;

interface IReconnectionService {
    void onCreate() = 0;
    int onStartCommand(in Intent intent, int flags, int startId) = 1;
    IBinder onBind(in Intent intent) = 2;
    void onDestroy() = 3;
    IObjectWrapper getWrappedThis() = 4;
}
