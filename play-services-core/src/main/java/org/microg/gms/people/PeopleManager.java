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

import android.accounts.Account;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Log;

import com.google.android.gms.common.Scopes;

import org.json.JSONObject;
import org.microg.gms.auth.AuthManager;
import org.microg.gms.auth.AuthResponse;
import org.microg.gms.common.Constants;
import org.microg.gms.common.Utils;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.URL;
import java.net.URLConnection;

public class PeopleManager {
    private static final String TAG = "GmsPeopleManager";
    public static final String USERINFO_SCOPE = "oauth2:" + Scopes.USERINFO_PROFILE;
    public static final String USERINFO_URL = "https://www.googleapis.com/oauth2/v1/userinfo";
    public static final String REGEX_SEARCH_USER_PHOTO = "https?\\:\\/\\/lh([0-9]*)\\.googleusercontent\\.com/";

    public static String getDisplayName(Context context, String accountName) {
        DatabaseHelper databaseHelper = new DatabaseHelper(context);
        Cursor cursor = databaseHelper.getOwner(accountName);
        String displayName = null;
        try {
            if (cursor.moveToNext()) {
                int idx = cursor.getColumnIndex("display_name");
                if (idx >= 0 && !cursor.isNull(idx)) displayName = cursor.getString(idx);
            }
        } finally {
            cursor.close();
            databaseHelper.close();
        }
        return displayName;
    }

    public static String getGivenName(Context context, String accountName) {
        DatabaseHelper databaseHelper = new DatabaseHelper(context);
        Cursor cursor = databaseHelper.getOwner(accountName);
        String displayName = null;
        try {
            if (cursor.moveToNext()) {
                int idx = cursor.getColumnIndex("given_name");
                if (idx >= 0 && !cursor.isNull(idx)) displayName = cursor.getString(idx);
            }
        } finally {
            cursor.close();
            databaseHelper.close();
        }
        return displayName;
    }

    public static final class OwnerProfile {
        public final String gaiaId;
        public final String displayName;
        public final String givenName;
        public final String familyName;
        public final String avatarUrl;
        public final boolean isDasher;
        public final String dasherDomain;

        public OwnerProfile(String gaiaId, String displayName, String givenName, String familyName, String avatarUrl) {
            this(gaiaId, displayName, givenName, familyName, avatarUrl, false, null);
        }

        public OwnerProfile(String gaiaId, String displayName, String givenName, String familyName, String avatarUrl, boolean isDasher, String dasherDomain) {
            this.gaiaId = gaiaId;
            this.displayName = displayName;
            this.givenName = givenName;
            this.familyName = familyName;
            this.avatarUrl = avatarUrl;
            this.isDasher = isDasher;
            this.dasherDomain = dasherDomain;
        }
    }

    public static OwnerProfile getOwnerProfile(Context context, String accountName) {
        if (accountName == null) return null;
        DatabaseHelper databaseHelper = new DatabaseHelper(context);
        Cursor cursor = databaseHelper.getOwner(accountName);
        try {
            if (cursor.moveToNext()) {
                int dasherIdx = cursor.getColumnIndex("is_dasher");
                boolean isDasher = dasherIdx >= 0 && !cursor.isNull(dasherIdx) && cursor.getInt(dasherIdx) != 0;
                return new OwnerProfile(
                        getNullableString(cursor, "gaia_id"),
                        getNullableString(cursor, "display_name"),
                        getNullableString(cursor, "given_name"),
                        getNullableString(cursor, "family_name"),
                        getNullableString(cursor, "avatar"),
                        isDasher,
                        getNullableString(cursor, "dasher_domain")
                );
            }
            return null;
        } finally {
            cursor.close();
            databaseHelper.close();
        }
    }

    private static String getNullableString(Cursor cursor, String column) {
        int idx = cursor.getColumnIndex(column);
        return (idx >= 0 && !cursor.isNull(idx)) ? cursor.getString(idx) : null;
    }

