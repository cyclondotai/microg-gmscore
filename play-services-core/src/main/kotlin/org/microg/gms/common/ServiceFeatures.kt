/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.common

import com.google.android.gms.common.Feature
import com.google.android.gms.common.internal.GetServiceRequest

/**
 * The features a connection advertises. GMS answers with the requested features its module provides; a request
 * that names none gets every module feature here, so no client call is refused for a feature it did not list.
 */
fun GetServiceRequest.negotiatedFeatures(module: Array<Feature>): Array<Feature> {
    val requested = (defaultFeatures.orEmpty().asSequence() + apiFeatures.orEmpty().asSequence())
        .mapNotNull { it?.name }.toSet()
    if (requested.isEmpty()) return module.copyOf()
    return module.filter { it.name in requested }.toTypedArray()
}
