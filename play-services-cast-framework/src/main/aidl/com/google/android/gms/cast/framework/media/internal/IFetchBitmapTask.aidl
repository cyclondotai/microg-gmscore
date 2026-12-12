package com.google.android.gms.cast.framework.media.internal;

interface IFetchBitmapTask {
    // Google Play Services has transactions 2 to 6 as well, no client uses them
    Bitmap doFetch(in Uri uri) = 0;
}
