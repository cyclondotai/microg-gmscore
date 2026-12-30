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

package org.microg.gms.checkin;

import android.accounts.Account;
import android.accounts.AccountManager;
import android.content.ContentResolver;
import android.content.Context;
import android.util.Log;

import org.microg.gms.auth.AuthConstants;
import org.microg.gms.auth.AuthRequest;
import org.microg.gms.auth.AuthResponse;
import org.microg.gms.common.Constants;
import org.microg.gms.common.DeviceConfiguration;
import org.microg.gms.common.NotOkayException;
import org.microg.gms.common.Utils;
import org.microg.gms.cyclon.DeviceAccount;
import org.microg.gms.cyclon.FactoryBaseline;
import org.microg.gms.gservices.DatabaseHelper;
import org.microg.gms.gservices.GServices;
import org.microg.gms.settings.SettingsContract;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

public class CheckinManager {
    private static final String TAG = "GmsCheckinManager";
    private static final String ANDROID_ID = "android_id";
    static final long MIN_CHECKIN_INTERVAL = 3 * 60 * 60 * 1000; // 3 hours

    @SuppressWarnings("MissingPermission")
    public static synchronized LastCheckinInfo checkin(Context context, boolean force) throws IOException {
        if (FactoryBaseline.holdsCheckin(context)) return null;
        LastCheckinInfo info = LastCheckinInfo.read(context);
        if (!force && info.getLastCheckin() > System.currentTimeMillis() - MIN_CHECKIN_INTERVAL)
            return null;
        if (!CheckinPreferences.isEnabled(context))
            return null;
        AccountManager accountManager = AccountManager.get(context);
        String accountType = AuthConstants.DEFAULT_ACCOUNT_TYPE;
        List<CheckinClient.Account> accounts = collectCheckinAccounts(
                context,
                accountManager.getAccountsByType(accountType),
                accountManager,
                (account, masterToken) -> {
                    AuthResponse response = new AuthRequest()
                            .email(account.name).token(masterToken)
                            .hasPermission(true).service("ac2dm")
                            .app("com.google.android.gsf", Constants.GMS_PACKAGE_SIGNATURE_SHA1)
                            .getResponse();
                    return response != null ? response.LSid : null;
                });
        LastCheckinInfo requestInfo = forRequest(context, info);
        CheckinRequest request = CheckinClient.makeRequest(context,
                new DeviceConfiguration(context), Utils.getDeviceIdentifier(context),
                Utils.getPhoneInfo(context), requestInfo, Utils.getLocale(context), accounts);
        return handleResponse(context, CheckinClient.request(request), info, requestInfo.getDigest());
    }

    interface AccountTokenFetcher {
        String fetchAc2dmToken(Account account, String masterToken) throws IOException;
    }

    static List<CheckinClient.Account> collectCheckinAccounts(
            Context context,
            Account[] accounts,
            AccountManager accountManager,
            AccountTokenFetcher fetcher) throws IOException {
        List<CheckinClient.Account> result = new ArrayList<>();
        if (accounts == null) return result;
        for (Account account : accounts) {
            String masterToken = accountManager.getPassword(account);
            if (masterToken == null || masterToken.isEmpty()) continue;
            try {
                String token = fetcher.fetchAc2dmToken(account, masterToken);
                if (token != null) {
                    result.add(new CheckinClient.Account(account.name, token));
                }
            } catch (NotOkayException e) {
                int status = e.getHttpStatus();
                boolean hiddenDevice = !DeviceAccount.INSTANCE.mayShow(context, account);
                boolean permanentRejection = status >= 400 && status < 500 && status != 408 && status != 429;
                if (!hiddenDevice && !permanentRejection) {
                    throw e;
                }
                // A hidden device account (any HTTP failure) or a permanently rejected account token
                // must not abort periodic check-in for the rest of the phone.
                Log.w(TAG, "Skipping check-in account cookie after HTTP " + status + " (device=" + hiddenDevice + ")");
            }
        }
        return result;
    }

    private static LastCheckinInfo createLastCheckinInfo(CheckinResponse r) {
        return new LastCheckinInfo(
                r.timeMs != null ? r.timeMs : 0L,
                r.androidId != null ? r.androidId: 0L,
                r.securityToken != null ? r.securityToken : 0L,
                r.digest != null ? r.digest: SettingsContract.CheckIn.INITIAL_DIGEST,
                r.versionInfo != null ? r.versionInfo : "",
                r.deviceDataVersionInfo != null ? r.deviceDataVersionInfo : ""
        );
    }

    private static LastCheckinInfo withInitialDigest(LastCheckinInfo info) {
        String digest = SettingsContract.CheckIn.INITIAL_DIGEST;
        if (digest.equals(info.getDigest())) return info;
        return new LastCheckinInfo(info.getLastCheckin(), info.getAndroidId(), info.getSecurityToken(), digest,
                info.getVersionInfo(), info.getDeviceDataVersionInfo());
    }

    /**
     * Cyclon (CYC-3890): true when this phone has a check-in identity whose GServices settings are missing or
     * incomplete (either gservices.db has no matching android_id row, or a prior save left digest at INITIAL_DIGEST).
     */
    static boolean needsGServicesResync(Context context, LastCheckinInfo info) {
        if (info.getAndroidId() <= 0) return false;
        if (SettingsContract.CheckIn.INITIAL_DIGEST.equals(info.getDigest())) return true;
        return !Long.toString(info.getAndroidId()).equals(storedAndroidId(context));
    }

