# SPDX-FileCopyrightText: 2025 e foundation
# SPDX-License-Identifier: Apache-2.0

# OKHttp rules
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn org.slf4j.impl.StaticLoggerBinder

# Privileged install broker AIDL & service
-keep class org.microg.vending.installer.IPrivilegedInstallService { *; }
-keep class org.microg.vending.installer.IPrivilegedInstallService$** { *; }
-keep class org.microg.vending.installer.IPrivilegedInstallCallback { *; }
-keep class org.microg.vending.installer.IPrivilegedInstallCallback$** { *; }
-keep class org.microg.vending.installer.PrivilegedInstallService { *; }
