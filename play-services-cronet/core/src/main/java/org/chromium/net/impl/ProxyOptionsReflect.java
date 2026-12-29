/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.chromium.net.impl;

import org.chromium.net.Proxy;
import org.chromium.net.ProxyOptions;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executor;

/**
 * Reflective bridge for package-private {@link ProxyOptions} and {@link Proxy} getters.
 *
 * <p>When Cronet is loaded through Dynamite, {@code ProxyOptions} and {@code Proxy} belong to
 * {@code ModuleDescriptor.MERGED_CLASSES} and are loaded by the calling app's {@code ClassLoader},
 * whereas {@code VersionSafeProxyOptions} and {@code AndroidProxyOptions} live in the Dynamite
 * module's {@code ClassLoader}. Direct package-private calls between different runtime packages
 * throw {@link IllegalAccessError}; {@code PrepareCronetImplJarTask} rewrites those call sites to
 * invoke these static helpers instead.
 */
public final class ProxyOptionsReflect {
    private static final MethodCache GET_PROXY_LIST = new MethodCache("getProxyList");
    private static final MethodCache GET_SCHEME = new MethodCache("getScheme");
    private static final MethodCache GET_HOST = new MethodCache("getHost");
    private static final MethodCache GET_PORT = new MethodCache("getPort");
    private static final MethodCache GET_EXECUTOR = new MethodCache("getExecutor");
    private static final MethodCache GET_CALLBACK = new MethodCache("getCallback");

    private ProxyOptionsReflect() {
    }

    @SuppressWarnings("unchecked")
    public static List<Proxy> getProxyList(ProxyOptions options) {
        return (List<Proxy>) GET_PROXY_LIST.invoke(Objects.requireNonNull(options));
    }

    public static int getScheme(Proxy proxy) {
        return (Integer) GET_SCHEME.invoke(Objects.requireNonNull(proxy));
    }

    public static String getHost(Proxy proxy) {
        return (String) GET_HOST.invoke(Objects.requireNonNull(proxy));
    }

    public static int getPort(Proxy proxy) {
        return (Integer) GET_PORT.invoke(Objects.requireNonNull(proxy));
    }

    public static Executor getExecutor(Proxy proxy) {
        return (Executor) GET_EXECUTOR.invoke(Objects.requireNonNull(proxy));
    }

    public static Proxy.HttpConnectCallback getCallback(Proxy proxy) {
        return (Proxy.HttpConnectCallback) GET_CALLBACK.invoke(Objects.requireNonNull(proxy));
    }

    private static final class MethodCache {
        private final String name;
        private volatile CachedMethod cached;

        MethodCache(String name) {
            this.name = name;
        }

        Object invoke(Object receiver) {
            Class<?> cls = receiver.getClass();
            CachedMethod entry = cached;
            Method method;
            if (entry != null && entry.owner == cls) {
                method = entry.method;
            } else {
                try {
                    method = cls.getDeclaredMethod(name);
                    method.setAccessible(true);
                } catch (NoSuchMethodException e) {
                    throw new NoSuchMethodError(cls.getName() + "." + name + "()");
                }
                cached = new CachedMethod(cls, method);
            }
            try {
                return method.invoke(receiver);
            } catch (IllegalAccessException e) {
                throw new IllegalAccessError(e.getMessage());
            } catch (InvocationTargetException e) {
                Throwable cause = e.getCause();
                if (cause instanceof RuntimeException) {
                    throw (RuntimeException) cause;
                }
                if (cause instanceof Error) {
                    throw (Error) cause;
                }
                throw new AssertionError(cause);
            }
        }
    }

    private static final class CachedMethod {
        final Class<?> owner;
        final Method method;

        CachedMethod(Class<?> owner, Method method) {
            this.owner = owner;
            this.method = method;
        }
    }
}
