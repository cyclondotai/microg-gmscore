/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.dynamite.descriptors.com.google.android.gms.cast.framework.dynamite;

import androidx.annotation.Keep;

@Keep
public class ModuleDescriptor {
    public static final String MODULE_ID = "com.google.android.gms.cast.framework.dynamite";
    /**
     * Version of the module in Google Play Services 26.11.36. No release of the Cast SDK bundles the module, so clients
     * load the remote one as long as this is not 0.
     */
    public static final int MODULE_VERSION = 261136000;
}
