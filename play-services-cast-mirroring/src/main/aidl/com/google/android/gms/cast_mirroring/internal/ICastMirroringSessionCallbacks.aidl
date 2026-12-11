package com.google.android.gms.cast_mirroring.internal;

interface ICastMirroringSessionCallbacks {
    oneway void onEnded(int statusCode) = 0;
}
