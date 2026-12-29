/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.dynamite.descriptors.com.google.android.gms.cronet_dynamite;

import android.content.Context;

import org.chromium.net.ICronetEngineBuilder;
import org.chromium.net.impl.ImplVersion;
import org.chromium.net.impl.NativeCronetEngineBuilderImpl;
import org.junit.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Modifier;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ModuleDescriptorTest {
    @Test
    public void bundlesChromium155CronetImplementation() throws Exception {
        assertEquals("155.0.8059.16", ImplVersion.getCronetVersion());
        assertTrue(ImplVersion.getApiLevel() >= 49);
        assertTrue(ICronetEngineBuilder.class.isAssignableFrom(NativeCronetEngineBuilderImpl.class));
        Constructor<NativeCronetEngineBuilderImpl> ctor =
                NativeCronetEngineBuilderImpl.class.getConstructor(Context.class);
        assertTrue(Modifier.isPublic(ctor.getModifiers()));
    }

    @Test
    public void mergedClassesCoverCronetPublicApiWithoutImplementationClasses() {
        List<String> merged = ModuleDescriptor.MERGED_CLASSES;
        Set<String> unique = new HashSet<>(merged);
        assertEquals("MERGED_CLASSES must not contain duplicates", merged.size(), unique.size());

        String[] requiredApiClasses = {
                "org.chromium.net.ApiVersion",
                "org.chromium.net.ConnectionMigrationOptions",
                "org.chromium.net.CronetEngine",
                "org.chromium.net.CronetProvider",
                "org.chromium.net.DnsOptions",
                "org.chromium.net.ExperimentalOptionsTranslator",
                "org.chromium.net.ICronetEngineBuilder",
                "org.chromium.net.Proxy",
                "org.chromium.net.ProxyOptions",
                "org.chromium.net.QuicOptions",
                "org.chromium.net.UrlRequest",
                "org.chromium.net.UrlResponseInfo"
        };
        for (String cls : requiredApiClasses) {
            assertTrue("Missing public API class in MERGED_CLASSES: " + cls, unique.contains(cls));
        }

        assertFalse(unique.contains("org.chromium.net.impl.NativeCronetProvider"));
        assertFalse(unique.contains("org.chromium.net.impl.NativeCronetEngineBuilderImpl"));
        assertFalse(unique.contains("org.chromium.net.AndroidNetworkLibrary"));
        assertFalse(unique.contains("org.chromium.net.VersionSafeProxyOptions"));
    }
}
