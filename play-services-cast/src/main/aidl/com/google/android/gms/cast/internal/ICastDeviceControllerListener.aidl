package com.google.android.gms.cast.internal;

import com.google.android.gms.cast.ApplicationMetadata;
import com.google.android.gms.cast.ApplicationStatus;
import com.google.android.gms.cast.CastDeviceStatus;

interface ICastDeviceControllerListener {
    oneway void onDisconnected(int reason) = 0;
    oneway void onApplicationConnectionSuccess(in ApplicationMetadata applicationMetadata, String applicationStatus, String sessionId, boolean wasLaunched) = 1;
    oneway void onApplicationConnectionFailure(int statusCode) = 2;
    // Ignored by all clients since play-services-cast 19
    oneway void onStatusReceived(String applicationStatus, double volume, boolean mute) = 3;
    oneway void onTextMessageReceived(String namespace, String message) = 4;
    oneway void onBinaryMessageReceived(String namespace, in byte[] data) = 5;
    // Response to leaveApplication() if it failed. Google Play Services only ever sends CastStatusCodes.INVALID_REQUEST
    oneway void onApplicationDisconnectFailed(int statusCode) = 6;
    // Response to stopApplication() if it failed
    oneway void onStopApplicationFailed(int statusCode) = 7;
    // Also the response to leaveApplication() and stopApplication() if they succeeded, the status code is 0 then
    oneway void onApplicationDisconnected(int statusCode) = 8;
    oneway void onSendMessageFailure(String response, long requestId, int statusCode) = 9;
    oneway void onSendMessageSuccess(String response, long requestId) = 10;
    oneway void onApplicationStatusChanged(in ApplicationStatus applicationStatus) = 11;
    oneway void onDeviceStatusChanged(in CastDeviceStatus deviceStatus) = 12;
    // Response to connect(): 0 once connected, clients give up on every other status code
    oneway void onConnectedWithResult(int statusCode) = 13;
    oneway void onConnectionSuspended(int reason) = 14;
}
