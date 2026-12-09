/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.contactkeys

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri

/** The screens service 382 hands out to apps, as PendingIntents. */
internal interface ContactKeyScreens {
    fun showQrCode(packageName: String?, skipOnboarding: Boolean, callingPackage: String): PendingIntent
    fun scanQrCode(lookupKey: String?, packageName: String?, accountId: String?, skipOnboarding: Boolean, callingPackage: String): PendingIntent
    fun onboarding(nextScreen: String?, lookupKey: String?, packageName: String?, callingPackage: String): PendingIntent

    /** For failed answers: clients read the intent even from those, so it is one that does nothing. */
    fun unavailable(): PendingIntent
}

/**
 * Routes of the key verification screens, in Key Verifier's form (`contactkeys://scan?lookupKey=…&packageName=…&account=…`),
 * so each target has its own data and with it its own PendingIntent.
 */
internal object KeyVerifierRoutes {
    const val SCHEME = "contactkeys"
    const val SHOW = "show"
    const val SCAN = "scan"
    const val ONBOARDING = "onboarding"

    const val PARAM_PACKAGE_NAME = "packageName"
    const val PARAM_LOOKUP_KEY = "lookupKey"
    const val PARAM_ACCOUNT = "account"
    const val PARAM_NEXT = "nextActivity"

    const val EXTRA_SKIP_ONBOARDING = "skipOnboarding"
    const val EXTRA_CALLING_PACKAGE = "callingPackage"

    /** The screens onboarding can lead to. */
    val NEXT_SCREENS = setOf(SHOW, SCAN)

    fun uri(route: String, vararg params: Pair<String, String?>): Uri =
        Uri.Builder().scheme(SCHEME).authority(route).apply { params.forEach { (name, value) -> appendQueryParameter(name, value.orEmpty()) } }.build()

    /** A parameter of [uri]; empty counts as missing. Unreadable data reads as missing too. */
    fun param(uri: Uri?, name: String): String? =
        runCatching { uri?.takeIf { it.isHierarchical }?.getQueryParameter(name) }.getOrNull()?.takeIf { it.isNotEmpty() }

    fun showIntent(context: Context, packageName: String?): Intent =
        Intent(Intent.ACTION_VIEW, uri(SHOW, PARAM_PACKAGE_NAME to packageName)).setClass(context, ShowQrCodeActivity::class.java)

    fun scanIntent(context: Context, lookupKey: String?, packageName: String?, accountId: String?): Intent =
        Intent(Intent.ACTION_VIEW, uri(SCAN, PARAM_LOOKUP_KEY to lookupKey, PARAM_PACKAGE_NAME to packageName, PARAM_ACCOUNT to accountId))
            .setClass(context, ScanQrCodeActivity::class.java)

    fun onboardingIntent(context: Context, nextScreen: String?, lookupKey: String?, packageName: String?): Intent =
        Intent(Intent.ACTION_VIEW, uri(ONBOARDING, PARAM_NEXT to nextScreen, PARAM_LOOKUP_KEY to lookupKey, PARAM_PACKAGE_NAME to packageName))
            .setClass(context, KeyVerifierOnboardingActivity::class.java)
}

/**
 * PendingIntents for microG's own screens. Like Key Verifier's they start a task of their own, out of recents, and
 * return no result. They are immutable, so callers cannot change the target; each screen has its own request code
 * and each target its own data, so intents for two contacts never replace each other.
 */
internal class KeyVerifierIntents(private val context: Context) : ContactKeyScreens {
    override fun showQrCode(packageName: String?, skipOnboarding: Boolean, callingPackage: String) =
        pending(REQUEST_SHOW, KeyVerifierRoutes.showIntent(context, packageName), callingPackage, skipOnboarding)

    override fun scanQrCode(lookupKey: String?, packageName: String?, accountId: String?, skipOnboarding: Boolean, callingPackage: String) =
        pending(REQUEST_SCAN, KeyVerifierRoutes.scanIntent(context, lookupKey, packageName, accountId), callingPackage, skipOnboarding)

    override fun onboarding(nextScreen: String?, lookupKey: String?, packageName: String?, callingPackage: String) =
        pending(REQUEST_ONBOARDING, KeyVerifierRoutes.onboardingIntent(context, nextScreen, lookupKey, packageName), callingPackage, null)

    override fun unavailable(): PendingIntent =
        PendingIntent.getBroadcast(context, 0, Intent(ACTION_UNAVAILABLE).setPackage(context.packageName), PendingIntent.FLAG_IMMUTABLE)

    private fun pending(requestCode: Int, intent: Intent, callingPackage: String, skipOnboarding: Boolean?): PendingIntent {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            .putExtra(KeyVerifierRoutes.EXTRA_CALLING_PACKAGE, callingPackage)
        if (skipOnboarding != null) intent.putExtra(KeyVerifierRoutes.EXTRA_SKIP_ONBOARDING, skipOnboarding)
        return PendingIntent.getActivity(context, requestCode, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    companion object {
        const val REQUEST_SHOW = 3820
        const val REQUEST_SCAN = 3821
        const val REQUEST_ONBOARDING = 3822
        const val ACTION_UNAVAILABLE = "org.microg.gms.contactkeys.UNAVAILABLE"
    }
}
