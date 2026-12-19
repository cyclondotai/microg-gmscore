/*
 * SPDX-FileCopyrightText: 2026 Cyclon / microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.finsky.installapi;

import android.os.Bundle;
import android.os.IBinder;

interface IPlayInstallService {
    Bundle installPackage(String callingPackage, String packageName, in Bundle params);
    Bundle uninstallPackage(String packageName);
    Bundle cancelInstall(String packageName);
    oneway void installPackages(String callingPackage, in List<String> packageNames, IBinder callback);
}
