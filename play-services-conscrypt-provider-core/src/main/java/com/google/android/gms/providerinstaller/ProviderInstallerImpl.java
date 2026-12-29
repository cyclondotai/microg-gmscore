/*
 * SPDX-FileCopyrightText: 2020, microG Project Team
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.providerinstaller;

import android.content.Context;
import android.os.Process;
import android.util.Log;

import androidx.annotation.Keep;
import androidx.annotation.VisibleForTesting;

import org.microg.gms.common.PackageUtils;

import java.lang.reflect.Method;
import java.security.NoSuchAlgorithmException;
import java.security.Provider;
import java.security.Security;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import javax.net.ssl.SSLContext;

import static android.os.Build.VERSION.SDK_INT;
import static com.google.android.gms.security.ProviderInstaller.PROVIDER_NAME;

/**
 * Serves Google Play Services' {@code ProviderInstaller} without bundling a stale Conscrypt JNI
 * binary. Android's platform Conscrypt APEX ({@code AndroidOpenSSL}) stays at priority #1 so apps
 * keep the OS's current BoringSSL/TLS 1.3/ML-KEM stack, while a thin delegating {@code GmsCore_OpenSSL}
 * provider is registered immediately after it for callers that look up {@link #PROVIDER_NAME} by name.
 */
@Keep
public class ProviderInstallerImpl {
    private static final String TAG = "ProviderInstaller";
    static final String PLATFORM_PROVIDER_NAME = "AndroidOpenSSL";
    private static final List<String> DISABLED = Collections.singletonList("com.bankid.bus");

    private static final Object lock = new Object();

    private static String getRealSelfPackageName(Context context) {
        String packageName = PackageUtils.packageFromProcessId(context, Process.myPid());
        if (packageName != null && packageName.contains(".")) return packageName;
        try {
            Method getBasePackageName = Context.class.getDeclaredMethod("getBasePackageName");
            packageName = (String) getBasePackageName.invoke(context);
            if (packageName != null) return packageName;
        } catch (Exception ignored) {
        }
        if (SDK_INT >= 29) {
            return context.getOpPackageName();
        }
        Context applicationContext = context.getApplicationContext();
        if (applicationContext != null) {
            return applicationContext.getPackageName();
        }
        return context.getPackageName();
    }

    @Keep
    public static void insertProvider(Context context) {
        String packageName = context != null ? getRealSelfPackageName(context) : "unknown";
        insertProviderForPackage(packageName);
    }

    @VisibleForTesting
    static void insertProviderForPackage(String packageName) {
        try {
            if (DISABLED.contains(packageName)) {
                Log.d(TAG, "Package " + packageName + " is excluded from usage of provider installer");
                return;
            }
            if (Security.getProvider(PROVIDER_NAME) != null) {
                Log.d(TAG, "Provider already inserted in " + packageName);
                return;
            }

            synchronized (lock) {
                if (Security.getProvider(PROVIDER_NAME) != null) {
                    Log.d(TAG, "Provider already inserted in " + packageName);
                    return;
                }

                Provider platformProvider = findPlatformProvider();
                if (platformProvider == null) {
                    Log.w(TAG, "No platform TLS security provider available for " + packageName);
                    return;
                }

                Provider delegatingProvider = new PlatformDelegatingProvider(PROVIDER_NAME, platformProvider);
                int insertPosition = positionAfter(platformProvider);
                int res = insertPosition > 0
                        ? Security.insertProviderAt(delegatingProvider, insertPosition)
                        : Security.addProvider(delegatingProvider);
                if (res != -1) {
                    Log.d(TAG, "Registered platform-delegating security provider " + PROVIDER_NAME
                            + " -> " + platformProvider.getName() + " at position " + res
                            + " for " + packageName);
                } else {
                    Log.w(TAG, "Security provider " + PROVIDER_NAME + " was already installed");
                }
            }
        } catch (Throwable e) {
            Log.w(TAG, e);
        }
    }

    @Keep
    public static void reportRequestStats(Context context, long elapsedRealtimeBeforeLoad, long elapsedRealtimeAfterLoad) {
        Log.d(TAG, "reportRequestStats: " + elapsedRealtimeBeforeLoad + " " + elapsedRealtimeAfterLoad);
        // Ignore stats
    }

