/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */
package com.google.android.gms.asterism;

import org.microg.gms.common.Hide;

/** Asterism client and consent values shared by the request and response classes. */
@Hide
public final class AsterismClient {
    /** Google Messages (RCS / "am_profiles" phone number verification). */
    public static final int MESSAGES = 1;
    /** The second client Play services 26.45 accepts; which app uses it is not known. */
    public static final int CLIENT_2 = 2;

    public static final int CONSENT_UNKNOWN = 0;
    public static final int CONSENT_CONSENTED = 1;
    public static final int CONSENT_NOT_CONSENTED = 2;
    /** A declined consent as Messages may send it; stored as {@link #CONSENT_NOT_CONSENTED}. */
    public static final int CONSENT_NOT_CONSENTED_ALT = 3;

    private AsterismClient() {
    }

    public static boolean isKnown(int client) {
        return client == MESSAGES || client == CLIENT_2;
    }
}
