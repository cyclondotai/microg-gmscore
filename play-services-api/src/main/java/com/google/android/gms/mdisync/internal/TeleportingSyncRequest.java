/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.mdisync.internal;

import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Parcelable;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.gms.common.internal.safeparcel.AbstractSafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelReader;
import com.google.android.gms.common.internal.safeparcel.SafeParcelWriter;

import org.microg.gms.common.Hide;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;

/**
 * Wire-compatible with stock GMS TeleportingSyncRequest (writes/reads a SafeParcelable wrapper
 * carrying SyncRequest at field 1 through an unlinked temp file descriptor).
 */
@Hide
public class TeleportingSyncRequest extends AbstractSafeParcelable {
    private static final int MAX_TELEPORT_BYTES = 16 * 1024 * 1024;

    @Nullable
    public final SyncRequest syncRequest;

    public TeleportingSyncRequest(@Nullable SyncRequest syncRequest) {
        this.syncRequest = syncRequest;
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        Parcel inner = Parcel.obtain();
        try {
            int header = SafeParcelWriter.writeObjectHeader(inner);
            SafeParcelWriter.write(inner, 1, syncRequest, flags, false);
            SafeParcelWriter.finishObjectHeader(inner, header);
            byte[] bytes = inner.marshall();

            File tempFile = File.createTempFile("teleporter", ".tmp", null);
            try (RandomAccessFile raf = new RandomAccessFile(tempFile, "rw")) {
                raf.write(bytes);
                raf.seek(0L);
                //noinspection ResultOfMethodCallIgnored
                tempFile.delete();
                dest.writeFileDescriptor(raf.getFD());
            }
        } catch (IOException e) {
            throw new IllegalStateException("Couldn't write SafeParcelable to unlinked file.", e);
        } finally {
            inner.recycle();
        }
    }

    public static final Parcelable.Creator<TeleportingSyncRequest> CREATOR = new Parcelable.Creator<TeleportingSyncRequest>() {
        @Override
        public TeleportingSyncRequest createFromParcel(Parcel parcel) {
            ParcelFileDescriptor pfd = parcel.readFileDescriptor();
            if (pfd == null) {
                return new TeleportingSyncRequest(null);
            }
            byte[] bytes;
            try {
                java.io.FileInputStream in = new java.io.FileInputStream(pfd.getFileDescriptor());
                bytes = readBounded(in, MAX_TELEPORT_BYTES);
            } catch (IOException e) {
                throw new IllegalStateException("Couldn't read from unlinked file.", e);
            } finally {
                try {
                    pfd.close();
                } catch (IOException ignored) {
                }
            }
            Parcel inner = Parcel.obtain();
            try {
                inner.unmarshall(bytes, 0, bytes.length);
                inner.setDataPosition(0);
                int end = SafeParcelReader.readObjectHeader(inner);
                SyncRequest req = null;
                while (inner.dataPosition() < end) {
                    int fieldHeader = SafeParcelReader.readHeader(inner);
                    if (SafeParcelReader.getFieldId(fieldHeader) == 1) {
                        req = SafeParcelReader.readParcelable(inner, fieldHeader, SyncRequest.CREATOR);
                    } else {
                        SafeParcelReader.skip(inner, fieldHeader);
                    }
                }
                return new TeleportingSyncRequest(req);
            } finally {
                inner.recycle();
            }
        }

        @Override
        public TeleportingSyncRequest[] newArray(int size) {
            return new TeleportingSyncRequest[size];
        }
    };

    private static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > maxBytes) {
                throw new IOException("TeleportingSyncRequest exceeds " + maxBytes + " bytes");
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }
}
