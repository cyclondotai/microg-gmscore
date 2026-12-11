/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.cast.framework.internal;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.AsyncTask;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.Nullable;

import com.google.android.gms.cast.framework.media.internal.IFetchBitmapTask;
import com.google.android.gms.cast.framework.media.internal.IFetchBitmapTaskProgressPublisher;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Downloads an image for the client, e.g. the artwork of the media that is playing. It is called in the background by an
 * {@link AsyncTask} of the client.
 */
public class FetchBitmapTaskImpl extends IFetchBitmapTask.Stub {
    private static final String TAG = FetchBitmapTaskImpl.class.getSimpleName();

    private static final int CONNECT_TIMEOUT_MS = 10000;
    private static final int READ_TIMEOUT_MS = 10000;
    /**
     * No attempt is made after this.
     */
    private static final long TOTAL_TIMEOUT_MS = 30000;
    /**
     * Limits the download if the client doesn't. Actually, it does: 2 MB in all versions.
     */
    private static final long MAX_BYTES = 16 * 1024 * 1024;
    private static final int MAX_REDIRECTS = 5;
    private static final int UNLIMITED = -1;

    private final AsyncTask<?, ?, ?> task;
    @Nullable
    private final IFetchBitmapTaskProgressPublisher progressPublisher;
    private final int width;
    private final int height;
    private final boolean exactSize;
    private final long maxBytes;
    private final int maxRetries;
    private final int retryDelayMs;
    private final int maxRetryDelayMs;

    /**
     * @param width     the width the image is needed in, or 0 if it's needed as it is
     * @param exactSize whether the image must be scaled to the width and height, otherwise it may be larger
     */
    FetchBitmapTaskImpl(AsyncTask<?, ?, ?> task, @Nullable IFetchBitmapTaskProgressPublisher progressPublisher, int width, int height, boolean exactSize, long maxBytes, int maxRetries, int retryDelayMs, int maxRetryDelayMs) {
        this.task = task;
        this.progressPublisher = progressPublisher;
        this.width = width;
        this.height = height;
        this.exactSize = exactSize;
        this.maxBytes = maxBytes == UNLIMITED ? MAX_BYTES : Math.min(maxBytes, MAX_BYTES);
        this.maxRetries = maxRetries;
        this.retryDelayMs = Math.max(retryDelayMs, 1);
        this.maxRetryDelayMs = Math.max(maxRetryDelayMs, 1);
    }

    @Override
    public Bitmap doFetch(Uri uri) {
        if (uri == null) return null;
        try {
            byte[] data = download(new URL(uri.toString()));
            return data != null ? decode(data) : null;
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            // The client must not crash because of an image
            Log.w(TAG, "Failed to fetch image", e);
            return null;
        }
    }

    @Nullable
    private byte[] download(URL url) throws IOException {
        long deadline = SystemClock.elapsedRealtime() + TOTAL_TIMEOUT_MS;
        long delay = retryDelayMs;
        for (int attempt = 0; !task.isCancelled(); attempt++) {
            try {
                return downloadOnce(url, deadline);
            } catch (PermanentException e) {
                throw e;
            } catch (IOException e) {
                if (maxRetries != UNLIMITED && attempt >= maxRetries) throw e;
                if (SystemClock.elapsedRealtime() + delay > deadline) throw e;
            }
            try {
                Thread.sleep(delay);
            } catch (InterruptedException e) {
                // This is how the task is cancelled
                Thread.currentThread().interrupt();
                return null;
            }
            delay = Math.min(delay * 2, maxRetryDelayMs);
        }
        return null;
    }

    @Nullable
    private byte[] downloadOnce(URL url, long deadline) throws IOException {
        for (int redirects = 0; redirects <= MAX_REDIRECTS; redirects++) {
            if (SystemClock.elapsedRealtime() > deadline) throw new IOException("Timed out");
            if (!"http".equals(url.getProtocol()) && !"https".equals(url.getProtocol())) {
                throw new PermanentException("Unsupported protocol " + url.getProtocol());
            }
            HttpURLConnection connection = (HttpURLConnection) url.openConnection();
            try {
                long remainingMs = Math.max(1L, deadline - SystemClock.elapsedRealtime());
                connection.setConnectTimeout((int) Math.min(CONNECT_TIMEOUT_MS, remainingMs));
                connection.setReadTimeout((int) Math.min(READ_TIMEOUT_MS, remainingMs));
                // Redirects from http to https are not followed otherwise
                connection.setInstanceFollowRedirects(false);
                int responseCode = connection.getResponseCode();
                if (responseCode == HttpURLConnection.HTTP_OK) {
                    return readBody(connection, deadline);
                } else if (responseCode / 100 == 3 && connection.getHeaderField("Location") != null) {
                    url = new URL(url, connection.getHeaderField("Location"));
                } else if (responseCode / 100 == 5) {
                    throw new IOException("Response code " + responseCode);
                } else {
                    throw new PermanentException("Response code " + responseCode);
                }
            } finally {
                connection.disconnect();
            }
        }
        throw new PermanentException("Too many redirects");
    }

    @Nullable
    private byte[] readBody(HttpURLConnection connection, long deadline) throws IOException {
        int contentLength = connection.getContentLength();
        if (contentLength > maxBytes) throw new PermanentException("Image has " + contentLength + " bytes");
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        byte[] buffer = new byte[16384];
        try (InputStream stream = connection.getInputStream()) {
            int count;
            while ((count = stream.read(buffer)) != -1) {
                if (task.isCancelled()) return null;
                if (SystemClock.elapsedRealtime() > deadline) throw new IOException("Timed out");
                body.write(buffer, 0, count);
                if (body.size() > maxBytes) throw new PermanentException("Image has more than " + maxBytes + " bytes");
                publishProgress(body.size(), contentLength);
            }
        }
        return body.toByteArray();
    }

    private void publishProgress(long bytesRead, long bytesTotal) {
        if (progressPublisher == null) return;
        try {
            progressPublisher.publishProgress(bytesRead, bytesTotal);
        } catch (RemoteException e) {
            Log.w(TAG, "Failed calling publishProgress", e);
        }
    }

    @Nullable
    private Bitmap decode(byte[] data) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        boolean scale = width > 0 && height > 0;
        if (scale) {
            options.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, options);
            options.inJustDecodeBounds = false;
            options.inSampleSize = getSampleSize(options.outWidth, options.outHeight);
        }
        Bitmap bitmap = BitmapFactory.decodeByteArray(data, 0, data.length, options);
        if (bitmap != null && scale && exactSize && (bitmap.getWidth() != width || bitmap.getHeight() != height)) {
            return Bitmap.createScaledBitmap(bitmap, width, height, true);
        }
        return bitmap;
    }

    /**
     * The image remains at least as large as needed.
     */
    private int getSampleSize(int imageWidth, int imageHeight) {
        int sampleSize = 1;
        while (imageWidth / (sampleSize * 2) >= width && imageHeight / (sampleSize * 2) >= height) {
            sampleSize *= 2;
        }
        return sampleSize;
    }

    /**
     * Trying again won't help.
     */
    private static class PermanentException extends IOException {
        PermanentException(String message) {
            super(message);
        }
    }
}
