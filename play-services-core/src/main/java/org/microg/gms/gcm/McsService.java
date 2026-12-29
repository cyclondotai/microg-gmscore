// Modified by Cyclon in 2026: transport logs name message types and sizes only, never content; dumpsys prints the Google
// prompt route journal (useoxygen/cyclon#842).
/*
 * Copyright (C) 2013-2017 microG Project Team
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.microg.gms.gcm;

import android.annotation.SuppressLint;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.PermissionInfo;
import android.content.pm.ResolveInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Messenger;
import android.os.Parcelable;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.UserHandle;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.core.app.PendingIntentCompat;
import androidx.legacy.content.WakefulBroadcastReceiver;

import com.squareup.wire.Message;

import org.microg.gms.checkin.LastCheckinInfo;
import org.microg.gms.common.Constants;
import org.microg.gms.common.ForegroundServiceContext;
import org.microg.gms.common.ForegroundServiceInfo;
import org.microg.gms.common.PackageUtils;
import org.microg.gms.gcm.mcs.AppData;
import org.microg.gms.gcm.mcs.Close;
import org.microg.gms.gcm.mcs.DataMessageStanza;
import org.microg.gms.gcm.mcs.Extension;
import org.microg.gms.gcm.mcs.HeartbeatAck;
import org.microg.gms.gcm.mcs.HeartbeatPing;
import org.microg.gms.gcm.mcs.IqStanza;
import org.microg.gms.gcm.mcs.LoginRequest;
import org.microg.gms.gcm.mcs.LoginResponse;
import org.microg.gms.gcm.mcs.SelectiveAck;
import org.microg.gms.gcm.mcs.Setting;

import java.io.Closeable;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;

import okio.ByteString;

import static android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP;
import static android.os.Build.VERSION.SDK_INT;
import static org.microg.gms.common.PackageUtils.warnIfNotPersistentProcess;
import static org.microg.gms.gcm.ExtensionsKt.ACTION_GCM_CONNECTED;
import static org.microg.gms.gcm.GcmConstants.*;
import static org.microg.gms.gcm.McsConstants.*;

@ForegroundServiceInfo(value = "Cloud messaging", resName = "service_name_mcs", resPackage = "com.google.android.gms")
public class McsService extends Service implements Handler.Callback {
    private static final String TAG = "GmsGcmMcsSvc";

    public static final String SELF_CATEGORY = "com.google.android.gsf.gtalkservice";
    public static final String IDLE_NOTIFICATION = "IdleNotification";
    public static final String FROM_FIELD = "gcm@android.com";

    public static final String SERVICE_HOST = "mtalk.google.com";
    // A few ports are available: 443, 5228-5230 but also 5222-5223
    // See https://github.com/microg/GmsCore/issues/408
    // Likely if the main port 5228 is blocked by a firewall, the other 52xx are blocked as well
    public static final int[] SERVICE_PORTS = {5228, 443};

    private static final int WAKELOCK_TIMEOUT = 5000;
    // Matches stock GMS gtalk_heartbeat_ack_timeout_ms (jezh.f() = 60_000 ms).
    static final int HEARTBEAT_ACK_AFTER_PING_TIMEOUT_MS = 60000;
    // Matches stock GMS GcmFeature__socket_connection_timeout_ms (jeze.S() = 20_000 ms).
    private static final int SOCKET_CONNECT_TIMEOUT_MS = 20000;
    // Matches stock GMS gcm_so_timeout (jeze.A() = 3_600_000 ms).
    private static final int SOCKET_READ_TIMEOUT_MS = 3600000;
    // Matches stock GMS gtalk_rmq_ack_interval (jeyj.a = 2).
    static final int RMQ_ACK_INTERVAL = 2;
    private static final long SAME_NETWORK_PROBE_MIN_IDLE_MS = 15000;
    private static final String MESSAGES_PACKAGE_NAME = "com.google.android.apps.messaging";

    private static final Object STATE_LOCK = new Object();

    private static long lastHeartbeatPingElapsedRealtime = -1;
    private static long lastHeartbeatAckElapsedRealtime = -1;
    private static long lastIncomingNetworkRealtime = 0;
    private static long startTimestamp = 0;
    public static String activeNetworkPref = null;
    private static volatile Network connectedNetwork = null;
    private static volatile int connectedNetworkType = -1;
    private static volatile boolean loggedIn = false;
    private static volatile boolean waitingForHeartbeatAck = false;
    private boolean wasTornDown = false;
    private AtomicInteger nextMessageId = new AtomicInteger(0x1000000);

    private static Socket sslSocket;
    private static McsInputStream inputStream;
    private static McsOutputStream outputStream;

    private PendingIntent heartbeatIntent;
    private ConnectivityManager.NetworkCallback defaultNetworkCallback;

    private final Object ackLock = new Object();
    private int unackedIncomingMessages = 0;
    private final List<String> pendingPersistentIds = new ArrayList<>();
    private final Map<Message, List<String>> pendingAckByMessage = new IdentityHashMap<>();
    private final TreeMap<Integer, List<String>> sentAckPersistentIds = new TreeMap<>();

    private static HandlerThread handlerThread;
    private static Handler rootHandler;

    private GcmDatabase database;

    private AlarmManager alarmManager;
    private PowerManager powerManager;
    private static PowerManager.WakeLock wakeLock;

    private static long currentDelay = 0;

    private Intent connectIntent;

    private static int maxTtl = 24 * 60 * 60;

    @Nullable
    private Method getUserIdMethod;
    @Nullable
    private Object deviceIdleController;
    @Nullable
    private Method addPowerSaveTempWhitelistAppMethod;
    @Nullable
    @RequiresApi(31)
    private Object powerExemptionManager;
    @Nullable
    @RequiresApi(31)
    private Method addToTemporaryAllowListMethod;

    private class HandlerThread extends Thread {

        public HandlerThread() {
            setName("McsHandler");
        }

        @Override
        public void run() {
            Looper.prepare();
            wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mcs");
            wakeLock.setReferenceCounted(false);
            synchronized (McsService.class) {
                rootHandler = new Handler(Looper.myLooper(), McsService.this);
                if (connectIntent != null) {
                    rootHandler.sendMessage(rootHandler.obtainMessage(MSG_CONNECT, connectIntent));
                    WakefulBroadcastReceiver.completeWakefulIntent(connectIntent);
                }
            }
            Looper.loop();
        }
    }

    private static void logd(Context context, String msg) {
        if (context == null || GcmPrefs.get(context).isGcmLogEnabled()) Log.d(TAG, msg);
    }

    @Override
    @SuppressLint("PrivateApi")
    public void onCreate() {
        super.onCreate();
        TriggerReceiver.register(this);
        database = new GcmDatabase(this);
        heartbeatIntent = PendingIntentCompat.getService(this, 0, new Intent(ACTION_HEARTBEAT, null, this, McsService.class), 0, false);
        alarmManager = (AlarmManager) getSystemService(ALARM_SERVICE);
        powerManager = (PowerManager) getSystemService(POWER_SERVICE);
        if (SDK_INT >= 23 && checkSelfPermission("android.permission.CHANGE_DEVICE_IDLE_TEMP_WHITELIST") == PackageManager.PERMISSION_GRANTED) {
            try {
                if (SDK_INT >= 31) {
                    Class<?> powerExemptionManagerClass = Class.forName("android.os.PowerExemptionManager");
                    powerExemptionManager = getSystemService(powerExemptionManagerClass);
                    addToTemporaryAllowListMethod =
                            powerExemptionManagerClass.getMethod("addToTemporaryAllowList", String.class, int.class, String.class, long.class);
                } else {
                    String deviceIdleControllerName = "deviceidle";
                    try {
                        Field field = Context.class.getField("DEVICE_IDLE_CONTROLLER");
                        deviceIdleControllerName = (String) field.get(null);
                    } catch (Exception ignored) {
                    }
                    IBinder binder = (IBinder) Class.forName("android.os.ServiceManager")
                            .getMethod("getService", String.class).invoke(null, deviceIdleControllerName);
                    if (binder != null) {
                        deviceIdleController = Class.forName("android.os.IDeviceIdleController$Stub")
                                .getMethod("asInterface", IBinder.class).invoke(null, binder);
                        getUserIdMethod = UserHandle.class.getMethod("getUserId", int.class);
                        addPowerSaveTempWhitelistAppMethod = deviceIdleController.getClass()
                                .getMethod("addPowerSaveTempWhitelistApp", String.class, long.class, int.class, String.class);
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, e);
            }
        }
        synchronized (McsService.class) {
            if (handlerThread == null) {
                handlerThread = new HandlerThread();
                handlerThread.start();
            }
        }
        registerDefaultNetworkMonitor();
    }

    private void registerDefaultNetworkMonitor() {
        ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return;
        defaultNetworkCallback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                postNetworkEvent(MSG_NETWORK_CHANGED, network);
            }

            @Override
            public void onCapabilitiesChanged(Network network, NetworkCapabilities networkCapabilities) {
                if (networkCapabilities == null) return;
                int newType = networkTypeFromCapabilities(networkCapabilities);
                boolean shouldNotify;
                synchronized (STATE_LOCK) {
                    boolean live = hasLiveStreamsLocked();
                    if (!live) {
                        shouldNotify = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
                    } else if (connectedNetwork == null || !network.equals(connectedNetwork)) {
                        shouldNotify = true;
                    } else {
                        shouldNotify = newType != connectedNetworkType;
                    }
                }
                if (shouldNotify) {
                    postNetworkEvent(MSG_NETWORK_CHANGED, network);
                }
            }

            @Override
            public void onLost(Network network) {
                boolean matchesCurrent;
                synchronized (STATE_LOCK) {
                    matchesCurrent = connectedNetwork != null && connectedNetwork.equals(network);
                }
                if (matchesCurrent) {
                    postNetworkEvent(MSG_NETWORK_LOST, network);
                }
            }
        };
        try {
            cm.registerDefaultNetworkCallback(defaultNetworkCallback);
        } catch (RuntimeException e) {
            Log.w(TAG, "Unable to register default network callback", e);
            defaultNetworkCallback = null;
        }
    }

    private void postNetworkEvent(int what, @Nullable Network network) {
        synchronized (McsService.class) {
            if (rootHandler != null) {
                if (wakeLock != null) {
                    wakeLock.acquire(WAKELOCK_TIMEOUT);
                }
                rootHandler.sendMessage(rootHandler.obtainMessage(what, network));
            }
        }
    }

    static int networkTypeFromCapabilities(@Nullable NetworkCapabilities caps) {
        if (caps == null) return -1;
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return 17;
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return ConnectivityManager.TYPE_WIFI;
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) return ConnectivityManager.TYPE_MOBILE;
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH)) return ConnectivityManager.TYPE_BLUETOOTH;
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return ConnectivityManager.TYPE_ETHERNET;
        return -1;
    }

    public static void stop(Context context) {
        context.stopService(new Intent(context, McsService.class));
        closeAllAndNotifyIfLoggedIn(context);
    }

    @Override
    public void onDestroy() {
        Log.d(TAG, "onDestroy");
        if (defaultNetworkCallback != null) {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                try {
                    cm.unregisterNetworkCallback(defaultNetworkCallback);
                } catch (RuntimeException ignored) {
                }
            }
            defaultNetworkCallback = null;
        }
        alarmManager.cancel(heartbeatIntent);
        boolean wasLoggedIn = closeAllAndResetState();
        if (wasLoggedIn) {
            notifyGcmDisconnected();
        }
        database.close();
        super.onDestroy();
    }

    // Cyclon: the Google prompt route's diagnostics journal survives logcat rotation (useoxygen/cyclon#842).
    @Override
    protected void dump(java.io.FileDescriptor fd, java.io.PrintWriter writer, String[] args) {
        org.microg.gms.auth.gcm.GcmReceiverServiceKt.dumpTwoStepJournal(this, writer);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private static boolean hasLiveStreamsLocked() {
        return inputStream != null && inputStream.isAlive() && outputStream != null && outputStream.isAlive();
    }

    public static boolean isConnected(Context context) {
        warnIfNotPersistentProcess(McsService.class);
        String networkPref;
        boolean ackOverdue;
        long timeSinceLastPing;
        synchronized (STATE_LOCK) {
            if (!hasLiveStreamsLocked()) {
                logd(null, "Connection is not enabled or dead.");
                return false;
            }
            networkPref = activeNetworkPref;
            boolean noAckReceived = waitingForHeartbeatAck || lastHeartbeatAckElapsedRealtime < lastHeartbeatPingElapsedRealtime;
            timeSinceLastPing = SystemClock.elapsedRealtime() - lastHeartbeatPingElapsedRealtime;
            ackOverdue = noAckReceived && timeSinceLastPing > HEARTBEAT_ACK_AFTER_PING_TIMEOUT_MS;
        }
        int heartbeatMs = GcmPrefs.get(context).getHeartbeatMsFor(networkPref);
        // if disabled for active network, heartbeatMs will be -1
        if (heartbeatMs < 0) {
            closeAllAndNotifyIfLoggedIn(context);
            return false;
        }
        if (ackOverdue) {
            logd(null, "No heartbeat for " + timeSinceLastPing / 1000 + "s, connection assumed to be dead");
            if (networkPref != null) {
                GcmPrefs.get(context).learnTimeout(context, networkPref);
            }
            return false;
        }
        return true;
    }

    public static boolean isConnectedOnCurrentNetwork(Context context) {
        if (!isConnected(context)) return false;
        ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return true;
        Network active = cm.getActiveNetwork();
        Network current = connectedNetwork;
        if (active == null) return false;
        return current != null && current.equals(active);
    }

    /** The connection as Cyclon's push bridge (org.microg.gms.cyclon.PushStateProvider) reports it; times in ms since the epoch, 0 for never. */
    public static class ConnectionSnapshot {
        public final boolean connected;
        public final long connectedSince;
        public final long lastHeartbeatPing;
        public final long lastHeartbeatAck;
        public final long lastReceived;
        public final String networkPref;

        ConnectionSnapshot(boolean connected, long connectedSince, long lastHeartbeatPing, long lastHeartbeatAck, long lastReceived, String networkPref) {
            this.connected = connected;
            this.connectedSince = connectedSince;
            this.lastHeartbeatPing = lastHeartbeatPing;
            this.lastHeartbeatAck = lastHeartbeatAck;
            this.lastReceived = lastReceived;
            this.networkPref = networkPref;
        }
    }

    /**
     * Cyclon: a read-only view of the connection. Unlike {@link #isConnected(Context)} it never closes the connection
     * or learns a timeout; connected means the streams are alive and no heartbeat ack is overdue.
     */
    public static ConnectionSnapshot snapshot() {
        warnIfNotPersistentProcess(McsService.class);
        synchronized (STATE_LOCK) {
            boolean alive = hasLiveStreamsLocked();
            long elapsed = SystemClock.elapsedRealtime();
            boolean ackOverdue = (waitingForHeartbeatAck || lastHeartbeatAckElapsedRealtime < lastHeartbeatPingElapsedRealtime)
                    && elapsed - lastHeartbeatPingElapsedRealtime > HEARTBEAT_ACK_AFTER_PING_TIMEOUT_MS;
            return new ConnectionSnapshot(alive && !ackOverdue, alive ? startTimestamp : 0, wallTime(lastHeartbeatPingElapsedRealtime, elapsed),
                    wallTime(lastHeartbeatAckElapsedRealtime, elapsed), wallTime(lastIncomingNetworkRealtime, elapsed), activeNetworkPref);
        }
    }

    private static long wallTime(long elapsedRealtime, long now) {
        return elapsedRealtime <= 0 ? 0 : System.currentTimeMillis() - (now - elapsedRealtime);
    }

    public static long getStartTimestamp() {
        warnIfNotPersistentProcess(McsService.class);
        return startTimestamp;
    }

    public static void scheduleReconnect(Context context) {
        AlarmManager alarmManager = (AlarmManager) context.getSystemService(ALARM_SERVICE);
        long delay = getCurrentDelay();
        logd(context, "Scheduling reconnect in " + delay / 1000 + " seconds...");
        PendingIntent pi = PendingIntentCompat.getBroadcast(context, 1, new Intent(ACTION_RECONNECT, null, context, TriggerReceiver.class), 0, false);
        if (SDK_INT >= 23) {
            alarmManager.setExactAndAllowWhileIdle(ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + delay, pi);
        } else {
            alarmManager.set(ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + delay, pi);
        }
    }

    public static void cancelReconnect(Context context) {
        AlarmManager alarmManager = (AlarmManager) context.getSystemService(ALARM_SERVICE);
        if (alarmManager == null) return;
        PendingIntent pi = PendingIntentCompat.getBroadcast(context, 1, new Intent(ACTION_RECONNECT, null, context, TriggerReceiver.class), 0, false);
        alarmManager.cancel(pi);
    }

    public void scheduleHeartbeat(Context context) {
        int heartbeatMs = GcmPrefs.get(this).getHeartbeatMsFor(activeNetworkPref);
        if (heartbeatMs < 0) {
            closeAllAndNotifyIfLoggedIn(this);
            return;
        }
        scheduleHeartbeatDelay(context, heartbeatMs);
    }

    void scheduleHeartbeatDelay(Context context, long delayMs) {
        AlarmManager alarmManager = (AlarmManager) context.getSystemService(ALARM_SERVICE);
        if (alarmManager == null || heartbeatIntent == null) return;
        long clampedMs = Math.max(1000L, delayMs);
        logd(context, "Scheduling heartbeat in " + clampedMs / 1000 + " seconds...");
        if (SDK_INT >= 23) {
            // This is supposed to work even when running in idle and without battery optimization disabled
            alarmManager.setExactAndAllowWhileIdle(ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + clampedMs, heartbeatIntent);
        } else if (SDK_INT >= 19) {
            alarmManager.setWindow(ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + clampedMs / 4 * 3, clampedMs / 4,
                    heartbeatIntent);
        } else {
            alarmManager.set(ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + clampedMs, heartbeatIntent);
        }
    }

    public synchronized static long getCurrentDelay() {
        long delay = currentDelay == 0 ? 5000 : currentDelay;
        if (currentDelay < 60000) currentDelay += 10000;
        if (currentDelay >= 60000 && currentDelay < 600000) currentDelay += 60000;
        return delay;
    }

    public synchronized static void resetCurrentDelay() {
        currentDelay = 0;
    }


    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        ForegroundServiceContext.completeForegroundService(this, intent, TAG);
        synchronized (McsService.class) {
            if (rootHandler != null) {
                if (intent == null) return START_REDELIVER_INTENT;
                wakeLock.acquire(WAKELOCK_TIMEOUT);
                Object reason = intent.hasExtra(EXTRA_REASON) ? intent.getExtras().get(EXTRA_REASON) : intent;
                if (ACTION_CONNECT.equals(intent.getAction())) {
                    rootHandler.sendMessage(rootHandler.obtainMessage(MSG_CONNECT, reason));
                } else if (ACTION_HEARTBEAT.equals(intent.getAction())) {
                    rootHandler.sendMessage(rootHandler.obtainMessage(MSG_HEARTBEAT, reason));
                } else if (ACTION_SEND.equals(intent.getAction())) {
                    handleSendMessage(intent);
                } else if (ACTION_ACK.equals(intent.getAction())) {
                    rootHandler.sendMessage(rootHandler.obtainMessage(MSG_ACK, reason));
                } else if (ACTION_NETWORK_CHANGED.equals(intent.getAction())) {
                    rootHandler.sendMessage(rootHandler.obtainMessage(MSG_NETWORK_CHANGED, null));
                }
                WakefulBroadcastReceiver.completeWakefulIntent(intent);
            } else if (connectIntent == null) {
                connectIntent = intent;
            } else if (intent != null) {
                WakefulBroadcastReceiver.completeWakefulIntent(intent);
            }
        }
        return START_REDELIVER_INTENT;
    }

    private void handleSendMessage(Intent intent) {
        String messageId = intent.getStringExtra(EXTRA_MESSAGE_ID);
        String collapseKey = intent.getStringExtra(EXTRA_COLLAPSE_KEY);

        Messenger messenger = intent.getParcelableExtra(EXTRA_MESSENGER);
        intent.removeExtra(EXTRA_MESSENGER);

        Parcelable app = intent.getParcelableExtra(EXTRA_APP);
        String packageName = null;
        if (app instanceof PendingIntent) {
            packageName = PackageUtils.packageFromPendingIntent((PendingIntent) app);
        }
        if (packageName == null) {
            Log.w(TAG, "Failed to send message, missing package name");
            return;
        }
        if (packageName.equals(getPackageName()) && intent.hasExtra(EXTRA_APP_OVERRIDE)) {
            packageName = intent.getStringExtra(EXTRA_APP_OVERRIDE);
            intent.removeExtra(EXTRA_APP_OVERRIDE);
        }
        intent.removeExtra(EXTRA_APP);

        int ttl;
        try {
            if (intent.hasExtra(EXTRA_TTL)) {
                ttl = Integer.parseInt(intent.getStringExtra(EXTRA_TTL));
                if (ttl < 0 || ttl > maxTtl) {
                    ttl = maxTtl;
                }
            } else {
                ttl = maxTtl;
            }
        } catch (NumberFormatException e) {
            Log.w(TAG, e);
            ttl = maxTtl;
        }

        String to = intent.getStringExtra(EXTRA_SEND_TO);
        if (to == null) {
            // TODO: error missing_to
            Log.w(TAG, "missing to");
            return;
        }

        String from = intent.getStringExtra(EXTRA_SEND_FROM);
        if (from != null) {
            intent.removeExtra(EXTRA_SEND_FROM);
        } else {
            from = intent.getStringExtra(EXTRA_FROM);
        }
        if (from == null) {
            GcmDatabase.Registration reg = database.getRegistration(packageName, PackageUtils.firstSignatureDigest(this, packageName));
            if (reg != null) from = reg.registerId;
        }
        if (from == null) {
            Log.e(TAG, "Can't send message, missing from!");
            return;
        }

        String registrationId = intent.getStringExtra(EXTRA_REGISTRATION_ID);
        intent.removeExtra(EXTRA_REGISTRATION_ID);

        List<AppData> appData = new ArrayList<>();
        Bundle extras = intent.getExtras();
        for (String key : extras.keySet()) {
            if (!key.startsWith("google.")) {
                Object val = extras.get(key);
                if (val instanceof String) {
                    appData.add(new AppData.Builder().key(key).value_((String) val).build());
                }
            }
        }

        byte[] rawDataArray = intent.getByteArrayExtra("rawData");
        ByteString rawData = rawDataArray != null ? ByteString.of(rawDataArray) : null;

        try {
            DataMessageStanza msg = new DataMessageStanza.Builder()
                    .sent(System.currentTimeMillis() / 1000L)
                    .id(Integer.toHexString(nextMessageId.incrementAndGet()))
                    .persistent_id(messageId)
                    .token(collapseKey)
                    .from(from)
                    .reg_id(registrationId)
                    .to(to)
                    .category(packageName)
                    .raw_data(rawData)
                    .ttl(ttl)
                    .app_data(appData).build();

            send(MCS_DATA_MESSAGE_STANZA_TAG, msg);
            if (messenger != null) {
                messenger.send(android.os.Message.obtain());
            }
            database.noteAppMessage(packageName, DataMessageStanza.ADAPTER.encodedSize(msg));
        } catch (Exception e) {
            Log.w(TAG, e);
        }
    }

    private void startHandshake(SSLSocket sslSocket) throws Exception {
        if (SDK_INT >= 24) {
            SSLParameters params = sslSocket.getSSLParameters();
            params.setEndpointIdentificationAlgorithm("HTTPS");
            sslSocket.setSSLParameters(params);
        }
        sslSocket.startHandshake();
        if (SDK_INT < 24) {
            if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(SERVICE_HOST, sslSocket.getSession())) {
                throw new SSLException("Hostname verification failed for " + SERVICE_HOST);
            }
        }
    }

    private void connect(int port, @Nullable Network targetNetwork, int networkType, String networkPref) throws Exception {
        this.wasTornDown = false;

        logd(this, "Starting MCS connection to port " + port + "...");
        Socket socket = new Socket();
        SSLSocket newSslSocket = null;
        try {
            if (targetNetwork != null) {
                try {
                    targetNetwork.bindSocket(socket);
                } catch (UnsupportedOperationException ignored) {
                    // Robolectric or environments without per-network socket binding.
                }
            }
            socket.connect(new InetSocketAddress(SERVICE_HOST, port), SOCKET_CONNECT_TIMEOUT_MS);
            socket.setSoTimeout(SOCKET_CONNECT_TIMEOUT_MS);
            logd(this, "Connected to " + SERVICE_HOST + ":" + port);
            newSslSocket = (SSLSocket) SSLContext.getDefault().getSocketFactory().createSocket(socket, SERVICE_HOST, port, true);
            startHandshake(newSslSocket);
            newSslSocket.setSoTimeout(SOCKET_READ_TIMEOUT_MS);
            logd(this, "Activated SSL with " + SERVICE_HOST + ":" + port);
            McsInputStream newInput = new McsInputStream(newSslSocket.getInputStream(), rootHandler);
            McsOutputStream newOutput = new McsOutputStream(newSslSocket.getOutputStream(), rootHandler);
            long now = SystemClock.elapsedRealtime();
            clearAckTracking();
            synchronized (STATE_LOCK) {
                sslSocket = newSslSocket;
                inputStream = newInput;
                outputStream = newOutput;
                connectedNetwork = targetNetwork;
                connectedNetworkType = networkType;
                activeNetworkPref = networkPref;
                loggedIn = false;
                waitingForHeartbeatAck = false;
                startTimestamp = System.currentTimeMillis();
                lastHeartbeatPingElapsedRealtime = now;
                lastHeartbeatAckElapsedRealtime = now;
                lastIncomingNetworkRealtime = now;
            }
            newInput.start();
            newOutput.start();
            scheduleHeartbeat(this);
        } catch (Exception e) {
            tryClose(newSslSocket != null ? newSslSocket : socket);
            throw e;
        }
    }

    private void connect() {
        connectOnNetwork(null);
    }

    void connectOnNetwork(@Nullable Network preferredNetwork) {
        this.wasTornDown = false;
        boolean hadLoggedIn = closeAllAndResetState();
        if (hadLoggedIn) {
            notifyGcmDisconnected();
        }
        cancelReconnect(this);

        ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        Network targetNetwork = preferredNetwork != null ? preferredNetwork : (cm != null ? cm.getActiveNetwork() : null);
        NetworkCapabilities caps = (cm != null && targetNetwork != null) ? cm.getNetworkCapabilities(targetNetwork) : null;
        NetworkInfo activeNetworkInfo = cm != null ? cm.getActiveNetworkInfo() : null;
        GcmPrefs prefs = GcmPrefs.get(this);

        String resolvedPref;
        boolean enabled;
        int resolvedType;
        if (caps != null) {
            resolvedPref = prefs.getNetworkPrefForCapabilities(caps);
            enabled = prefs.isEnabledFor(caps);
            resolvedType = networkTypeFromCapabilities(caps);
        } else {
            resolvedPref = prefs.getNetworkPrefForInfo(activeNetworkInfo);
            enabled = prefs.isEnabledFor(activeNetworkInfo);
            resolvedType = activeNetworkInfo != null ? activeNetworkInfo.getType() : -1;
        }
        synchronized (STATE_LOCK) {
            activeNetworkPref = resolvedPref;
        }
        if (!enabled) {
            if (activeNetworkInfo != null) {
                logd(this, "Don't connect, because disabled for " + activeNetworkInfo.getTypeName());
            } else {
                logd(this, "Don't connect, no active network");
            }
            scheduleReconnect(this);
            return;
        }

        Exception exception = null;
        for (int port : SERVICE_PORTS) {
            try {
                connect(port, targetNetwork, resolvedType, resolvedPref);
                return;
            } catch (Exception e) {
                exception = e;
                Log.w(TAG, "Exception while connecting to " + SERVICE_HOST + ":" + port, e);
                closeAllAndResetState();
            }
        }

        logd(this, "Unable to connect to all different ports, retrying later");
        rootHandler.sendMessage(rootHandler.obtainMessage(MSG_TEARDOWN, exception));
    }

    private void handleClose(Close close) {
        throw new RuntimeException("Server requested close!");
    }

    void handleLoginResponse(LoginResponse loginResponse) {
        if (loginResponse.error == null) {
            this.wasTornDown = false;
            GcmPrefs.clearLastPersistedId(this);
            clearAckTracking();
            synchronized (STATE_LOCK) {
                loggedIn = true;
                waitingForHeartbeatAck = false;
            }
            logd(this, "Logged in");
            notifyGcmConnected();
            if (wakeLock != null) {
                try {
                    wakeLock.release();
                } catch (Exception ignored) {
                }
            }
        } else {
            throw new RuntimeException("Could not login: " + loginResponse.error);
        }
    }

    void notifyGcmConnected() {
        Intent internal = new Intent(ACTION_GCM_CONNECTED);
        internal.setPackage(Constants.GMS_PACKAGE_NAME);
        sendBroadcast(internal);

        // Matches stock GMS caep.java:413-419.
        Intent gmsIntent = new Intent(ACTION_GCM_CONNECTED_GMS);
        gmsIntent.setPackage(Constants.GMS_PACKAGE_NAME);
        sendBroadcast(gmsIntent);

        Intent messagesIntent = new Intent(ACTION_GCM_CONNECTED_GMS);
        messagesIntent.setPackage(MESSAGES_PACKAGE_NAME);
        sendBroadcast(messagesIntent);
    }

    void notifyGcmDisconnected() {
        notifyGcmDisconnected(this);
    }

    static void notifyGcmDisconnected(Context context) {
        // Matches stock GMS caeb.java:176-182.
        Intent gmsIntent = new Intent(ACTION_GCM_DISCONNECTED_GMS);
        gmsIntent.setPackage(Constants.GMS_PACKAGE_NAME);
        context.sendBroadcast(gmsIntent);

        Intent messagesIntent = new Intent(ACTION_GCM_DISCONNECTED_GMS);
        messagesIntent.setPackage(MESSAGES_PACKAGE_NAME);
        context.sendBroadcast(messagesIntent);
    }

    void handleCloudMessage(DataMessageStanza message) {
        if (message.persistent_id != null && !message.persistent_id.isEmpty()) {
            GcmPrefs.get(this).extendLastPersistedId(this, message.persistent_id);
            synchronized (ackLock) {
                pendingPersistentIds.add(message.persistent_id);
            }
        }
        if (SELF_CATEGORY.equals(message.category)) {
            handleSelfMessage(message);
        } else {
            handleAppMessage(message);
        }
        boolean shouldAck;
        synchronized (ackLock) {
            unackedIncomingMessages++;
            shouldAck = Boolean.TRUE.equals(message.immediate_ack) || unackedIncomingMessages >= RMQ_ACK_INTERVAL;
        }
        if (shouldAck) {
            sendStreamAck();
        }
    }

    private void handleIqStanza(IqStanza iq) {
        if (iq.extension != null && iq.extension.id == 12 && iq.extension.data_ != null) {
            try {
                SelectiveAck selectiveAck = SelectiveAck.ADAPTER.decode(iq.extension.data_);
                if (selectiveAck.id != null && !selectiveAck.id.isEmpty()) {
                    GcmPrefs.removeLastPersistedIds(this, selectiveAck.id);
                }
            } catch (IOException e) {
                logd(this, "Failed to decode SelectiveAck: " + McsLog.describe(e));
            }
        }
    }

    private void handleHeartbeatPing(HeartbeatPing ping) {
        HeartbeatAck.Builder ack = new HeartbeatAck.Builder().status(ping.status);
        List<String> ackedIds = attachLastStreamIdIfAvailable(ack);
        HeartbeatAck built = ack.build();
        sendWithAckTracking(MCS_HEARTBEAT_ACK_TAG, built, ackedIds);
    }

    private void handleHeartbeatAck(HeartbeatAck ack) {
        long elapsedSinceIncoming;
        String pref;
        synchronized (STATE_LOCK) {
            long now = SystemClock.elapsedRealtime();
            elapsedSinceIncoming = now - lastIncomingNetworkRealtime;
            lastHeartbeatAckElapsedRealtime = now;
            waitingForHeartbeatAck = false;
            pref = activeNetworkPref;
        }
        if (pref != null) {
            GcmPrefs.get(this).learnReached(this, pref, elapsedSinceIncoming);
        }
        if (wakeLock != null) {
            try {
                wakeLock.release();
            } catch (Exception ignored) {
            }
        }
    }

    private LoginRequest buildLoginRequest() {
        LastCheckinInfo info = LastCheckinInfo.read(this);
        int networkType = connectedNetworkType >= 0 ? connectedNetworkType : ConnectivityManager.TYPE_WIFI;
        return new LoginRequest.Builder()
                .adaptive_heartbeat(false)
                .auth_service(LoginRequest.AuthService.ANDROID_ID)
                .auth_token(Long.toString(info.getSecurityToken()))
                .id("android-" + SDK_INT)
                .domain("mcs.android.com")
                .device_id("android-" + Long.toHexString(info.getAndroidId()))
                .network_type(networkType)
                .resource(Long.toString(info.getAndroidId()))
                .user(Long.toString(info.getAndroidId()))
                .use_rmq2(true)
                .setting(Collections.singletonList(new Setting.Builder().name("new_vc").value_("1").build()))
                .received_persistent_id(GcmPrefs.get(this).getLastPersistedIds())
                .build();
    }

    void handleAppMessage(DataMessageStanza msg) {
        String packageName = msg.category;
        database.noteAppMessage(packageName, DataMessageStanza.ADAPTER.encodedSize(msg));
        GcmDatabase.App app = database.getApp(packageName);

        Intent intent = new Intent();
        McsDelivery.populateMessageIntent(intent, msg, app.wakeForDelivery);
        McsDelivery.LegacyAllowlistFallback legacyFallback = this::addPowerSaveTempWhitelistApp;

        String receiverPermission = null;
        try {
            String name = packageName + ".permission.C2D_MESSAGE";
            PermissionInfo info = getPackageManager().getPermissionInfo(name, 0);
            if (info.packageName.equals(packageName)) {
                receiverPermission = name;
            }
        } catch (Exception ignored) {
            // Keep null, no valid permission found
        }

        if (receiverPermission == null) {
            // Without receiver permission, we only restrict by package name
            logd(this, "Deliver message to all receivers in package " + packageName);
            intent.setPackage(packageName);
            McsDelivery.deliverOrderedBroadcast(this, intent, null, packageName, app.wakeForDelivery, msg.priority, legacyFallback);
        } else {
            List<ResolveInfo> infos = getPackageManager().queryBroadcastReceivers(intent, PackageManager.GET_RESOLVED_FILTER);
            if (infos == null || infos.isEmpty()) {
                logd(this, "No target for message, wut?");
            } else {
                for (ResolveInfo resolveInfo : infos) {
                    Intent targetIntent = new Intent(intent);
                    targetIntent.setComponent(new ComponentName(resolveInfo.activityInfo.packageName, resolveInfo.activityInfo.name));
                    if (resolveInfo.activityInfo.packageName.equals(packageName)) {
                        // We don't need receiver permission for our own package
                        logd(this, "Deliver message to own receiver " + resolveInfo);
                        McsDelivery.deliverOrderedBroadcast(this, targetIntent, null, packageName, app.wakeForDelivery, msg.priority, legacyFallback);
                    } else if (resolveInfo.filter.hasCategory(packageName)) {
                        // Permission required
                        logd(this, "Deliver message to third-party receiver (with permission check)" + resolveInfo);
                        sendOrderedBroadcast(targetIntent, receiverPermission);
                    }
                }
            }
        }
    }

    private void addPowerSaveTempWhitelistApp(String packageName, int reasonCode, String reason, long durationMs) {
        if (SDK_INT >= 31) {
            try {
                if (addToTemporaryAllowListMethod != null && powerExemptionManager != null) {
                    logd(this, "Adding app " + packageName + " to the temp allowlist");
                    addToTemporaryAllowListMethod.invoke(powerExemptionManager, packageName, reasonCode, reason, durationMs);
                }
            } catch (Exception e) {
                Log.e(TAG, "Error adding app" + packageName + " to the temp allowlist.", e);
            }
        } else if (SDK_INT >= 23) {
            try {
                if (getUserIdMethod != null && addPowerSaveTempWhitelistAppMethod != null && deviceIdleController != null) {
                    int userId = (int) getUserIdMethod.invoke(null, getPackageManager().getApplicationInfo(packageName, 0).uid);
                    logd(this, "Adding app " + packageName + " for userId " + userId + " to the temp whitelist");
                    addPowerSaveTempWhitelistAppMethod.invoke(deviceIdleController, packageName, durationMs, userId, reason);
                }
            } catch (Exception e) {
                Log.w(TAG, e);
            }
        }
    }

    private void handleSelfMessage(DataMessageStanza msg) {
        for (AppData appData : msg.app_data) {
            if (IDLE_NOTIFICATION.equals(appData.key)) {
                DataMessageStanza.Builder msgResponse = new DataMessageStanza.Builder()
                        .id(Integer.toHexString(nextMessageId.incrementAndGet()))
                        .from(FROM_FIELD)
                        .sent(System.currentTimeMillis() / 1000)
                        .ttl(0)
                        .category(SELF_CATEGORY)
                        .app_data(Collections.singletonList(new AppData.Builder().key(IDLE_NOTIFICATION).value_("false").build()));
                List<String> ackedIds = attachLastStreamIdIfAvailable(msgResponse);
                sendWithAckTracking(MCS_DATA_MESSAGE_STANZA_TAG, msgResponse.build(), ackedIds);
            }
        }
    }

    @Nullable
    private List<String> takePendingPersistentIdsLocked() {
        unackedIncomingMessages = 0;
        if (pendingPersistentIds.isEmpty()) return null;
        List<String> copy = new ArrayList<>(pendingPersistentIds);
        pendingPersistentIds.clear();
        return copy;
    }

    @Nullable
    private List<String> attachLastStreamIdIfAvailable(HeartbeatPing.Builder builder) {
        McsInputStream is = inputStream;
        if (is != null && is.newStreamIdAvailable()) {
            builder.last_stream_id_received(is.getStreamId());
            synchronized (ackLock) {
                return takePendingPersistentIdsLocked();
            }
        }
        return null;
    }

    @Nullable
    private List<String> attachLastStreamIdIfAvailable(HeartbeatAck.Builder builder) {
        McsInputStream is = inputStream;
        if (is != null && is.newStreamIdAvailable()) {
            builder.last_stream_id_received(is.getStreamId());
            synchronized (ackLock) {
                return takePendingPersistentIdsLocked();
            }
        }
        return null;
    }

    @Nullable
    private List<String> attachLastStreamIdIfAvailable(IqStanza.Builder builder) {
        McsInputStream is = inputStream;
        if (is != null && is.newStreamIdAvailable()) {
            builder.last_stream_id_received(is.getStreamId());
            synchronized (ackLock) {
                return takePendingPersistentIdsLocked();
            }
        }
        return null;
    }

    @Nullable
    private List<String> attachLastStreamIdIfAvailable(DataMessageStanza.Builder builder) {
        McsInputStream is = inputStream;
        if (is != null && is.newStreamIdAvailable()) {
            builder.last_stream_id_received(is.getStreamId());
            synchronized (ackLock) {
                return takePendingPersistentIdsLocked();
            }
        }
        return null;
    }

    private void sendWithAckTracking(int type, Message message, @Nullable List<String> ackedIds) {
        if (ackedIds != null && !ackedIds.isEmpty()) {
            synchronized (ackLock) {
                pendingAckByMessage.put(message, ackedIds);
            }
        }
        send(type, message);
    }

    void sendStreamAck() {
        IqStanza.Builder iq = new IqStanza.Builder()
                .type(IqStanza.IqType.SET)
                .id("")
                .extension(new Extension.Builder().id(13).data_(ByteString.EMPTY).build()) // StreamAck
                .status(0L);
        List<String> ackedIds = attachLastStreamIdIfAvailable(iq);
        sendWithAckTracking(MCS_IQ_STANZA_TAG, iq.build(), ackedIds);
    }

    void acknowledgeServerStreamId(@Nullable Integer serverAckStreamId) {
        if (serverAckStreamId == null || serverAckStreamId <= 0) return;
        List<String> confirmed = null;
        synchronized (ackLock) {
            Iterator<Map.Entry<Integer, List<String>>> it = sentAckPersistentIds.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<Integer, List<String>> entry = it.next();
                if (entry.getKey() > serverAckStreamId) break;
                if (confirmed == null) confirmed = new ArrayList<>();
                confirmed.addAll(entry.getValue());
                it.remove();
            }
        }
        if (confirmed != null && !confirmed.isEmpty()) {
            GcmPrefs.removeLastPersistedIds(this, confirmed);
        }
    }

    private void clearAckTracking() {
        synchronized (ackLock) {
            unackedIncomingMessages = 0;
            pendingPersistentIds.clear();
            pendingAckByMessage.clear();
            sentAckPersistentIds.clear();
        }
    }

    @Nullable
    private static Integer extractLastStreamIdReceived(Message message) {
        if (message instanceof LoginResponse) return ((LoginResponse) message).last_stream_id_received;
        if (message instanceof DataMessageStanza) return ((DataMessageStanza) message).last_stream_id_received;
        if (message instanceof HeartbeatPing) return ((HeartbeatPing) message).last_stream_id_received;
        if (message instanceof HeartbeatAck) return ((HeartbeatAck) message).last_stream_id_received;
        if (message instanceof IqStanza) return ((IqStanza) message).last_stream_id_received;
        return null;
    }

    void send(int type, Message message) {
        if (rootHandler != null) {
            rootHandler.sendMessage(rootHandler.obtainMessage(MSG_OUTPUT, type, 0, message));
        }
    }

    private void sendOutputStream(int what, int arg, Object obj) {
        McsOutputStream os = outputStream;
        if (os != null && os.isAlive()) {
            Handler outputHandler = os.getHandler();
            if (outputHandler != null)
                outputHandler.sendMessage(outputHandler.obtainMessage(what, arg, 0, obj));
        }
    }

    @Override
    public boolean handleMessage(android.os.Message msg) {
        switch (msg.what) {
            case MSG_INPUT:
                handleInput(msg.arg1, (Message) msg.obj);
                return true;
            case MSG_OUTPUT:
                sendOutputStream(MSG_OUTPUT, msg.arg1, msg.obj);
                return true;
            case MSG_INPUT_ERROR:
            case MSG_OUTPUT_ERROR:
                logd(this, "I/O error: " + McsLog.describe(msg.obj instanceof Throwable ? (Throwable) msg.obj : null));
                if (msg.obj instanceof SocketException) {
                    SocketException e = (SocketException) msg.obj;
                    if ("Connection reset".equals(e.getMessage())) {
                        GcmPrefs.get(this).learnTimeout(this, activeNetworkPref);
                    }
                }
                rootHandler.sendMessage(rootHandler.obtainMessage(MSG_TEARDOWN, msg.obj));
                return true;
            case MSG_TEARDOWN:
                logd(this, "Teardown initiated, reason: " + (msg.obj instanceof Throwable ? McsLog.describe((Throwable) msg.obj) : msg.obj));
                handleTeardown(msg);
                return true;
            case MSG_CONNECT:
                logd(this, "Connect initiated, reason: " + msg.obj);
                if (!isConnectedOnCurrentNetwork(this)) {
                    connect();
                }
                return true;
            case MSG_HEARTBEAT:
                logd(this, "Heartbeat initiated, reason: " + msg.obj);
                handleHeartbeat();
                return true;
            case MSG_ACK:
                logd(this, "Ack initiated, reason: " + msg.obj);
                if (isConnected(this)) {
                    sendStreamAck();
                } else {
                    logd(this, "Ignoring ack, not connected!");
                }
                return true;
            case MSG_NETWORK_CHANGED:
                handleNetworkChanged(msg.obj instanceof Network ? (Network) msg.obj : null);
                return true;
            case MSG_NETWORK_LOST:
                handleNetworkLost(msg.obj instanceof Network ? (Network) msg.obj : null);
                return true;
            case MSG_OUTPUT_READY:
                logd(this, "Sending login request...");
                send(MCS_LOGIN_REQUEST_TAG, buildLoginRequest());
                return true;
            case MSG_OUTPUT_DONE:
                handleOutputDone(msg);
                return true;
        }
        Log.w(TAG, "Unknown message (" + msg.what + "): " + McsLog.describe(msg.obj));
        return false;
    }

    void handleHeartbeat() {
        boolean live;
        boolean awaitingAck;
        long pingAgeMs;
        String pref;
        synchronized (STATE_LOCK) {
            live = hasLiveStreamsLocked();
            awaitingAck = waitingForHeartbeatAck;
            pingAgeMs = SystemClock.elapsedRealtime() - lastHeartbeatPingElapsedRealtime;
            pref = activeNetworkPref;
        }
        if (!live) {
            logd(this, "Ignoring heartbeat, not connected!");
            scheduleReconnect(this);
            return;
        }
        if (awaitingAck) {
            if (pingAgeMs < HEARTBEAT_ACK_AFTER_PING_TIMEOUT_MS) {
                scheduleHeartbeatDelay(this, HEARTBEAT_ACK_AFTER_PING_TIMEOUT_MS - pingAgeMs);
                return;
            }
            logd(this, "Heartbeat ACK timeout after " + pingAgeMs / 1000 + "s; reconnecting immediately");
            if (pref != null) {
                GcmPrefs.get(this).learnTimeout(this, pref);
            }
            resetCurrentDelay();
            connect();
            return;
        }
        int heartbeatMs = GcmPrefs.get(this).getHeartbeatMsFor(pref);
        if (heartbeatMs < 0) {
            handleTeardown(null);
            return;
        }
        HeartbeatPing.Builder ping = new HeartbeatPing.Builder();
        List<String> ackedIds = attachLastStreamIdIfAvailable(ping);
        sendWithAckTracking(MCS_HEARTBEAT_PING_TAG, ping.build(), ackedIds);
        synchronized (STATE_LOCK) {
            lastHeartbeatPingElapsedRealtime = SystemClock.elapsedRealtime();
            waitingForHeartbeatAck = true;
        }
        // Matches stock GMS HeartbeatChimeraAlarm.h(): arm the bounded ACK timeout instead of waiting a full heartbeat interval.
        scheduleHeartbeatDelay(this, HEARTBEAT_ACK_AFTER_PING_TIMEOUT_MS);
    }

    void handleNetworkChanged(@Nullable Network callbackNetwork) {
        ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        Network activeNetwork = cm != null ? cm.getActiveNetwork() : null;
        Network targetNetwork = activeNetwork != null ? activeNetwork : callbackNetwork;
        GcmPrefs prefs = GcmPrefs.get(this);

        if (!prefs.isEnabled()) {
            boolean live;
            synchronized (STATE_LOCK) {
                live = hasLiveStreamsLocked();
            }
            if (live) {
                teardownWithoutReconnect();
            }
            return;
        }
        if (targetNetwork == null) {
            boolean live;
            synchronized (STATE_LOCK) {
                live = hasLiveStreamsLocked();
            }
            if (live) {
                logd(this, "Active network gone; tearing down MCS");
                handleTeardown(null);
            }
            return;
        }

        NetworkCapabilities caps = cm != null ? cm.getNetworkCapabilities(targetNetwork) : null;
        boolean enabledForNetwork = caps != null
                ? prefs.isEnabledFor(caps)
                : prefs.isEnabledFor(cm != null ? cm.getActiveNetworkInfo() : null);
        if (!enabledForNetwork) {
            boolean live;
            synchronized (STATE_LOCK) {
                live = hasLiveStreamsLocked();
            }
            if (live) {
                logd(this, "GCM disabled for active network; tearing down MCS");
                teardownWithoutReconnect();
            }
            return;
        }

        boolean live;
        boolean sameNetwork;
        boolean awaitingAck;
        long idleMs;
        synchronized (STATE_LOCK) {
            live = hasLiveStreamsLocked();
            sameNetwork = connectedNetwork != null && targetNetwork.equals(connectedNetwork);
            awaitingAck = waitingForHeartbeatAck;
            idleMs = SystemClock.elapsedRealtime() - lastIncomingNetworkRealtime;
        }
        if (!live || !sameNetwork) {
            logd(this, live ? "Active network changed; reconnecting MCS immediately" : "Network available; connecting MCS immediately");
            resetCurrentDelay();
            cancelReconnect(this);
            connectOnNetwork(targetNetwork);
        } else if (!awaitingAck && idleMs >= SAME_NETWORK_PROBE_MIN_IDLE_MS) {
            // Same network regained readiness after idle period; probe liveness with bounded ACK timeout.
            handleHeartbeat();
        }
    }

    void handleNetworkLost(@Nullable Network lostNetwork) {
        if (lostNetwork == null) return;
        boolean matchesCurrent;
        synchronized (STATE_LOCK) {
            matchesCurrent = connectedNetwork != null && connectedNetwork.equals(lostNetwork);
        }
        if (!matchesCurrent) return;

        ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        Network replacement = cm != null ? cm.getActiveNetwork() : null;
        if (replacement != null && !replacement.equals(lostNetwork)) {
            logd(this, "Connected network lost; switching immediately to replacement network");
            handleNetworkChanged(replacement);
        } else {
            logd(this, "Connected network lost with no replacement; tearing down MCS");
            handleTeardown(null);
        }
    }

    void handleOutputDone(android.os.Message msg) {
        if (msg.obj instanceof Message && msg.arg2 > 0) {
            synchronized (ackLock) {
                List<String> ackedIds = pendingAckByMessage.remove((Message) msg.obj);
                if (ackedIds != null && !ackedIds.isEmpty()) {
                    sentAckPersistentIds.put(msg.arg2, ackedIds);
                }
            }
        }
        switch (msg.arg1) {
            case MCS_HEARTBEAT_PING_TAG:
                if (wakeLock != null) {
                    try {
                        wakeLock.release();
                    } catch (Exception ignored) {
                    }
                }
                break;
            default:
        }
    }

    void handleInput(int type, Message message) {
        try {
            acknowledgeServerStreamId(extractLastStreamIdReceived(message));
            switch (type) {
                case MCS_DATA_MESSAGE_STANZA_TAG:
                    handleCloudMessage((DataMessageStanza) message);
                    break;
                case MCS_HEARTBEAT_PING_TAG:
                    handleHeartbeatPing((HeartbeatPing) message);
                    break;
                case MCS_HEARTBEAT_ACK_TAG:
                    handleHeartbeatAck((HeartbeatAck) message);
                    break;
                case MCS_IQ_STANZA_TAG:
                    handleIqStanza((IqStanza) message);
                    break;
                case MCS_CLOSE_TAG:
                    handleClose((Close) message);
                    break;
                case MCS_LOGIN_RESPONSE_TAG:
                    handleLoginResponse((LoginResponse) message);
                    break;
                default:
                    Log.w(TAG, "Unknown message: " + McsLog.describe(message));
            }
            resetCurrentDelay();
            synchronized (STATE_LOCK) {
                lastIncomingNetworkRealtime = SystemClock.elapsedRealtime();
                waitingForHeartbeatAck = false;
            }
            scheduleHeartbeat(this);
        } catch (Exception e) {
            Log.w(TAG, "Exception when handling input: " + McsLog.describe(message) + " " + McsLog.describe(e));
            if (rootHandler != null) {
                rootHandler.sendMessage(rootHandler.obtainMessage(MSG_TEARDOWN, e));
            }
        }
    }

    private static void tryClose(Closeable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (Exception ignored) {
            }
        }
    }

    private static boolean closeAllAndResetState() {
        McsInputStream is;
        McsOutputStream os;
        Socket s;
        boolean wasLoggedIn;
        synchronized (STATE_LOCK) {
            is = inputStream;
            os = outputStream;
            s = sslSocket;
            wasLoggedIn = loggedIn;
            inputStream = null;
            outputStream = null;
            sslSocket = null;
            connectedNetwork = null;
            connectedNetworkType = -1;
            loggedIn = false;
            waitingForHeartbeatAck = false;
        }
        logd(null, "Closing all sockets...");
        tryClose(is);
        tryClose(os);
        if (s != null) {
            try {
                s.close();
            } catch (Exception ignored) {
            }
        }
        return wasLoggedIn;
    }

    private static void closeAllAndNotifyIfLoggedIn(@Nullable Context context) {
        boolean wasLoggedIn = closeAllAndResetState();
        if (wasLoggedIn && context != null) {
            notifyGcmDisconnected(context);
        }
    }

    private void teardownWithoutReconnect() {
        wasTornDown = true;
        boolean wasLoggedIn = closeAllAndResetState();
        clearAckTracking();
        if (wasLoggedIn) {
            notifyGcmDisconnected();
        }
        cancelReconnect(this);
        if (alarmManager != null && heartbeatIntent != null) {
            alarmManager.cancel(heartbeatIntent);
        }
        if (wakeLock != null) {
            try {
                wakeLock.release();
            } catch (Exception ignored) {
            }
        }
    }

    void handleTeardown(@Nullable android.os.Message msg) {
        if (wasTornDown) {
            // This can get called multiple times from different places via MSG_TEARDOWN
            // this causes the reconnect delay to increase with each call to scheduleReconnect(),
            // increasing the time we are disconnected.
            logd(this, "Was torn down already, not doing it again");
            return;
        }
        wasTornDown = true;
        boolean wasLoggedIn = closeAllAndResetState();
        clearAckTracking();
        if (wasLoggedIn) {
            notifyGcmDisconnected();
        }

        scheduleReconnect(this);

        if (alarmManager != null && heartbeatIntent != null) {
            alarmManager.cancel(heartbeatIntent);
        }
        if (wakeLock != null) {
            try {
                wakeLock.release();
            } catch (Exception ignored) {
            }
        }
    }

    static void setTestConnectionState(
            @Nullable McsInputStream testInput,
            @Nullable McsOutputStream testOutput,
            @Nullable Network testNetwork,
            int testNetworkType,
            @Nullable String testNetworkPref,
            boolean testLoggedIn,
            boolean testWaitingForAck,
            long testPingTime,
            long testAckTime,
            long testIncomingTime
    ) {
        synchronized (STATE_LOCK) {
            inputStream = testInput;
            outputStream = testOutput;
            connectedNetwork = testNetwork;
            connectedNetworkType = testNetworkType;
            activeNetworkPref = testNetworkPref;
            loggedIn = testLoggedIn;
            waitingForHeartbeatAck = testWaitingForAck;
            lastHeartbeatPingElapsedRealtime = testPingTime;
            lastHeartbeatAckElapsedRealtime = testAckTime;
            lastIncomingNetworkRealtime = testIncomingTime;
        }
    }

    static boolean isWaitingForHeartbeatAckForTest() {
        synchronized (STATE_LOCK) {
            return waitingForHeartbeatAck;
        }
    }

    static boolean isLoggedInForTest() {
        synchronized (STATE_LOCK) {
            return loggedIn;
        }
    }
}