    /**
     * Cyclon (CYC-3890): the identity to check in with, asking for every GServices setting again while gservices.db
     * holds no android_id for it. The digest tells Google which settings the phone already has, so a digest kept
     * without them (a factory-baseline restore, or a check-in that stopped while saving its settings) would otherwise
     * leave gservices.db empty for good. Only the request changes; handleResponse commits the new digest only after
     * the settings save succeeds.
     */
    static LastCheckinInfo forRequest(Context context, LastCheckinInfo info) {
        if (!needsGServicesResync(context, info)) return info;
        return withInitialDigest(info);
    }

    /** The android_id row of gservices.db itself, without the provider's fallback to the check-in identity. */
    private static String storedAndroidId(Context context) {
        DatabaseHelper database = new DatabaseHelper(context);
        try {
            return database.get(ANDROID_ID);
        } catch (RuntimeException e) {
            // Unreadable reads as missing: a full GServices sync is what a new phone gets anyway.
            Log.w(TAG, "GServices not readable: " + e.getClass().getSimpleName());
            return null;
        } finally {
            database.close();
        }
    }

    private static boolean hasOtherSettings(CheckinResponse response) {
        if (response.setting == null) return false;
        for (CheckinResponse.GservicesSetting setting : response.setting) {
            if (setting != null && setting.name != null && !ANDROID_ID.equals(setting.name.utf8())) {
                return true;
            }
        }
        return false;
    }

    private static void setGService(ContentResolver resolver, String name, String value) throws IOException {
        try {
            if (GServices.setString(resolver, name, value) <= 0) {
                throw new IOException("GServices setting not saved");
            }
        } catch (RuntimeException e) {
            throw new IOException("GServices setting not saved: " + e.getClass().getSimpleName());
        }
    }

    /** Null when a factory-baseline restore replaced the identity this check-in was requested for (CYC-2935). */
    static LastCheckinInfo handleResponse(Context context, CheckinResponse response, long requestedFor) throws IOException {
        return handleResponse(context, response, requestedFor, null, null);
    }

    /**
     * Applies [response] only if the stored check-in state still matches [requested], dropping stale concurrent
     * responses from another process (e.g. `:ui` vs main) as well as responses invalidated by a restore.
     */
    static LastCheckinInfo handleResponse(Context context, CheckinResponse response, LastCheckinInfo requested,
                                          String sentDigest) throws IOException {
        boolean dropped = false;
        try {
            LastCheckinInfo saved = handleResponse(context, response, requested.getAndroidId(), requested, sentDigest);
            dropped = saved == null;
            return saved;
        } finally {
            // Outside the check-in lock: a phone without our device account keeps its new ID through a reset (CYC-6132).
            // Also when the settings that came with it could not be saved: the ID was, before them.
            if (!dropped) FactoryBaseline.sealAfterCheckin(context);
        }
    }

    private static LastCheckinInfo handleResponse(Context context, CheckinResponse response, long requestedFor,
                                                  LastCheckinInfo requested, String sentDigest) throws IOException {
        LastCheckinInfo info = createLastCheckinInfo(response);
        boolean hasSettings = hasOtherSettings(response);
        boolean isDiff = Boolean.TRUE.equals(response.settingsDiff);
        boolean sentInitialDigest = SettingsContract.CheckIn.INITIAL_DIGEST.equals(sentDigest);
        return FactoryBaseline.withCheckinLock(context, requestedFor, current -> {
            if (requested != null && !current.equals(requested)) {
                return null;
            }
            if (current.getAndroidId() > 0 && (info.getAndroidId() <= 0
                    || (current.getSecurityToken() != 0L && info.getSecurityToken() == 0L))) {
                throw new IOException("Check-in response missing identity");
            }
            String expectedAndroidId = info.getAndroidId() > 0 ? Long.toString(info.getAndroidId()) : null;
            boolean needsFullSync = expectedAndroidId != null
                    && (SettingsContract.CheckIn.INITIAL_DIGEST.equals(current.getDigest())
                    || !expectedAndroidId.equals(storedAndroidId(context)));
            boolean completesSync = !needsFullSync || (hasSettings && (sentInitialDigest || !isDiff));
            if (!hasSettings) {
                // Cyclon (CYC-3890): keep INITIAL_DIGEST when an empty response answers a full-sync / repair request,
                // so the phone keeps requesting settings until Google returns them.
                LastCheckinInfo toStore = completesSync ? info : withInitialDigest(info);
                FactoryBaseline.writeCheckinInfo(context, toStore);
                return toStore;
            }

            // Cyclon (CYC-3890): persist identity with INITIAL_DIGEST before writing GServices so a crash or
            // failed write mid-loop cannot leave the new digest committed without its settings.
            LastCheckinInfo provisional = withInitialDigest(info);
            FactoryBaseline.writeCheckinInfo(context, provisional);

            ContentResolver resolver = context.getContentResolver();
            for (CheckinResponse.GservicesSetting setting : response.setting) {
                if (setting == null || setting.name == null) continue;
                String name = setting.name.utf8();
                if (ANDROID_ID.equals(name)) continue;
                String value = setting.value_ != null ? setting.value_.utf8() : null;
                setGService(resolver, name, value);
            }
            if (!completesSync) {
                return provisional;
            }
            // Write android_id last so it marks this identity's settings as saved; forRequest resyncs until it is there.
            if (expectedAndroidId != null) {
                setGService(resolver, ANDROID_ID, expectedAndroidId);
            }

            if (!provisional.equals(info)) {
                FactoryBaseline.writeCheckinInfo(context, info);
            }
            return info;
        });
    }
}
