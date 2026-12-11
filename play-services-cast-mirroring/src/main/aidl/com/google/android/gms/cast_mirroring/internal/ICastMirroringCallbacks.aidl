package com.google.android.gms.cast_mirroring.internal;

import com.google.android.gms.cast.CastDevice;
import com.google.android.gms.common.api.ApiMetadata;

interface ICastMirroringCallbacks {
    oneway void onStarted(in ApiMetadata metadata) = 0;
    oneway void onError(int statusCode, in ApiMetadata metadata) = 1;
    oneway void onStopped(in ApiMetadata metadata) = 2;
    oneway void onMirroring(in CastDevice device, in ApiMetadata metadata) = 3;
}
