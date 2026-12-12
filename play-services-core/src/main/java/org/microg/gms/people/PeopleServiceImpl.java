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

package org.microg.gms.people;

import org.microg.gms.cyclon.DeviceAccount;
import org.microg.gms.mdisync.MdiProfileSyncManager;

import android.Manifest;
import android.accounts.Account;
import android.accounts.AccountManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.BitmapFactory;
import android.os.Bundle;
import android.os.DeadObjectException;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.util.Log;

import com.google.android.gms.common.api.CommonStatusCodes;
import com.google.android.gms.common.data.DataHolder;
import com.google.android.gms.common.internal.ICancelToken;
import com.google.android.gms.people.internal.IPeopleCallbacks;
import com.google.android.gms.people.internal.IPeopleService;
import com.google.android.gms.people.model.AccountMetadata;

import org.microg.gms.auth.AuthConstants;
import org.microg.gms.common.GooglePackagePermission;
import org.microg.gms.common.NonCancelToken;
import org.microg.gms.common.PackageUtils;

import java.io.File;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class PeopleServiceImpl extends IPeopleService.Stub {
    private static final String TAG = "GmsPeopleSvcImpl";
    public static final int DATA_CHANGED_SCOPE_OWNERS = 1;
    public static final int DATA_CHANGED_SCOPE_AVATARS = 32;
    public static final int DATA_CHANGED_SCOPE_ALL = DATA_CHANGED_SCOPE_OWNERS | DATA_CHANGED_SCOPE_AVATARS;

    private static final class DataChangedListener {
        final IPeopleCallbacks callbacks;
        final String account;
        final String pageId;
        final int scopes;
        final IBinder.DeathRecipient deathRecipient;

        DataChangedListener(IPeopleCallbacks callbacks, String account, String pageId, int scopes, IBinder.DeathRecipient deathRecipient) {
            this.callbacks = callbacks;
            this.account = account;
            this.pageId = pageId;
            this.scopes = scopes;
            this.deathRecipient = deathRecipient;
        }
    }

    private static final ConcurrentHashMap<IBinder, DataChangedListener> dataChangedListeners = new ConcurrentHashMap<>();

    private final Context context;

    public PeopleServiceImpl(Context context) {
        this.context = context;
    }

    public static void notifyDataChanged(String accountName, int scopes) {
        if (accountName == null || accountName.isEmpty() || dataChangedListeners.isEmpty()) return;
        for (Map.Entry<IBinder, DataChangedListener> entry : dataChangedListeners.entrySet()) {
            DataChangedListener listener = entry.getValue();
            if (listener.account != null && !listener.account.isEmpty() && !listener.account.equals(accountName)) {
                continue;
            }
            int matchedScopes = listener.scopes == 0 ? scopes : (listener.scopes & scopes);
            if (matchedScopes == 0 && scopes != 0) {
                continue;
            }
            Bundle content = new Bundle();
            content.putString("account", accountName);
            content.putString("pagegaiaid", listener.pageId);
            content.putInt("scope", matchedScopes != 0 ? matchedScopes : scopes);
            try {
                listener.callbacks.onBundle(0, null, content);
            } catch (DeadObjectException e) {
                if (!entry.getKey().isBinderAlive()) {
                    unregisterListener(entry.getKey());
                }
            } catch (RemoteException e) {
                Log.d(TAG, "Transient error notifying data-changed listener: " + e.getMessage());
            }
        }
    }

    private static void unregisterListener(IBinder binder) {
        DataChangedListener removed = dataChangedListeners.remove(binder);
        if (removed != null) {
            try {
                binder.unlinkToDeath(removed.deathRecipient, 0);
            } catch (Exception ignored) {
            }
        }
    }

    static void clearListenersForTest() {
        for (IBinder binder : dataChangedListeners.keySet()) {
            unregisterListener(binder);
        }
    }

    @SuppressWarnings("MissingPermission")
    /** The owner profiles apps never get: Cyclon's device accounts on this phone and its known addresses (CYC-927). */
    private java.util.Set<String> hiddenOwners() {
        java.util.Set<String> hidden = new java.util.HashSet<>();
        if (DeviceAccount.INSTANCE.shown()) return hidden;
        hidden.addAll(DeviceAccount.INSTANCE.getADDRESSES());
        for (Account account : AccountManager.get(context).getAccountsByType(AuthConstants.DEFAULT_ACCOUNT_TYPE)) {
            if (DeviceAccount.INSTANCE.isDevice(context, account)) hidden.add(account.name);
        }
        return hidden;
    }

    private boolean hiddenOwner(String accountName) {
        return !DeviceAccount.INSTANCE.shown() && DeviceAccount.INSTANCE.isDevice(context, accountName);
    }

    @Override
    public void loadOwners(final IPeopleCallbacks callbacks, boolean var2, boolean var3, final String accountName, String var5, int sortOrder) {
        Log.d(TAG, "loadOwners: " + var2 + ", " + var3 + ", " + accountName + ", " + var5 + ", " + sortOrder);
        // Cyclon: keep the READ_CONTACTS fallback rather than upstream 0eea8f690's OWNER-only gate so contacts-capable apps and Android Switch are not blocked; Cyclon's device account stays hidden below.
        if (context.checkCallingPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            PackageUtils.assertGooglePackagePermission(context, GooglePackagePermission.OWNER);
        }
        AccountManager accountManager = AccountManager.get(context);
        Bundle accountMetadata = new Bundle();
        String accountType = AuthConstants.DEFAULT_ACCOUNT_TYPE;
        for (Account account : DeviceAccount.INSTANCE.visible(context, accountManager.getAccountsByType(accountType))) {
            if (accountName == null || account.name.equals(accountName)) {
                accountMetadata.putParcelable(account.name, new AccountMetadata());
            }
        }
        Bundle extras = new Bundle();
        extras.putBundle("account_metadata", accountMetadata);
        try {
            DatabaseHelper databaseHelper = new DatabaseHelper(context);
            DataHolder dataHolder = new DataHolder(databaseHelper.getOwnersExcept(hiddenOwners()), 0, extras);
            Log.d(TAG, "loadOwners[result]: " + dataHolder);
            callbacks.onDataHolder(0, extras, dataHolder);
            databaseHelper.close();
        } catch (Exception e) {
            Log.w(TAG, e);
        }
    }

    @Override
    public void loadPeopleForAggregation(IPeopleCallbacks callbacks, String account, String var3, String filter, int var5, boolean var6, int var7, int var8, String var9, boolean var10, int var11, int var12) throws RemoteException {
        Log.d(TAG, "loadPeopleForAggregation: " + account + ", " + var3 + ", " + filter + ", " + var5 + ", " + var6 + ", " + var7 + ", " + var8 + ", " + var9 + ", " + var10 + ", " + var11 + ", " + var12);
        callbacks.onDataHolder(0, new Bundle(), null);
    }

    @Override
    public Bundle registerDataChangedListener(IPeopleCallbacks callbacks, boolean register, String account, String pageId, int scopes) throws RemoteException {
        Log.d(TAG, "registerDataChangedListener: " + register + ", " + account + ", " + pageId + ", " + scopes);
        if (callbacks != null) {
            IBinder binder = callbacks.asBinder();
            if (register) {
                if (account == null || !hiddenOwner(account)) {
                    unregisterListener(binder);
                    IBinder.DeathRecipient deathRecipient = () -> dataChangedListeners.remove(binder);
                    try {
                        binder.linkToDeath(deathRecipient, 0);
                    } catch (RemoteException e) {
                        return null;
                    }
                    dataChangedListeners.put(binder, new DataChangedListener(callbacks, account, pageId, scopes, deathRecipient));
                }
            } else {
                unregisterListener(binder);
            }
        }
        return null;
    }

    @Override
    public void loadCircles(IPeopleCallbacks callbacks, String account, String pageGaiaId, String circleId, int type, String var6, boolean var7) throws RemoteException {
        Log.d(TAG, "loadCircles: " + account + ", " + pageGaiaId + ", " + circleId + ", " + type + ", " + var6 + ", " + var7);
        PackageUtils.assertGooglePackagePermission(context, GooglePackagePermission.PEOPLE);
        if (hiddenOwner(account)) {
            callbacks.onDataHolder(0, new Bundle(), null); // Cyclon's device account has no circles for apps (CYC-927).
            return;
        }
        try {
            DatabaseHelper databaseHelper = new DatabaseHelper(context);
            Cursor owner = databaseHelper.getOwner(account);
            int ownerId = -1;
            if (owner.moveToNext()) {
                ownerId = owner.getInt(0);
            }
            owner.close();
            Bundle extras = new Bundle();
            DataHolder dataHolder = new DataHolder(databaseHelper.getCircles(ownerId, circleId, type), 0, extras);
            callbacks.onDataHolder(0, new Bundle(), dataHolder);
            databaseHelper.close();
        } catch (Exception e) {
            Log.w(TAG, e);
        }
    }

    @Override
    public Bundle requestSync(String account, String var2, long var3, boolean var5, boolean var6) throws RemoteException {
        Log.d(TAG, "requestSync: " + account + ", " + var2 + ", " + var3 + ", " + var5 + ", " + var6);
        if (account != null && !hiddenOwner(account)) {
            MdiProfileSyncManager.syncAccountWithFreshnessAsync(context, account, 60_000L);
        }
        return null;
    }

    @Override
    public ICancelToken loadOwnerAvatar(final IPeopleCallbacks callbacks, final String account, String pageId, final int size, int flags) {
        Log.d(TAG, "loadOwnerAvatar: " + account + ", " + pageId + ", " + size + ", " + flags);
        PackageUtils.assertGooglePackagePermission(context, GooglePackagePermission.OWNER);
        final Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                Bundle extras = new Bundle();
                extras.putBoolean("rewindable", false);
                extras.putInt("width", 0);
                extras.putInt("height", 0);
                File avatarFile = null;
                if (!hiddenOwner(account) && account != null) {
                    // Prefer the exact pre-scaled MobStore avatar matching requested AvatarSize (0..5).
                    avatarFile = MdiProfileSyncManager.getStoredPhotoFileForSize(context, account, size);
                    if (avatarFile == null) {
                        avatarFile = PeopleManager.getOwnerAvatarFile(context, account, true);
                    }
                }
                if (avatarFile != null && avatarFile.isFile()) {
                    BitmapFactory.Options bounds = new BitmapFactory.Options();
                    bounds.inJustDecodeBounds = true;
                    BitmapFactory.decodeFile(avatarFile.getPath(), bounds);
                    if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                        extras.putInt("width", bounds.outWidth);
                        extras.putInt("height", bounds.outHeight);
                    }
                }
                ParcelFileDescriptor fileDescriptor = null;
                boolean delivered = false;
                try {
                    if (avatarFile != null && avatarFile.isFile()) {
                        fileDescriptor = ParcelFileDescriptor.open(avatarFile, ParcelFileDescriptor.MODE_READ_ONLY);
                    }
                    callbacks.onParcelFileDescriptor(0, extras, fileDescriptor, extras);
                    delivered = true;
                } catch (Exception e) {
                    Log.w(TAG, e);
                    if (!delivered) {
                        try {
                            callbacks.onParcelFileDescriptor(CommonStatusCodes.INTERNAL_ERROR, extras, null, extras);
                        } catch (Exception ignored) {
                        }
                    }
                } finally {
                    if (fileDescriptor != null) {
                        try {
                            fileDescriptor.close();
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
        });
        thread.start();
        return new ICancelToken.Stub() {
            @Override
            public void cancel() throws RemoteException {
                thread.interrupt();
            }
        };
    }

    @Override
    public ICancelToken loadAutocompleteList(IPeopleCallbacks callbacks, String account, String pageId, boolean directorySearch, String var5, String query, int autocompleteType, int var8, int numberOfResults, boolean var10) throws RemoteException {
        Log.d(TAG, "loadAutocompleteList: " + account + ", " + pageId + ", " + directorySearch + ", " + var5 + ", " + query + ", " + autocompleteType + ", " + var8 + ", " + numberOfResults + ", " + var10);
        callbacks.onDataHolder(0, new Bundle(), null);
        return new NonCancelToken();
    }

    @Override
    public boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
        if (super.onTransact(code, data, reply, flags)) return true;
        Log.d(TAG, "onTransact [unknown]: " + code + ", " + data + ", " + flags);
        return false;
    }
}
