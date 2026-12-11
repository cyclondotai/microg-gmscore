package com.google.android.gms.cast_mirroring.internal;

import android.app.PendingIntent;
import com.google.android.gms.cast_mirroring.internal.ICastMirroringCallbacks;
import com.google.android.gms.cast_mirroring.internal.ICastMirroringSessionCallbacks;
import com.google.android.gms.common.api.ApiMetadata;

// Google Play Services answers transactions 1, 2, 3, 7 and 8 with an UnsupportedOperationException.
interface ICastMirroringService {
    oneway void startMirroring(ICastMirroringCallbacks callbacks, ICastMirroringSessionCallbacks sessionCallbacks, String deviceId, in PendingIntent contentIntent, in ApiMetadata metadata) = 3;
    oneway void stopMirroring(ICastMirroringCallbacks callbacks, in ApiMetadata metadata) = 4;
    oneway void isMirroring(ICastMirroringCallbacks callbacks, in ApiMetadata metadata) = 5;
}
