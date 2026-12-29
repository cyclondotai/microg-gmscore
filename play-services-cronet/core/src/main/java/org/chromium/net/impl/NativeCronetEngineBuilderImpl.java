/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.chromium.net.impl;

import android.content.Context;

/**
 * Public Dynamite entry point expected by {@code PlayServicesCronetProvider}.
 *
 * <p>Official {@code org.chromium.net:cronet:500.1.0} (Chromium 155.0.8059.16) renames the
 * concrete native engine builder class to {@link zzei} during upstream R8 shrinking while keeping
 * {@link CronetEngineBuilderImpl} and {@link ImplVersion} intact. Exposing the standard
 * {@code NativeCronetEngineBuilderImpl(Context)} constructor preserves binary compatibility with
 * third-party apps using {@code com.google.android.gms:play-services-cronet}.
 */
public class NativeCronetEngineBuilderImpl extends zzei {
    public NativeCronetEngineBuilderImpl(Context context) {
        super(context);
    }
}
