package com.google.android.gms.cast.framework.internal;

import android.os.Bundle;

interface IMediaRouterCallback {
    void onRouteAdded(String routeId, in Bundle extras) = 0;
    void onRouteChanged(String routeId, in Bundle extras) = 1;
    void onRouteRemoved(String routeId, in Bundle extras) = 2;
    void onRouteSelected(String routeId, in Bundle extras) = 3;
    // No known client uses this
    void onRouteUnselectedLegacy(String routeId, in Bundle extras) = 4;
    void onRouteUnselected(String routeId, in Bundle extras, int reason) = 5;
    /**
     * Newer clients choose the callbacks to use by this version:
     * <ul>
     * <li>from 220400000, they use onRouteSelectedWithRequestedRoute() instead of onRouteSelected() for selected routes</li>
     * <li>from 251600000, they use onRouteConnected() and onRouteDisconnected() for connected routes, instead of
     * onRouteSelectedWithRequestedRoute() and onRouteUnselected()</li>
     * </ul>
     */
    int getSupportedVersion() = 6;
    void onRouteSelectedWithRequestedRoute(String requestedRouteId, String routeId, in Bundle extras) = 7;
    void onRouteConnected(String requestedRouteId, String routeId, in Bundle extras) = 8;
    void onRouteDisconnected(String requestedRouteId, String routeId, in Bundle extras, int reason) = 9;
}
