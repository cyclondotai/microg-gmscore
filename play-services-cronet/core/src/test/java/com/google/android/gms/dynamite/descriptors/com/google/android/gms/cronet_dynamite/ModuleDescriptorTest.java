/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.dynamite.descriptors.com.google.android.gms.cronet_dynamite;

import android.content.Context;

import org.chromium.net.ICronetEngineBuilder;
import org.chromium.net.impl.ImplVersion;
import org.chromium.net.impl.NativeCronetEngineBuilderImpl;
import org.chromium.net.impl.ProxyOptionsReflect;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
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

    @Test
    public void strippedJarMatchesMergedClassesAndRemovesForbiddenMethodRefs() throws Exception {
        String strippedPath = System.getProperty("cronet.stripped.jar");
        String topLevelProp = System.getProperty("cronet.public.api.top.level");
        assertNotNull("Expected cronet.stripped.jar system property", strippedPath);
        assertNotNull("Expected cronet.public.api.top.level system property", topLevelProp);

        List<String> gradleMerged = new ArrayList<>();
        for (String simpleName : topLevelProp.split(",")) {
            if (!simpleName.isEmpty()) {
                gradleMerged.add("org.chromium.net." + simpleName);
            }
        }
        assertEquals("Gradle cronetPublicApiTopLevel must match ModuleDescriptor.MERGED_CLASSES",
                ModuleDescriptor.MERGED_CLASSES, gradleMerged);

        Set<String> forbiddenMethodRefs = new HashSet<>(Arrays.asList(
                "org/chromium/net/ICronetEngineBuilder.getLogCronetInitializationRef:()J",
                "org/chromium/net/QuicException.getConnectionCloseSource:()I",
                "org/chromium/net/ProxyOptions.getProxyList:()Ljava/util/List;",
                "org/chromium/net/Proxy.getScheme:()I",
                "org/chromium/net/Proxy.getHost:()Ljava/lang/String;",
                "org/chromium/net/Proxy.getPort:()I",
                "org/chromium/net/Proxy.getExecutor:()Ljava/util/concurrent/Executor;",
                "org/chromium/net/Proxy.getCallback:()Lorg/chromium/net/Proxy$HttpConnectCallback;"
        ));

        int classCount = 0;
        int proxyReflectRefCount = 0;
        File strippedJar = new File(strippedPath);
        assertTrue("Stripped jar must exist: " + strippedPath, strippedJar.isFile());

        try (ZipFile zip = new ZipFile(strippedJar)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (!name.endsWith(".class")) {
                    continue;
                }
                classCount++;
                assertFalse("apihelpers class leaked into stripped jar: " + name,
                        name.startsWith("org/chromium/net/apihelpers/"));
                for (String merged : ModuleDescriptor.MERGED_CLASSES) {
                    String internal = merged.replace('.', '/');
                    assertFalse("Public API class leaked into stripped jar: " + name,
                            name.equals(internal + ".class")
                                    || name.startsWith(internal + "$")
                                    || name.equals(internal + "-IA.class"));
                }

                Set<String> methodRefs = readMethodRefs(readAllBytes(zip.getInputStream(entry)));
                for (String forbidden : forbiddenMethodRefs) {
                    assertFalse("Forbidden unretargeted reference " + forbidden + " in " + name,
                            methodRefs.contains(forbidden));
                }
                for (String ref : methodRefs) {
                    if (ref.startsWith("org/chromium/net/impl/ProxyOptionsReflect.")) {
                        proxyReflectRefCount++;
                    }
                }
            }
        }

        assertTrue("Expected hundreds of impl classes in stripped jar, got " + classCount, classCount > 400);
        assertTrue("Expected rewritten ProxyOptionsReflect references in stripped jar", proxyReflectRefCount >= 6);
    }

    @Test
    public void versionSafeProxyOptionsWorksAcrossSplitDynamiteClassLoaders() throws Exception {
        String strippedPath = System.getProperty("cronet.stripped.jar");
        String upstreamAarPath = System.getProperty("cronet.upstream.aar");
        assertNotNull("Expected cronet.stripped.jar system property", strippedPath);
        assertNotNull("Expected cronet.upstream.aar system property", upstreamAarPath);

        // Extract upstream classes.jar so we can simulate the caller app's ClassLoader (which owns
        // MERGED_CLASSES like ProxyOptions/Proxy) separately from Dynamite's module ClassLoader
        // (which owns VersionSafeProxyOptions and ProxyOptionsReflect).
        File tmpClassesJar = File.createTempFile("cronet-upstream-api-", ".jar");
        tmpClassesJar.deleteOnExit();
        try (ZipFile aar = new ZipFile(new File(upstreamAarPath))) {
            ZipEntry classesEntry = aar.getEntry("classes.jar");
            assertNotNull("Missing classes.jar in upstream AAR", classesEntry);
            byte[] jarBytes = readAllBytes(aar.getInputStream(classesEntry));
            java.nio.file.Files.write(tmpClassesJar.toPath(), jarBytes);
        }

        URL reflectCodeSource = ProxyOptionsReflect.class.getProtectionDomain().getCodeSource().getLocation();
        URL testCodeSource = ModuleDescriptorTest.class.getProtectionDomain().getCodeSource().getLocation();
        assertNotNull(reflectCodeSource);
        assertNotNull(testCodeSource);

        Set<String> mergedPrefixes = new HashSet<>(ModuleDescriptor.MERGED_CLASSES);
        ClassLoader testClasspathLoader = ModuleDescriptorTest.class.getClassLoader();
        try (URLClassLoader appLoader = new IsolatedAppClassLoader(
                     new URL[]{tmpClassesJar.toURI().toURL(), testCodeSource},
                     testClasspathLoader);
             URLClassLoader dynamiteLoader = new DynamiteSimClassLoader(
                     new URL[]{new File(strippedPath).toURI().toURL(), reflectCodeSource},
                     appLoader,
                     testClasspathLoader,
                     mergedPrefixes)) {

            Class<?> appProxyClass = appLoader.loadClass("org.chromium.net.Proxy");
            Class<?> appProxyOptionsClass = appLoader.loadClass("org.chromium.net.ProxyOptions");
            Class<?> appCallbackClass = appLoader.loadClass("org.chromium.net.Proxy$HttpConnectCallback");
            Class<?> appNoopCallbackClass = appLoader.loadClass(NoopProxyCallback.class.getName());
            Class<?> dynVersionSafeClass = dynamiteLoader.loadClass("org.chromium.net.VersionSafeProxyOptions");

            assertEquals("MERGED_CLASSES must come from caller app loader",
                    appLoader, dynamiteLoader.loadClass("org.chromium.net.ProxyOptions").getClassLoader());
            assertEquals("VersionSafeProxyOptions must come from Dynamite loader",
                    dynamiteLoader, dynVersionSafeClass.getClassLoader());

            Method createHttpProxy = appProxyClass.getMethod(
                    "createHttpProxy", int.class, String.class, int.class, Executor.class, appCallbackClass);
            int schemeHttp = appProxyClass.getField("SCHEME_HTTP").getInt(null);
            int disallowDirect = appProxyOptionsClass.getField("ALL_PROXIES_FAILED_BEHAVIOR_DISALLOW_DIRECT").getInt(null);

            Executor directExecutor = Runnable::run;
            Object callback = appNoopCallbackClass.getDeclaredConstructor().newInstance();
            Object proxy = createHttpProxy.invoke(null, schemeHttp, "proxy.example.com", 8080, directExecutor, callback);
            Method fromProxyList = appProxyOptionsClass.getMethod("fromProxyList", List.class, int.class);
            Object proxyOptions = fromProxyList.invoke(null, Collections.singletonList(proxy), disallowDirect);

            Constructor<?> vspoCtor = dynVersionSafeClass.getConstructor(appProxyOptionsClass);
            Object versionSafe = vspoCtor.newInstance(proxyOptions);

            // Exercises ProxyOptionsReflect.getProxyList, getExecutor, and getCallback across split loaders.
            List<?> callbacks = (List<?>) dynVersionSafeClass.getMethod("createProxyCallbackList").invoke(versionSafe);
            assertEquals(1, callbacks.size());

            // Exercises all six ProxyOptionsReflect bridges across split loaders (including getScheme/getHost/getPort
            // used by createProxyOptionsProto() on Android where protobuf-lite's Android MemoryAccessor is present).
            Class<?> dynReflectClass = dynamiteLoader.loadClass("org.chromium.net.impl.ProxyOptionsReflect");
            assertEquals(dynamiteLoader, dynReflectClass.getClassLoader());
            assertEquals(1, ((List<?>) dynReflectClass.getMethod("getProxyList", appProxyOptionsClass).invoke(null, proxyOptions)).size());
            assertEquals(schemeHttp, dynReflectClass.getMethod("getScheme", appProxyClass).invoke(null, proxy));
            assertEquals("proxy.example.com", dynReflectClass.getMethod("getHost", appProxyClass).invoke(null, proxy));
            assertEquals(8080, dynReflectClass.getMethod("getPort", appProxyClass).invoke(null, proxy));
            assertEquals(directExecutor, dynReflectClass.getMethod("getExecutor", appProxyClass).invoke(null, proxy));
            assertEquals(callback, dynReflectClass.getMethod("getCallback", appProxyClass).invoke(null, proxy));
        }
    }

    public static final class NoopProxyCallback extends org.chromium.net.Proxy.HttpConnectCallback {
        @Override
        public void onBeforeRequest(org.chromium.net.Proxy.HttpConnectCallback.Request request) {
        }

        @Override
        public int onResponseReceived(List<android.util.Pair<String, String>> headers, int statusCode) {
            return RESPONSE_ACTION_PROCEED;
        }
    }

    private static final class IsolatedAppClassLoader extends URLClassLoader {
        private final ClassLoader androidFallback;

        IsolatedAppClassLoader(URL[] urls, ClassLoader androidFallback) {
            super(urls, null);
            this.androidFallback = androidFallback;
        }

        @Override
        protected synchronized Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            Class<?> loaded = findLoadedClass(name);
            if (loaded != null) {
                return loaded;
            }
            if (name.startsWith("org.chromium.net.") || name.equals(NoopProxyCallback.class.getName())) {
                Class<?> found = findClass(name);
                if (resolve) {
                    resolveClass(found);
                }
                return found;
            }
            return androidFallback.loadClass(name);
        }
    }

    private static final class DynamiteSimClassLoader extends URLClassLoader {
        private final ClassLoader appLoader;
        private final ClassLoader androidFallback;
        private final Set<String> mergedTopLevel;

        DynamiteSimClassLoader(URL[] urls, ClassLoader appLoader, ClassLoader androidFallback, Set<String> mergedTopLevel) {
            super(urls, null);
            this.appLoader = appLoader;
            this.androidFallback = androidFallback;
            this.mergedTopLevel = mergedTopLevel;
        }

        @Override
        protected synchronized Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            Class<?> loaded = findLoadedClass(name);
            if (loaded != null) {
                return loaded;
            }
            if (!name.startsWith("org.chromium.net.")) {
                return androidFallback.loadClass(name);
            }
            if (isMergedClass(name)) {
                return appLoader.loadClass(name);
            }
            Class<?> found = findClass(name);
            if (resolve) {
                resolveClass(found);
            }
            return found;
        }

        private boolean isMergedClass(String name) {
            int dollar = name.indexOf('$');
            String top = dollar >= 0 ? name.substring(0, dollar) : name;
            return mergedTopLevel.contains(top);
        }
    }

    private static byte[] readAllBytes(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) >= 0) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    /**
     * Parses Methodref and InterfaceMethodref entries from a JVM classfile constant pool.
     */
    private static Set<String> readMethodRefs(byte[] classBytes) throws IOException {
        DataInputStream dis = new DataInputStream(new ByteArrayInputStream(classBytes));
        assertEquals(0xCAFEBABE, dis.readInt());
        dis.readUnsignedShort(); // minor
        dis.readUnsignedShort(); // major
        int cpCount = dis.readUnsignedShort();

        Map<Integer, String> utf8 = new HashMap<>();
        Map<Integer, Integer> classNameIdx = new HashMap<>();
        Map<Integer, int[]> nameAndType = new HashMap<>();
        List<int[]> methodRefs = new ArrayList<>();

        for (int i = 1; i < cpCount; i++) {
            int tag = dis.readUnsignedByte();
            switch (tag) {
                case 1: // Utf8
                    utf8.put(i, dis.readUTF());
                    break;
                case 3: // Integer
                case 4: // Float
                    dis.readInt();
                    break;
                case 5: // Long
                case 6: // Double
                    dis.readLong();
                    i++; // takes two slots
                    break;
                case 7: // Class
                    classNameIdx.put(i, dis.readUnsignedShort());
                    break;
                case 8: // String
                case 16: // MethodType
                case 19: // Module
                case 20: // Package
                    dis.readUnsignedShort();
                    break;
                case 9: // Fieldref
                case 17: // Dynamic
                case 18: // InvokeDynamic
                    dis.readUnsignedShort();
                    dis.readUnsignedShort();
                    break;
                case 10: // Methodref
                case 11: // InterfaceMethodref
                    methodRefs.add(new int[]{dis.readUnsignedShort(), dis.readUnsignedShort()});
                    break;
                case 12: // NameAndType
                    nameAndType.put(i, new int[]{dis.readUnsignedShort(), dis.readUnsignedShort()});
                    break;
                case 15: // MethodHandle
                    dis.readUnsignedByte();
                    dis.readUnsignedShort();
                    break;
                default:
                    throw new IOException("Unsupported constant pool tag: " + tag);
            }
        }

        Set<String> refs = new HashSet<>();
        for (int[] ref : methodRefs) {
            Integer ownerUtf8Idx = classNameIdx.get(ref[0]);
            int[] nat = nameAndType.get(ref[1]);
            if (ownerUtf8Idx != null && nat != null) {
                String owner = utf8.get(ownerUtf8Idx);
                String name = utf8.get(nat[0]);
                String desc = utf8.get(nat[1]);
                if (owner != null && name != null && desc != null) {
                    refs.add(owner + "." + name + ":" + desc);
                }
            }
        }
        return refs;
    }
}
