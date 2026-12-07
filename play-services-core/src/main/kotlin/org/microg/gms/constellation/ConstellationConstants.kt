/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.constellation

import android.content.Context
import com.google.android.gms.common.Feature
import org.microg.gms.common.PackageUtils
import org.microg.gms.utils.ExtendedPackageInfo

/**
 * Authorizes the live Binder caller for Constellation (155) and Asterism (199): the calling UID must own
 * [declaredPackage], and it must be microG itself or a Google-signed first-party app (matching Play services 26.45).
 * Must be called on the Binder thread while [android.os.Binder.getCallingUid] reflects the caller.
 */
internal fun isFirstPartyConstellationCaller(context: Context, declaredPackage: String): Boolean {
    val caller = try {
        PackageUtils.getAndCheckCallingPackage(context, declaredPackage)
    } catch (e: SecurityException) {
        null
    } ?: return false
    return caller == context.packageName || ExtendedPackageInfo(context, caller).isGooglePackage
}

/**
 * Features Constellation service 155 advertises. Only features whose transactions are implemented are listed:
 * `one_time_verification`, `carrier_auth`, `ts43` and `user_service_account_management` stay out, so their clients
 * fail fast with a missing-feature error instead of reaching a stub.
 */
internal val CONSTELLATION_FEATURES = arrayOf(
    Feature("get_iid_token", 1),
    Feature("get_pnv_capabilities", 1),
    Feature("verify_phone_number", 2),
    Feature("verify_phone_number_local_read", 1),
)

/** Features Asterism service 199 advertises (consent read and write). */
internal val ASTERISM_FEATURES = arrayOf(Feature("asterism_consent", 3))

/** Status codes Play services 26.45 returns from Constellation. */
internal object ConstellationStatusCodes {
    /** The caller is not Play services or a Google-signed app. */
    const val NOT_FIRST_PARTY = 5000
    /** The flow needs a local consent that is missing or expired. */
    const val NO_CONSENT = 5001
    /** The read of already verified numbers failed. */
    const val READ_FAILED = 5002
    /** The Instance ID token or its client signature could not be made. */
    const val IID_FAILED = 5004
    /** The API (or one-time verification) is turned off. */
    const val API_DISABLED = 5005
    /** No network. */
    const val NO_NETWORK = 5006
    /** A full verification ended without a verified number (CommonStatusCodes.INTERNAL_ERROR). */
    const val NO_NUMBER_VERIFIED = 8
}

/** Status codes Play services 26.45 returns from Asterism. */
internal object AsterismStatusCodes {
    const val API_DISABLED = 34500
    const val CALLER_NOT_ALLOWED = 34501
    const val INVALID_ARGUMENT = 34502
    const val INTERNAL_ERROR = 34503
    const val VERIFICATION_ERROR = 34504
    const val NO_NETWORK = 34505
}

/** Google Cloud project numbers Play services registers its own Instance ID tokens for. */
internal object ConstellationProjects {
    /** Constellation's and Asterism's default project (also Google Messages' consent project). */
    const val DEFAULT = 496232013492L
    /** The project the read of verified numbers authenticates with; the same sender microG's GCM-in-GMS uses. */
    const val READ_ONLY = 745476177629L
    /** The project Google Messages asks a token for before RCS provisioning ("GMSCoreIIDToken"). */
    const val MESSAGES_RCS = 466216207879L
}

/** Google's phone device verification backend (gRPC over HTTP/2). */
internal const val PHONE_DEVICE_VERIFICATION_BASE_URL = "https://phonedeviceverification-pa.googleapis.com"

/** Play services' public API key for Google's Android-facing APIs (the key microG's other gRPC clients send too). */
internal const val PHONE_DEVICE_VERIFICATION_API_KEY = "AIzaSyAP-gfH3qvi6vgHZbSYwQ_XHqV_mXHhzIk"

/** Deadline of the read of verified numbers. */
internal const val READ_ONLY_DEADLINE_MILLIS = 30_000L
