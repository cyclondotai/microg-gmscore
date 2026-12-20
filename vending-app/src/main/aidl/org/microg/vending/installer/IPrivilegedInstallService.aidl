/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.vending.installer;

import android.content.IntentSender;
import android.os.ParcelFileDescriptor;
import org.microg.vending.installer.IPrivilegedInstallCallback;

interface IPrivilegedInstallService {
    int getProtocolVersion();
    void installPackage(
        String packageName,
        long versionCode,
        String displayName,
        in String[] splitNames,
        in ParcelFileDescriptor[] splitFds,
        in long[] splitSizes,
        long totalSize,
        in IntentSender statusReceiver,
        IPrivilegedInstallCallback callback
    );
    void cancelInstall(String packageName);
}
