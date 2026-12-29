/*
 * SPDX-FileCopyrightText: 2015 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.auth.loginservice;

import org.microg.gms.cyclon.DeviceAccount;
import android.accounts.AbstractAccountAuthenticator;
import android.accounts.Account;
import android.accounts.AccountAuthenticatorResponse;
import android.accounts.AccountManager;
import android.accounts.NetworkErrorException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.util.Base64;
import android.util.Log;

import com.google.android.gms.common.internal.CertData;
import org.microg.gms.accountaction.ErrorResolverKt;
import org.microg.gms.accountaction.Reauthenticate;
import org.microg.gms.accountaction.Resolution;
import org.microg.gms.auth.*;
import org.microg.gms.auth.login.LoginActivity;
import org.microg.gms.common.NotOkayException;
import org.microg.gms.common.PackageUtils;
import org.microg.gms.auth.AuthResponse;
import org.microg.gms.ui.UnpackingRedirectActivity;
import org.microg.gms.utils.PackageManagerUtilsKt;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;

import static android.accounts.AccountManager.*;
import static android.os.Build.VERSION.SDK_INT;
import static org.microg.gms.auth.AskPermissionActivity.EXTRA_FROM_ACCOUNT_MANAGER;

public class AccountAuthenticator extends AbstractAccountAuthenticator {
    private static final String TAG = "GmsAuthenticator";
    public static final String KEY_OVERRIDE_PACKAGE = "overridePackage";
    public static final String KEY_OVERRIDE_CERTIFICATE = "overrideCertificate";
    private final Context context;

    public AccountAuthenticator(Context context) {
        super(context);
        this.context = context;
    }

    @Override
    public Bundle editProperties(AccountAuthenticatorResponse response, String accountType) {
        Log.d(TAG, "editProperties: " + accountType);
        throw new UnsupportedOperationException();
    }

    @Override
    public Bundle addAccount(AccountAuthenticatorResponse response, String accountType, String authTokenType, String[] requiredFeatures, Bundle options) throws NetworkErrorException {
        final Bundle result = new Bundle();
        if (accountType.equals(AuthConstants.DEFAULT_ACCOUNT_TYPE)) {
            final Intent i = new Intent(context, LoginActivity.class);
            i.putExtras(options);
            i.putExtra(LoginActivity.EXTRA_TMPL, LoginActivity.TMPL_NEW_ACCOUNT);
            i.putExtra(KEY_ACCOUNT_AUTHENTICATOR_RESPONSE, response);
            result.putParcelable(KEY_INTENT, i);
            return result;
        } else if (accountType.equals(AuthConstants.WORK_ACCOUNT_TYPE)) {
            result.putInt(AccountManager.KEY_ERROR_CODE, AccountManager.ERROR_CODE_UNSUPPORTED_OPERATION);
            result.putString(AccountManager.KEY_ERROR_MESSAGE, context.getString(org.microg.gms.auth.workaccount.R.string.auth_work_authenticator_add_manual_error));
        } else {
            result.putInt(AccountManager.KEY_ERROR_CODE, AccountManager.ERROR_CODE_UNSUPPORTED_OPERATION);
        }
        return result;
    }

    @Override
    public Bundle confirmCredentials(AccountAuthenticatorResponse response, Account account, Bundle options) throws NetworkErrorException {
        Log.d(TAG, "confirmCredentials: " + account + ", " + options);
        final Bundle result = new Bundle();
        result.putBoolean(AccountManager.KEY_BOOLEAN_RESULT, true);
        return result;
    }

    @Override
    public Bundle getAccountRemovalAllowed(AccountAuthenticatorResponse response, Account account) throws NetworkErrorException {
        if (account.type.equals(AuthConstants.WORK_ACCOUNT_TYPE)) {
            final Bundle result = new Bundle();
            result.putBoolean(AccountManager.KEY_BOOLEAN_RESULT, SDK_INT < 22);
            return result;
        }
        return super.getAccountRemovalAllowed(response, account);
    }

    public boolean isPackageOverrideAllowed(Account account, String requestingPackage, String overridePackage, CertData overrideCertificate) {
        // Always allow for self package
        if (requestingPackage.equals(context.getPackageName())) return true;
        // The image's own app store, as the Play Store needs no approval on a Pixel.
        if (isImageStore(context, requestingPackage, overridePackage)) return true;
        String requestingDigestString = PackageManagerUtilsKt.toHexString(PackageManagerUtilsKt.digest(PackageManagerUtilsKt.getCertificates(context.getPackageManager(), requestingPackage).get(0), "SHA-256"), "");
        String overrideCertificateDigestString = PackageManagerUtilsKt.toHexString(PackageManagerUtilsKt.digest(overrideCertificate, "SHA-256"), "");
        String overrideUserDataKey = "override." + requestingPackage + ":" + requestingDigestString + ":" + overridePackage + ":" + overrideCertificateDigestString;
        String hasOverride = AccountManager.get(context).getUserData(account, overrideUserDataKey);
        return "1".equals(hasOverride);
    }

    /** App stores the Cyclon image ships, which act as the Play Store with the phone's account (CYC-838 fallback). */
    static final List<String> IMAGE_STORES = Arrays.asList("com.aurora.store");

    /** The Play Store's own token, the one the image's store asks for as the Play Store. */
    static final String PLAY_STORE_TOKEN = "oauth2:https://www.googleapis.com/auth/googleplay";

    /**
     * Whether the image's store asks for the Play Store's own token as the Play Store, which then needs no consent even
     * with "Trust Google" off, as the Play Store asks no one on a Pixel (CYC-969). Any other token still asks.
     */
    static boolean isImageStorePlayToken(Context context, String requestingPackage, String overridePackage, String authTokenType) {
        return PLAY_STORE_TOKEN.equals(authTokenType) && isImageStore(context, requestingPackage, overridePackage);
    }

    /** Records the grant for [authManager] (its account type set) when [isImageStorePlayToken], as tapping Allow would. */
    static void grantImageStorePlayToken(Context context, AuthManager authManager, String requestingPackage, String overridePackage,
            String authTokenType) {
        if (isImageStorePlayToken(context, requestingPackage, overridePackage, authTokenType) && !authManager.isPermitted()) {
            authManager.setPermitted(true);
        }
    }

    /**
     * Whether [requestingPackage] is an app store the image ships, asking to act as the Play Store. A system app can
     * only be updated with the signing identity of its preinstalled APK, so the package name of a system app identifies
     * the image's own copy.
     */
    static boolean isImageStore(Context context, String requestingPackage, String overridePackage) {
        if (!IMAGE_STORES.contains(requestingPackage) || !"com.android.vending".equals(overridePackage)) return false;
        return isSystemImageStore(context, requestingPackage);
    }

    private static boolean isSystemImageStore(Context context, String packageName) {
        try {
            ApplicationInfo info = context.getPackageManager().getApplicationInfo(packageName, 0);
            return (info.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    /**
     * CYC-3889: Grants the image's preinstalled app store(s) visibility to an owner's Google account so Aurora can
     * enumerate and fetch Play tokens for accounts Switch passes by name, even when default account visibility is off.
     * Cyclon's hidden device account is never exposed.
     */
    public static void grantImageStoreAccountVisibility(Context context, AccountManager accountManager, Account account) {
        if (SDK_INT < 26 || account == null || !DeviceAccount.INSTANCE.mayShow(context, account)) return;
        for (String storePackage : IMAGE_STORES) {
            if (!isSystemImageStore(context, storePackage)) continue;
            try {
                if (accountManager.getAccountVisibility(account, storePackage) != VISIBILITY_VISIBLE) {
                    accountManager.setAccountVisibility(account, storePackage, VISIBILITY_VISIBLE);
                }
            } catch (Exception e) {
                Log.w(TAG, "Failed to grant account visibility to " + storePackage, e);
            }
        }
    }

    @Override
    public Bundle getAuthToken(AccountAuthenticatorResponse response, Account account, String authTokenType, Bundle options) throws NetworkErrorException {
        options.keySet();
        boolean contactsRequest = org.microg.gms.people.sync.ContactsDiagnostics.isContactsService(authTokenType);
        if (!contactsRequest) Log.d(TAG, "getAuthToken: " + account + ", " + authTokenType + ", " + options);
        String app = options.getString(KEY_ANDROID_PACKAGE_NAME);
        app = PackageUtils.getAndCheckPackage(context, app, options.getInt(KEY_CALLER_UID), options.getInt(KEY_CALLER_PID));
        AuthManager authManager;
        if (app == null) {
            Bundle result = new Bundle();
            result.putInt(KEY_ERROR_CODE, ERROR_CODE_BAD_REQUEST);
            return result;
        }
        if (!app.equals(context.getPackageName()) && !DeviceAccount.INSTANCE.mayShow(context, account)) {
            // Cyclon's device account belongs to microG alone (CYC-927), whatever package the caller says it acts
            // for: decided on the verified caller, before any package override, consent screen or earlier grant.
            Bundle result = new Bundle();
            result.putInt(KEY_ERROR_CODE, ERROR_CODE_BAD_ARGUMENTS);
            result.putString(KEY_ERROR_MESSAGE, "Account unavailable");
            return result;
        }
        if (options.containsKey(KEY_OVERRIDE_PACKAGE) || options.containsKey(KEY_OVERRIDE_CERTIFICATE)) {
            String overridePackage = options.getString(KEY_OVERRIDE_PACKAGE, app);
            byte[] overrideCertificateBytes = options.getByteArray(KEY_OVERRIDE_CERTIFICATE);
            CertData overrideCert;
            if (overrideCertificateBytes != null) {
                overrideCert = new CertData(overrideCertificateBytes);
            } else {
                overrideCert = PackageManagerUtilsKt.getCertificates(context.getPackageManager(), app).get(0);
            }
            if (isPackageOverrideAllowed(account, app, overridePackage, overrideCert)) {
                authManager = new AuthManager(context, account.name, overridePackage, authTokenType);
                authManager.setPackageSignature(PackageManagerUtilsKt.toHexString(PackageManagerUtilsKt.digest(overrideCert, "SHA1"), ""));
                // The account type first: AuthManager keeps the first account it builds (com.google.work requests).
                authManager.setAccountType(account.type);
                grantImageStorePlayToken(context, authManager, app, overridePackage, authTokenType);
            } else {
                Bundle result = new Bundle();
                Intent i = new Intent(context, AskPackageOverrideActivity.class);
                i.putExtra(KEY_ACCOUNT_AUTHENTICATOR_RESPONSE, response);
                i.putExtra(KEY_ANDROID_PACKAGE_NAME, app);
                i.putExtra(KEY_ACCOUNT_TYPE, account.type);
                i.putExtra(KEY_ACCOUNT_NAME, account.name);
                i.putExtra(KEY_AUTHTOKEN, authTokenType);
                i.putExtra(KEY_CALLER_UID, options.getInt(KEY_CALLER_UID));
                i.putExtra(KEY_CALLER_PID, options.getInt(KEY_CALLER_PID));
                i.putExtra(KEY_OVERRIDE_PACKAGE, overridePackage);
                i.putExtra(KEY_OVERRIDE_CERTIFICATE, overrideCert.getBytes());
                result.putParcelable(KEY_INTENT, UnpackingRedirectActivity.exposeUniqueIntent(context, i));
                return result;
            }
        } else {
            authManager = new AuthManager(context, account.name, app, authTokenType);
        }
        authManager.setAccountType(account.type);
        try {
            AuthResponse res = requestAuthForAccountManager(authManager, account, true);
            backfillServices(AccountManager.get(context), account, res.services);
            if (contactsRequest) Log.i("GmsContactSync", "stage=authorization token_present=" + (res.auth != null));
            if (res.auth != null) {
                Bundle result = new Bundle();
                result.putString(KEY_ACCOUNT_TYPE, account.type);
                result.putString(KEY_ACCOUNT_NAME, account.name);
                result.putString(KEY_AUTHTOKEN, res.auth);
                return result;
            } else {
                if (!DeviceAccount.INSTANCE.mayShow(context, account)) {
                    Bundle result = new Bundle();
                    result.putInt(KEY_ERROR_CODE, ERROR_CODE_BAD_ARGUMENTS);
                    result.putString(KEY_ERROR_MESSAGE, "Account unavailable");
                    return result;
                }
                Bundle result = new Bundle();
                Intent i = new Intent(context, AskPermissionActivity.class);
                i.putExtra(KEY_ACCOUNT_AUTHENTICATOR_RESPONSE, response);
                i.putExtra(KEY_ANDROID_PACKAGE_NAME, app);
                i.putExtra(KEY_ACCOUNT_TYPE, account.type);
                i.putExtra(KEY_ACCOUNT_NAME, account.name);
                i.putExtra(KEY_AUTHTOKEN, authTokenType);
                i.putExtra(KEY_CALLER_UID, options.getInt(KEY_CALLER_UID));
                i.putExtra(KEY_CALLER_PID, options.getInt(KEY_CALLER_PID));
                i.putExtra(EXTRA_FROM_ACCOUNT_MANAGER, true);
                i.putExtra(AskPermissionActivity.EXTRA_CONSENT_DATA, (byte[]) null);
                try {
                    if (res.consentDataBase64 != null)
                        i.putExtra(AskPermissionActivity.EXTRA_CONSENT_DATA, Base64.decode(res.consentDataBase64, Base64.URL_SAFE));
                } catch (Exception e) {
                    Log.w(TAG, "Can't decode consent data: ", e);
                }
                result.putParcelable(KEY_INTENT, UnpackingRedirectActivity.exposeUniqueIntent(context, i));
                return result;
            }
        } catch (ReauthenticationRequiredException e) {
            if (!DeviceAccount.INSTANCE.mayShow(context, account)) {
                Bundle result = new Bundle();
                result.putInt(KEY_ERROR_CODE, ERROR_CODE_BAD_ARGUMENTS);
                result.putString(KEY_ERROR_MESSAGE, "Account unavailable");
                return result;
            }
            if (contactsRequest) Log.w("GmsContactSync", "stage=authorization resolution=REAUTHENTICATE");
            else Log.w(TAG, "Re-authentication required for account " + account.name, e);
            return createReAuthIntentResult(response, account, options);
        } catch (Exception e) {
            if (contactsRequest) {
                Log.w("GmsContactSync", "stage=authorization error=UNKNOWN");
                throw new NetworkErrorException("Contacts authorization failed");
            }
            Log.w(TAG, e);
            throw new NetworkErrorException(e);
        }
    }

    private AuthResponse requestAuthForAccountManager(AuthManager authManager, Account account, boolean legacy) throws IOException, ReauthenticationRequiredException {
        try {
            return authManager.requestAuth(legacy);
        } catch (NotOkayException e) {
            if (org.microg.gms.people.sync.ContactsDiagnostics.isContactsService(authManager.getService())) {
                String safeError = org.microg.gms.people.sync.ContactsDiagnostics.authError(e.getMessage());
                Log.w("GmsContactSync", "stage=authorization error=" + safeError + " http_status=" + e.getHttpStatus());
                // The shared resolver logs its argument. Never hand it an auth
                // body that may contain a browser challenge URL or credentials.
                if ("UNKNOWN".equals(safeError)) throw new IOException("Contacts authorization failed");
                e = new NotOkayException("Error=" + safeError, e.getHttpStatus());
            }
            if (e.getMessage() != null) {
                Resolution errorResolution = ErrorResolverKt.resolveAuthErrorMessage(context, e.getMessage());
                if (errorResolution instanceof Reauthenticate) {
                    throw new ReauthenticationRequiredException(e);
                }
                if (errorResolution != null) {
                    AuthResponse response = ErrorResolverKt.initiateFromBackgroundBlocking(
                            errorResolution,
                            context,
                            account,
                            () -> authManager.requestAuth(legacy)
                    );
                    if (response == null) throw new IOException(e);
                    return response;
                }
            }
            throw new IOException(e);
        }
    }

    private Bundle createReAuthIntentResult(AccountAuthenticatorResponse response, Account account, Bundle options) {
        Bundle result = new Bundle();
        Intent intent = new Intent(context, LoginActivity.class);
        if (options != null) intent.putExtras(options);
        intent.removeExtra(LoginActivity.EXTRA_TOKEN);
        intent.removeExtra(LoginActivity.EXTRA_EMAIL);
        intent.putExtra(KEY_ACCOUNT_AUTHENTICATOR_RESPONSE, response);
        intent.putExtra(KEY_ACCOUNT_TYPE, account.type);
        intent.putExtra(KEY_ACCOUNT_NAME, account.name);
        intent.putExtra(LoginActivity.EXTRA_RE_AUTH_ACCOUNT, account);
        result.putParcelable(KEY_INTENT, intent);
        return result;
    }

    private static class ReauthenticationRequiredException extends Exception {
        ReauthenticationRequiredException(Throwable cause) {
            super(cause);
        }
    }

    @Override
    public String getAuthTokenLabel(String authTokenType) {
        Log.d(TAG, "getAuthTokenLabel: " + authTokenType);
        return null;
    }

    @Override
    public Bundle hasFeatures(AccountAuthenticatorResponse response, Account account, String[] features) throws NetworkErrorException {
        Log.d(TAG, "hasFeatures: " + account + ", " + Arrays.toString(features));
        AccountManager accountManager = AccountManager.get(context);
        boolean res = hasFeatures(accountManager.getUserData(account, SERVICES), features);
        if (!res) Log.d(TAG, "Features " + Arrays.toString(features) + " not supported");
        Bundle result = new Bundle();
        result.putBoolean(KEY_BOOLEAN_RESULT, res);
        return result;
    }

    static final String SERVICES = "services";
    /** Google Calendar's service feature: assumed only while an account has no services list yet (token-only or older sign-in). */
    private static final String CALENDAR_SERVICE = "service_cl";

    /**
     * Whether an account with the Google services list {@code services} (its "services" user data, comma separated) has
     * {@code features}: "service_X" asks for service X, any other feature for itself. Google Calendar's sync asks for
     * "service_cl" and marks an account it is not given not syncable for com.android.calendar, which stops every calendar
     * adapter for it (CYC-2073). An account signed in without a services list (added with only its token, or by an older
     * build) falls back only for {@value #CALENDAR_SERVICE}; every other feature stays unknown until backfilled.
     */
    static boolean hasFeatures(String services, String[] features) {
        if (features == null) return true;
        boolean known = services != null && !services.trim().isEmpty();
        List<String> servicesList = new java.util.ArrayList<>();
        if (known) for (String service : services.split(",")) servicesList.add(service.trim());
        for (String feature : features) {
            if (feature == null) continue;
            if (!known) {
                if (!CALENDAR_SERVICE.equals(feature)) return false;
                continue;
            }
            String name = feature.startsWith("service_") ? feature.substring(8) : feature;
            if (!servicesList.contains(name)) return false;
        }
        return true;
    }

    /** Records the services list of a Google sign-in or token response for an account that has none yet; a list already
     * stored is never replaced. */
    public static void backfillServices(AccountManager accountManager, Account account, String services) {
        if (account == null || services == null || services.trim().isEmpty()) return;
        try {
            String stored = accountManager.getUserData(account, SERVICES);
            if (stored == null || stored.trim().isEmpty()) accountManager.setUserData(account, SERVICES, services);
        } catch (Exception e) {
            Log.w(TAG, "Could not record the account's services", e);
        }
    }

    @Override
    public Bundle updateCredentials(AccountAuthenticatorResponse response, Account account, String authTokenType, Bundle options) throws NetworkErrorException {
        Log.d(TAG, "updateCredentials: " + authTokenType);
        if (account == null || !Arrays.asList(AccountManager.get(context).getAccountsByType(account.type)).contains(account)
                || !DeviceAccount.INSTANCE.mayShow(context, account)) {
            // GMS answers an account it cannot see without a workflow.
            Bundle notVisible = new Bundle();
            notVisible.putBoolean(KEY_BOOLEAN_RESULT, false);
            notVisible.putInt(AccountManager.KEY_ERROR_CODE, AccountManager.ERROR_CODE_CANCELED); // 4, as in GMS
            notVisible.putString(AccountManager.KEY_ERROR_MESSAGE, "account not visible to app");
            return notVisible;
        }
        // The sign-in screen re-authenticates the account in place and answers the response with
        // authAccount and accountType (or ERROR_CODE_BAD_REQUEST when the account is not on this phone).
        Bundle result = createReAuthIntentResult(response, account, options != null ? options : new Bundle());
        Intent intent = result.getParcelable(KEY_INTENT);
        result.putParcelable(KEY_INTENT, UnpackingRedirectActivity.exposeUniqueIntent(context, intent));
        return result;
    }
}
