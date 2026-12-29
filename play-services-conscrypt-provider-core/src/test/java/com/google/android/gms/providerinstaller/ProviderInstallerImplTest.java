/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.providerinstaller;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.security.Provider;
import java.security.Security;

import javax.net.ssl.SSLContext;

import static com.google.android.gms.security.ProviderInstaller.PROVIDER_NAME;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class ProviderInstallerImplTest {
    private boolean installedSyntheticAndroidOpenSsl;

    @Before
    public void setUp() {
        Security.removeProvider(PROVIDER_NAME);
        installedSyntheticAndroidOpenSsl = false;
    }

    @After
    public void tearDown() {
        Security.removeProvider(PROVIDER_NAME);
        if (installedSyntheticAndroidOpenSsl) {
            Security.removeProvider(ProviderInstallerImpl.PLATFORM_PROVIDER_NAME);
        }
    }

    @Test
    public void registersDelegatingProviderAfterPlatformProviderWithoutDowngradingDefault() throws Exception {
        Provider defaultBefore = SSLContext.getDefault().getProvider();
        assertNotNull(defaultBefore);

        ProviderInstallerImpl.insertProviderForPackage("com.example.app");

        Provider installed = Security.getProvider(PROVIDER_NAME);
        assertNotNull("Expected GmsCore_OpenSSL to be registered", installed);

        int platformIndex = indexOf(defaultBefore.getName());
        int gmsIndex = indexOf(PROVIDER_NAME);
        assertTrue("Platform provider must remain ahead of GmsCore_OpenSSL",
                platformIndex >= 0 && gmsIndex == platformIndex + 1);
        assertEquals(defaultBefore.getName(), SSLContext.getDefault().getProvider().getName());

        SSLContext byName = SSLContext.getInstance("TLS", PROVIDER_NAME);
        assertEquals(PROVIDER_NAME, byName.getProvider().getName());
        byName.init(null, null, null);
        assertNotNull(byName.getSocketFactory());

        assertNotEquals("com.google.android.gms.org.conscrypt.OpenSSLSocketFactoryImpl",
                Security.getProperty("ssl.SocketFactory.provider"));
    }

    @Test
    public void keepsAndroidOpenSslAtPriorityOneAndRegistersImmediatelyAfter() throws Exception {
        Provider jvmTls = SSLContext.getDefault().getProvider();
        if (Security.getProvider(ProviderInstallerImpl.PLATFORM_PROVIDER_NAME) == null) {
            Provider synthetic = new ProviderInstallerImpl.PlatformDelegatingProvider(
                    ProviderInstallerImpl.PLATFORM_PROVIDER_NAME, jvmTls);
            assertEquals(1, Security.insertProviderAt(synthetic, 1));
            installedSyntheticAndroidOpenSsl = true;
        }

        ProviderInstallerImpl.insertProviderForPackage("com.ebay.mobile");

        Provider[] providers = Security.getProviders();
        assertEquals(ProviderInstallerImpl.PLATFORM_PROVIDER_NAME, providers[0].getName());
        assertEquals(PROVIDER_NAME, providers[1].getName());

        SSLContext byName = SSLContext.getInstance("TLS", PROVIDER_NAME);
        assertEquals(PROVIDER_NAME, byName.getProvider().getName());
        byName.init(null, null, null);
        assertNotNull(byName.getSocketFactory());
    }

    @Test
    public void respectsDisabledPackagesAndIsIdempotent() {
        ProviderInstallerImpl.insertProviderForPackage("com.bankid.bus");
        assertNull(Security.getProvider(PROVIDER_NAME));

        ProviderInstallerImpl.insertProviderForPackage("com.example.app");
        Provider first = Security.getProvider(PROVIDER_NAME);
        assertNotNull(first);

        int countBefore = Security.getProviders().length;
        ProviderInstallerImpl.insertProviderForPackage("com.example.app");
        assertSame(first, Security.getProvider(PROVIDER_NAME));
        assertEquals(countBefore, Security.getProviders().length);
    }

    @Test
    public void preservesServiceAttributesAndAliasesInSinglePass() {
        Provider backing = new Provider("BackingTestTLS", 1.0, "Synthetic backing provider") {
            {
                java.util.List<String> aliases = java.util.Collections.singletonList("TLS-TestAlias");
                java.util.Map<String, String> attrs = java.util.Collections.singletonMap("KeySize", "2048");
                putService(new Service(this, "SSLContext", "TLSv1.3", "com.example.FakeSsl", aliases, attrs));
            }
        };

        Provider wrapped = new ProviderInstallerImpl.PlatformDelegatingProvider(PROVIDER_NAME, backing);

        Provider.Service canonical = wrapped.getService("SSLContext", "TLSv1.3");
        assertNotNull(canonical);
        assertSame(wrapped, canonical.getProvider());
        assertEquals("2048", canonical.getAttribute("KeySize"));

        assertEquals("TLSv1.3", wrapped.getProperty("Alg.Alias.SSLContext.TLS-TestAlias"));
        Provider.Service viaAlias = wrapped.getService("SSLContext", "TLS-TestAlias");
        assertSame(canonical, viaAlias);
    }

    private static int indexOf(String name) {
        Provider[] providers = Security.getProviders();
        for (int i = 0; i < providers.length; i++) {
            if (name.equals(providers[i].getName())) {
                return i;
            }
        }
        return -1;
    }
}
