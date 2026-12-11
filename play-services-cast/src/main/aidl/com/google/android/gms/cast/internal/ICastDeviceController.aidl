package com.google.android.gms.cast.internal;

import com.google.android.gms.cast.EqualizerSettings;
import com.google.android.gms.cast.JoinOptions;
import com.google.android.gms.cast.LaunchOptions;
import com.google.android.gms.cast.internal.IBundleCallback;
import com.google.android.gms.cast.internal.ICastDeviceControllerListener;
import com.google.android.gms.common.api.ApiMetadata;

/**
 * Transactions used by play-services-cast 19.0.0 to 23.0.0. Only recent clients send the ApiMetadata that ends each call, it
 * is null for all others.
 */
interface ICastDeviceController {
    oneway void disconnect(in ApiMetadata apiMetadata) = 0;
    oneway void launchApplicationLegacy(String applicationId, boolean relaunchIfRunning, in ApiMetadata apiMetadata) = 1;
    oneway void joinApplicationLegacy(String applicationId, String sessionId, in ApiMetadata apiMetadata) = 2;
    oneway void leaveApplication(in ApiMetadata apiMetadata) = 3;
    oneway void stopApplication(String sessionId, in ApiMetadata apiMetadata) = 4;
    oneway void requestStatus(in ApiMetadata apiMetadata) = 5;
    // originalVolume and originalMute are what the client last knew, so that a conflicting change can be detected
    oneway void setVolume(double volume, double originalVolume, boolean originalMute, in ApiMetadata apiMetadata) = 6;
    oneway void setMute(boolean mute, double originalVolume, boolean originalMute, in ApiMetadata apiMetadata) = 7;
    oneway void sendMessage(String namespace, String message, long requestId, in ApiMetadata apiMetadata) = 8;
    oneway void sendBinaryMessage(String namespace, in byte[] message, long requestId, in ApiMetadata apiMetadata) = 9;
    oneway void registerNamespace(String namespace, in ApiMetadata apiMetadata) = 10;
    oneway void unregisterNamespace(String namespace, in ApiMetadata apiMetadata) = 11;
    oneway void launchApplication(String applicationId, in LaunchOptions launchOptions, in ApiMetadata apiMetadata) = 12;
    oneway void joinApplication(String applicationId, String sessionId, in JoinOptions joinOptions, in ApiMetadata apiMetadata) = 13;
    // Last used by play-services-cast 19
    oneway void sendMessageToTransport(String namespace, String message, long requestId, String transportId, in ApiMetadata apiMetadata) = 14;
    oneway void setEqualizerSettings(in EqualizerSettings equalizerSettings, in ApiMetadata apiMetadata) = 15;
    // Clients that bind without a listener in the service request extras register the listener first and then connect
    oneway void connect(in ApiMetadata apiMetadata) = 16;
    oneway void registerListener(ICastDeviceControllerListener listener, in ApiMetadata apiMetadata) = 17;
    oneway void unregisterListener(in ApiMetadata apiMetadata) = 18;
    oneway void getBundle(IBundleCallback callback, in String[] keys, in ApiMetadata apiMetadata) = 19;
}