    public static File getOwnerAvatarFile(Context context, String accountName, boolean network) {
        OwnerProfile profile = getOwnerProfile(context, accountName);
        String url = profile != null ? profile.avatarUrl : null;
        if (url == null && network && accountName != null) {
            Account account = new Account(accountName, org.microg.gms.auth.AuthConstants.DEFAULT_ACCOUNT_TYPE);
            if (accountExists(context, account) && org.microg.gms.cyclon.DeviceAccount.INSTANCE.mayShow(context, account)) {
                loadUserInfo(context, account);
                profile = getOwnerProfile(context, accountName);
                url = profile != null ? profile.avatarUrl : null;
            }
        }
        if (url == null) return null;
        String urlLastPart = url.replaceFirst(REGEX_SEARCH_USER_PHOTO, "");
        File file = new File(context.getCacheDir(), urlLastPart);
        if (!file.getParentFile().mkdirs() && file.exists()) {
            return file;
        }
        if (!network) return null;
        try {
            URLConnection conn = new URL(url).openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(15000);
            conn.setDoInput(true);
            byte[] bytes = Utils.readStreamToEnd(conn.getInputStream());
            File tmp = new File(file.getParentFile(), file.getName() + ".tmp." + System.nanoTime());
            try (FileOutputStream outputStream = new FileOutputStream(tmp)) {
                outputStream.write(bytes);
                outputStream.flush();
            }
            if (!tmp.renameTo(file)) {
                if (!file.delete() || !tmp.renameTo(file)) {
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                    return null;
                }
            }
            return file;
        } catch (Exception e) {
            Log.w(TAG, e);
            return null;
        }

    }

    public static Bitmap getOwnerAvatarBitmap(Context context, String accountName, boolean network) {
        File avaterFile = getOwnerAvatarFile(context, accountName, network);
        if (avaterFile == null) return null;
        return BitmapFactory.decodeFile(avaterFile.getPath());
    }

    private static boolean accountExists(Context context, Account account) {
        try {
            android.accounts.AccountManager am = android.accounts.AccountManager.get(context);
            for (Account existing : am.getAccountsByType(account.type)) {
                if (account.equals(existing)) return true;
            }
        } catch (Exception e) {
            Log.w(TAG, "Unable to verify account existence", e);
        }
        return false;
    }

    public static void updateOwnerAvatar(Context context, String accountName, String newAvatar) {
        try (DatabaseHelper databaseHelper = new DatabaseHelper(context); SQLiteDatabase db = databaseHelper.getWritableDatabase()) {
            ContentValues contentValues = new ContentValues();
            contentValues.put("avatar", newAvatar);
            int rowsAffected = db.update(DatabaseHelper.OWNERS_TABLE, contentValues, "account_name = ?", new String[]{accountName});
            Log.d(TAG, "updateOwnerAvatar affected: " + rowsAffected);
        } catch (Exception e) {
            Log.e(TAG, "Error updating avatar: " + e.getMessage());
        }
        PeopleServiceImpl.notifyDataChanged(accountName, PeopleServiceImpl.DATA_CHANGED_SCOPE_ALL);
        org.microg.gms.mdisync.MdiProfileSyncManager.syncAccountFromCacheByNameAsync(context, accountName);
    }

    public static void upsertOwnerProfile(
            Context context,
            String accountName,
            String gaiaId,
            String displayName,
            String givenName,
            String familyName,
            String avatarUrl,
            boolean isDasher,
            String dasherDomain
    ) {
        if (accountName == null || accountName.isEmpty()) return;
        try (DatabaseHelper databaseHelper = new DatabaseHelper(context)) {
            OwnerProfile existing = getOwnerProfile(context, accountName);
            ContentValues contentValues = new ContentValues();
            contentValues.put("account_name", accountName);
            String effectiveGaia = (gaiaId != null && !gaiaId.isEmpty()) ? gaiaId : (existing != null ? existing.gaiaId : null);
            String effectiveDisplay = (displayName != null && !displayName.isEmpty()) ? displayName : (existing != null ? existing.displayName : null);
            String effectiveGiven = (givenName != null && !givenName.isEmpty()) ? givenName : (existing != null ? existing.givenName : null);
            String effectiveFamily = (familyName != null && !familyName.isEmpty()) ? familyName : (existing != null ? existing.familyName : null);
            String effectiveAvatar = (avatarUrl != null && !avatarUrl.isEmpty()) ? avatarUrl : (existing != null ? existing.avatarUrl : null);
            boolean effectiveDasher = isDasher || (existing != null && existing.isDasher);
            String effectiveDomain = (dasherDomain != null && !dasherDomain.isEmpty()) ? dasherDomain : (existing != null ? existing.dasherDomain : null);
            if (effectiveGaia != null) contentValues.put("gaia_id", effectiveGaia);
            if (effectiveDisplay != null) contentValues.put("display_name", effectiveDisplay);
            if (effectiveGiven != null) contentValues.put("given_name", effectiveGiven);
            if (effectiveFamily != null) contentValues.put("family_name", effectiveFamily);
            if (effectiveAvatar != null) contentValues.put("avatar", effectiveAvatar);
            if (effectiveDasher) contentValues.put("is_dasher", 1);
            if (effectiveDomain != null) contentValues.put("dasher_domain", effectiveDomain);
            long now = System.currentTimeMillis();
            contentValues.put("last_sync_start_time", now);
            contentValues.put("last_sync_finish_time", now);
            contentValues.put("last_successful_sync_time", now);
            contentValues.put("last_full_people_sync_time", now);
            databaseHelper.putOwner(contentValues);
        } catch (Exception e) {
            Log.w(TAG, "Error upserting owner profile", e);
        }
    }

