/*
 * SPDX-FileCopyrightText: 2026 Cyclon
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.vending.installer;

oneway interface IPrivilegedInstallCallback {
    void onProgress(String packageName, float progress);
    void onResult(String packageName, int status, String statusMessage, String extra);
}
