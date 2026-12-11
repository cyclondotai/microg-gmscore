/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.cast.framework.internal;

import android.content.Context;
import android.content.SharedPreferences;
import android.preference.PreferenceManager;
import android.text.TextUtils;
import android.util.Log;

import androidx.annotation.Nullable;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * Remembers the session of a client, so that it can be resumed after its process died. Uses the same preference of the
 * client as Google Play Services.
 */
final class SavedSession {
    private static final String TAG = "CastSavedSession";
    private static final String PREFERENCE = "googlecast-savedSessionState";
    private static final String KEY_CATEGORY = "CATEGORY";
    private static final String KEY_REQUESTED_ROUTE_ID = "DISCOVERED_ROUTE_ID";
    private static final String KEY_ROUTE_ID = "SELECTED_ROUTE_ID";
    private static final String KEY_SESSION_ID = "SESSION_ID";

    static final class State {
        final String category;
        final String requestedRouteId;
        final String routeId;
        final String sessionId;

        State(String category, String requestedRouteId, String routeId, String sessionId) {
            this.category = category;
            this.requestedRouteId = requestedRouteId;
            this.routeId = routeId;
            this.sessionId = sessionId;
        }

        boolean isComplete() {
            return !TextUtils.isEmpty(category) && !TextUtils.isEmpty(requestedRouteId) && !TextUtils.isEmpty(routeId) && !TextUtils.isEmpty(sessionId);
        }
    }

    private final SharedPreferences preferences;

    SavedSession(Context context) {
        this.preferences = PreferenceManager.getDefaultSharedPreferences(context);
    }

    @Nullable
    State load() {
        try {
            String json = preferences.getString(PREFERENCE, null);
            if (TextUtils.isEmpty(json)) return null;
            JSONObject object = new JSONObject(json);
            State state = new State(object.optString(KEY_CATEGORY), object.optString(KEY_REQUESTED_ROUTE_ID), object.optString(KEY_ROUTE_ID), object.optString(KEY_SESSION_ID));
            return state.isComplete() ? state : null;
        } catch (JSONException | ClassCastException e) {
            Log.w(TAG, "Invalid saved session", e);
            return null;
        }
    }

    void save(State state) {
        if (!state.isComplete()) return;
        try {
            JSONObject object = new JSONObject();
            object.put(KEY_CATEGORY, state.category);
            object.put(KEY_REQUESTED_ROUTE_ID, state.requestedRouteId);
            object.put(KEY_ROUTE_ID, state.routeId);
            object.put(KEY_SESSION_ID, state.sessionId);
            preferences.edit().putString(PREFERENCE, object.toString()).apply();
        } catch (JSONException e) {
            Log.w(TAG, "Failed to save session", e);
        }
    }

    void clear() {
        if (preferences.contains(PREFERENCE)) preferences.edit().remove(PREFERENCE).apply();
    }
}