    private static Provider findPlatformProvider() {
        Provider androidOpenSsl = Security.getProvider(PLATFORM_PROVIDER_NAME);
        if (androidOpenSsl != null) {
            return androidOpenSsl;
        }
        try {
            return SSLContext.getDefault().getProvider();
        } catch (NoSuchAlgorithmException e) {
            Log.w(TAG, "Could not resolve default SSLContext provider", e);
            return null;
        }
    }

    private static int positionAfter(Provider target) {
        Provider[] providers = Security.getProviders();
        for (int i = 0; i < providers.length; i++) {
            if (providers[i] == target || target.getName().equals(providers[i].getName())) {
                return i + 2; // 1-based JCA position immediately after target
            }
        }
        return -1;
    }

    static final class PlatformDelegatingProvider extends Provider {
        private static final String ALIAS_PREFIX = "Alg.Alias.";

        private final Provider delegate;
        private final Map<Service, Service> wrappedServices = new IdentityHashMap<>();
        private final Map<String, Map<String, String>> attributesByService;
        private final Map<String, List<String>> aliasesByService;

        PlatformDelegatingProvider(String name, Provider delegate) {
            super(name, delegate.getVersion(),
                    "Platform-delegating security provider backed by " + delegate.getName());
            this.delegate = delegate;
            Map<String, Map<String, String>> attrs = new HashMap<>();
            Map<String, List<String>> aliases = new HashMap<>();
            indexServiceMetadata(delegate, attrs, aliases);
            this.attributesByService = attrs;
            this.aliasesByService = aliases;
            for (Service service : delegate.getServices()) {
                putService(wrap(service));
            }
        }

        @Override
        public synchronized Service getService(String type, String algorithm) {
            Service target = delegate.getService(type, algorithm);
            return target != null ? wrap(target) : null;
        }

        private Service wrap(Service target) {
            Service wrapped = wrappedServices.get(target);
            if (wrapped == null) {
                String serviceKey = serviceKey(target.getType(), target.getAlgorithm());
                wrapped = new DelegatingService(
                        this,
                        target,
                        aliasesByService.get(serviceKey),
                        attributesByService.get(serviceKey));
                wrappedServices.put(target, wrapped);
            }
            return wrapped;
        }

        private static String serviceKey(String type, String algorithm) {
            return (type + "." + algorithm).toLowerCase(Locale.US);
        }

        private static void indexServiceMetadata(
                Provider delegate,
                Map<String, Map<String, String>> attributesByService,
                Map<String, List<String>> aliasesByService) {
            for (String key : delegate.stringPropertyNames()) {
                if (key.startsWith(ALIAS_PREFIX)) {
                    String rest = key.substring(ALIAS_PREFIX.length());
                    int dot = rest.indexOf('.');
                    if (dot > 0 && dot < rest.length() - 1) {
                        String type = rest.substring(0, dot);
                        String alias = rest.substring(dot + 1);
                        String algorithm = delegate.getProperty(key);
                        if (algorithm != null && !algorithm.isEmpty()) {
                            String serviceKey = serviceKey(type, algorithm);
                            List<String> list = aliasesByService.get(serviceKey);
                            if (list == null) {
                                list = new ArrayList<>();
                                aliasesByService.put(serviceKey, list);
                            }
                            list.add(alias);
                        }
                    }
                    continue;
                }
                int space = key.indexOf(' ');
                if (space > 0 && space < key.length() - 1) {
                    String serviceKey = key.substring(0, space).toLowerCase(Locale.US);
                    String attrName = key.substring(space + 1);
                    String attrValue = delegate.getProperty(key);
                    if (attrValue != null) {
                        Map<String, String> attrs = attributesByService.get(serviceKey);
                        if (attrs == null) {
                            attrs = new HashMap<>();
                            attributesByService.put(serviceKey, attrs);
                        }
                        attrs.put(attrName, attrValue);
                    }
                }
            }
        }
    }

    private static final class DelegatingService extends Provider.Service {
        private final Provider.Service target;

        DelegatingService(
                Provider provider,
                Provider.Service target,
                List<String> aliases,
                Map<String, String> attributes) {
            super(provider, target.getType(), target.getAlgorithm(), target.getClassName(), aliases, attributes);
            this.target = target;
        }

        @Override
        public Object newInstance(Object constructorParameter) throws NoSuchAlgorithmException {
            return target.newInstance(constructorParameter);
        }

        @Override
        public boolean supportsParameter(Object parameter) {
            return target.supportsParameter(parameter);
        }
    }
}
