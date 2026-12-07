/*
 * SPDX-FileCopyrightText: 2023 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.vending.billing;

import static org.microg.vending.billing.ui.PlayWebViewActivityKt.KEY_WEB_VIEW_ACCOUNT;
import static org.microg.vending.billing.ui.PlayWebViewActivityKt.KEY_WEB_VIEW_ACTION;
import static org.microg.vending.billing.ui.PlayWebViewActivityKt.KEY_WEB_VIEW_OPEN_URL;

import android.accounts.Account;
import android.accounts.AccountManager;
import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.Log;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

import com.android.vending.R;

import org.microg.gms.auth.AuthConstants;
import org.microg.vending.MarketIntentRedirect;
import org.microg.vending.billing.ui.PlayWebViewActivity;
import org.microg.vending.billing.ui.WebViewAction;

import java.util.regex.Pattern;

public class PurchaseActivity extends Activity {
    private static final String TAG = "PurchaseActivity";
    static final String AURORA_STORE_PACKAGE = "com.aurora.store";
    private static final int BACKEND_APPS = 3;
    private static final int DOCUMENT_TYPE_ANDROID_APP = 1;
    private static final Pattern ANDROID_PACKAGE_PATTERN =
            Pattern.compile("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$");

    @VisibleForTesting
    @Nullable
    static String extractAppInstallPackageName(@Nullable Intent intent) {
        if (intent == null) {
            return null;
        }
        if (intent.hasExtra("backend") && intent.getIntExtra("backend", -1) != BACKEND_APPS) {
            return null;
        }
        if (intent.hasExtra("document_type") && intent.getIntExtra("document_type", -1) != DOCUMENT_TYPE_ANDROID_APP) {
            return null;
        }
        String docId = intent.getStringExtra("full_docid");
        if (TextUtils.isEmpty(docId)) {
            docId = intent.getStringExtra("backend_docid");
        }
        if (TextUtils.isEmpty(docId)) {
            return null;
        }
        docId = docId.trim();
        if (docId.startsWith("app:")) {
            docId = docId.substring("app:".length());
        }
        return ANDROID_PACKAGE_PATTERN.matcher(docId).matches() ? docId : null;
    }

    private boolean openAppInAuroraStore(String packageName) {
        Uri marketUri = Uri.parse("market://details?id=" + Uri.encode(packageName));
        Intent auroraIntent = new Intent(Intent.ACTION_VIEW, marketUri);
        auroraIntent.setPackage(AURORA_STORE_PACKAGE);
        if (auroraIntent.resolveActivity(getPackageManager()) != null) {
            try {
                startActivity(auroraIntent);
                return true;
            } catch (Exception e) {
                Log.w(TAG, "Failed opening Aurora Store for " + packageName, e);
            }
        }
        return false;
    }

    private boolean openAppInMarketRedirect(String packageName) {
        Uri marketUri = Uri.parse("market://details?id=" + Uri.encode(packageName));
        Intent redirectIntent = new Intent(this, MarketIntentRedirect.class);
        redirectIntent.setAction(Intent.ACTION_VIEW);
        redirectIntent.setData(marketUri);
        try {
            startActivity(redirectIntent);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "Failed redirecting store install for " + packageName, e);
            return false;
        }
    }

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent incoming = getIntent();
        String appPackage = extractAppInstallPackageName(incoming);
        if (appPackage != null && openAppInAuroraStore(appPackage)) {
            // Gearhead's CarSetupActivityImpl launches PURCHASE via startActivityForResult and
            // treats RESULT_CANCELED (0) as EVENT_APPLICATION_INSTALLATION_FAILED -> ErrorState.
            // Returning RESULT_OK keeps SetupFsm waiting on PackageInstaller.SessionCallback until
            // Aurora finishes installing (trade-off: backing out of Aurora leaves setup waiting
            // until the user disconnects the car).
            setResult(Activity.RESULT_OK);
            finish();
            return;
        }
        String authAccount = incoming != null ? incoming.getStringExtra("authAccount") : null;
        AccountManager accountManager = AccountManager.get(this);
        Account[] accounts = accountManager.getAccountsByType(AuthConstants.DEFAULT_ACCOUNT_TYPE);
        String referralUrl = incoming != null ? incoming.getStringExtra("referral_url") : null;
        if (appPackage != null && (TextUtils.isEmpty(referralUrl) || accounts.length == 0)) {
            if (openAppInMarketRedirect(appPackage)) {
                // Keep default RESULT_CANCELED when Aurora is absent and fallback opens a browser.
                finish();
                return;
            }
        }
        if (!TextUtils.isEmpty(referralUrl) && accounts.length > 0) {
            Account currAccount = null;
            for (Account account : accounts) {
                if (account.name.equals(authAccount)) {
                    currAccount = account;
                    break;
                }
            }
            if (!referralUrl.startsWith("https")) {
                referralUrl = referralUrl.replace("http", "https");
            }
            //Perform host judgment on URLs to prevent risky URLs from being exploited
            if (referralUrl.startsWith("https://play.google.com/store")) {
                Intent intent = new Intent(this, PlayWebViewActivity.class);
                intent.putExtra(KEY_WEB_VIEW_ACTION, WebViewAction.OPEN_GP_PRODUCT_DETAIL.toString());
                intent.putExtra(KEY_WEB_VIEW_OPEN_URL, referralUrl);
                intent.putExtra(KEY_WEB_VIEW_ACCOUNT, currAccount);
                startActivity(intent);
            } else {
                Toast.makeText(this, getString(R.string.pay_disabled), Toast.LENGTH_SHORT).show();
            }
        } else {
            Toast.makeText(this, getString(R.string.pay_disabled), Toast.LENGTH_SHORT).show();
        }
        finish();
    }
}
