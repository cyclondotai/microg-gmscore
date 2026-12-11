/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.cast.framework.internal;

import android.os.IBinder;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.gms.cast.CastMediaControlIntent;
import com.google.android.gms.cast.framework.ISessionProvider;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The session providers of a client, by the category of the routes they can start a session on.
 */
final class SessionProviders {
    private final Map<String, ISessionProvider> byCategory;

    /**
     * @param binders the {@link ISessionProvider}s by category, as sent by the client
     */
    SessionProviders(@Nullable Map<?, ?> binders) {
        Map<String, ISessionProvider> providers = new LinkedHashMap<>();
        if (binders != null) {
            for (Map.Entry<?, ?> entry : binders.entrySet()) {
                ISessionProvider provider = ISessionProvider.Stub.asInterface((IBinder) entry.getValue());
                if (entry.getKey() != null && provider != null) providers.put((String) entry.getKey(), provider);
            }
        }
        this.byCategory = Collections.unmodifiableMap(providers);
    }

    @NonNull
    Set<String> getCategories() {
        return byCategory.keySet();
    }

    @Nullable
    ISessionProvider get(@Nullable String category) {
        return category != null ? byCategory.get(category) : null;
    }

    /**
     * Finds the session provider for a receiver application.
     * <p>
     * The category has the form {@code CATEGORY_CAST/<application id>/<namespaces>//ALLOW_IPV6}. What follows the
     * application id depends on the version of the Cast SDK, so a category with just the same application id will do.
     */
    @Nullable
    ISessionProvider findForApplication(@Nullable String applicationId, @NonNull List<String> namespaces) {
        if (applicationId == null || applicationId.isEmpty()) return null;
        try {
            ISessionProvider provider = get(namespaces.isEmpty()
                    ? CastMediaControlIntent.categoryForCast(applicationId)
                    : CastMediaControlIntent.categoryForCast(applicationId, namespaces));
            if (provider != null) return provider;
        } catch (IllegalArgumentException e) {
            // Not a category the Cast SDK would accept today, but a client might have
        }
        for (Map.Entry<String, ISessionProvider> entry : byCategory.entrySet()) {
            if (applicationId.equalsIgnoreCase(getApplicationId(entry.getKey()))) return entry.getValue();
        }
        return null;
    }

    @Nullable
    private static String getApplicationId(String category) {
        if (!CastMediaControlIntent.isCategoryForCast(category)) return null;
        int start = CastMediaControlIntent.CATEGORY_CAST.length() + 1;
        int end = category.indexOf('/', start);
        return end < 0 ? category.substring(start) : category.substring(start, end);
    }
}
