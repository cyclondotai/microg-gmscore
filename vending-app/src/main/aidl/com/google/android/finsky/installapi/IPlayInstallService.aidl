/*
 * SPDX-FileCopyrightText: 2026 Cyclon / microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.finsky.installapi;

import android.os.Bundle;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.ResultReceiver;

interface IPlayInstallService {
    Bundle installPackage(String callingPackage, String packageName, in Bundle params);
    Bundle installPackageFromFile(String callingPackage, in Bundle params, in ParcelFileDescriptor pfd, in ResultReceiver receiver);
    Bundle cancelInstall(String packageName, in Bundle params);
    oneway void installPackages(String callingPackage, in List<String> packageNames, in Bundle params, IBinder callback);
}