    public static String loadUserInfo(Context context, Account account) {
        try {
            return loadUserInfoInternal(context, account, true);
        } catch (Exception e) {
            Log.w(TAG, e);
            return null;
        }
    }

    /**
     * Refreshes userinfo without posting background "sign in again" resolution notifications
     * and propagates transport/auth failures instead of swallowing them.
     */
    public static String loadUserInfoStrict(Context context, Account account) throws IOException {
        return loadUserInfoInternal(context, account, false);
    }

    private static String loadUserInfoInternal(Context context, Account account, boolean allowBackgroundResolution) throws IOException {
        byte[] bytes = fetchUserInfoBytes(context, account, false, allowBackgroundResolution);
        if (bytes == null) {
            throw new org.microg.gms.common.NotOkayException("Unable to obtain userinfo auth token", 401);
        }
        try {
            JSONObject info = new JSONObject(new String(bytes));
            ContentValues contentValues = new ContentValues();
            contentValues.put("account_name", account.name);
            if (info.has("id")) contentValues.put("gaia_id", info.getString("id"));
            if (info.has("picture")) contentValues.put("avatar", info.getString("picture"));
            if (info.has("name")) contentValues.put("display_name", info.getString("name"));
            if (info.has("given_name")) contentValues.put("given_name", info.getString("given_name"));
            if (info.has("family_name")) contentValues.put("family_name", info.getString("family_name"));
            if (info.has("hd") && !info.isNull("hd")) {
                String hd = info.getString("hd");
                if (!hd.isEmpty()) {
                    contentValues.put("is_dasher", 1);
                    contentValues.put("dasher_domain", hd);
                }
            }
            contentValues.put("last_sync_start_time", System.currentTimeMillis());
            contentValues.put("last_sync_finish_time", System.currentTimeMillis());
            contentValues.put("last_successful_sync_time", System.currentTimeMillis());
            contentValues.put("last_full_people_sync_time", System.currentTimeMillis());
            DatabaseHelper databaseHelper = new DatabaseHelper(context);
            try {
                databaseHelper.putOwner(contentValues);
            } finally {
                databaseHelper.close();
            }
            return contentValues.getAsString("gaia_id");
        } catch (org.json.JSONException e) {
            throw new IOException("Malformed userinfo JSON response", e);
        }
    }

    private static byte[] fetchUserInfoBytes(Context context, Account account, boolean forceRefresh, boolean allowBackgroundResolution) throws IOException {
        String token = getUserInfoAuthKey(context, account, forceRefresh, allowBackgroundResolution);
        if (token == null || token.isEmpty()) return null;
        java.net.HttpURLConnection conn = (java.net.HttpURLConnection) new URL(USERINFO_URL).openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(15000);
        conn.addRequestProperty("Authorization", "Bearer " + token);
        conn.setDoInput(true);
        try {
            int code = conn.getResponseCode();
            if (code == 401 && !forceRefresh) {
                AuthManager authManager = new AuthManager(context, account.name, Constants.GMS_PACKAGE_NAME, USERINFO_SCOPE);
                authManager.invalidateAuthToken();
                return fetchUserInfoBytes(context, account, true, allowBackgroundResolution);
            }
            if (code == 401 || code == 403) {
                throw new org.microg.gms.common.NotOkayException("HTTP " + code + " loading userinfo", code);
            }
            if (code < 200 || code >= 300) {
                throw new IOException("HTTP " + code + " loading userinfo");
            }
            return Utils.readStreamToEnd(conn.getInputStream());
        } finally {
            conn.disconnect();
        }
    }

    public static String getUserInfoAuthKey(Context context, Account account) {
        try {
            return getUserInfoAuthKey(context, account, false, true);
        } catch (IOException e) {
            Log.w(TAG, e);
            return null;
        }
    }

    private static String getUserInfoAuthKey(Context context, Account account, boolean forceRefresh, boolean allowBackgroundResolution) throws IOException {
        AuthManager authManager = new AuthManager(context, account.name, Constants.GMS_PACKAGE_NAME, USERINFO_SCOPE);
        authManager.setPermitted(true);
        String result = forceRefresh ? null : authManager.getAuthToken();
        if (result == null) {
            AuthResponse response = allowBackgroundResolution
                    ? authManager.requestAuthWithBackgroundResolution(false)
                    : authManager.requestAuth(false);
            result = response != null ? response.auth : null;
        }
        return result;
    }
}
