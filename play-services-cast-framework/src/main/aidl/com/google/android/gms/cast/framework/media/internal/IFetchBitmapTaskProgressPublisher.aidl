package com.google.android.gms.cast.framework.media.internal;

interface IFetchBitmapTaskProgressPublisher {
    void publishProgress(long bytesRead, long bytesTotal) = 0;
    int getSupportedVersion() = 1;
}
