/*  Copyright (C) 2024-2026 Gadgetbridge contributors

    This file is part of Gadgetbridge.

    Gadgetbridge is free software: you can redistribute it and/or modify
    it under the terms of the GNU Affero General Public License as published
    by the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    Gadgetbridge is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU Affero General Public License for more details.

    You should have received a copy of the GNU Affero General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>. */
package nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps;

import android.content.Context;

import androidx.annotation.Nullable;

import java.util.Collections;
import java.util.List;

import nodomain.freeyourgadget.gadgetbridge.GBApplication;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.HuaweiConstants;
import nodomain.freeyourgadget.gadgetbridge.impl.GBDevice;

/**
 * Shared state holder for Default Navigation Device selection and active TomTom route + traffic data.
 */
public final class Band7NavigationSession {
    public static final class TrafficSegment {
        public final double[] lats;
        public final double[] lons;
        public final float speedRatio; // < 0.40 = heavy jam (red), 0.40..0.70 = slow/moderate (orange)
        public final int delaySeconds;

        public TrafficSegment(double[] lats, double[] lons, float speedRatio, int delaySeconds) {
            this.lats = lats;
            this.lons = lons;
            this.speedRatio = speedRatio;
            this.delaySeconds = delaySeconds;
        }
    }

    private static volatile boolean tomTomSessionActive = false;
    private static volatile List<OsmRouteMatcher.LatLonPoint> activeRoutePolyline = Collections.emptyList();
    private static volatile List<TrafficSegment> activeTrafficSegments = Collections.emptyList();
    private static volatile int activeTrafficDelaySec = 0;
    private static volatile boolean userLocationAvailable = false;
    private static volatile double lastUserLat = 0.0;
    private static volatile double lastUserLon = 0.0;
    private static volatile float lastUserBearing = 0f;
    private static volatile boolean userBearingAvailable = false;
    private static volatile long lastUserLocationTimeMs = 0L;

    private Band7NavigationSession() {}

    public static String getDefaultNavigationDeviceMac() {
        try {
            return GBApplication.getPrefs().getString(HuaweiConstants.PREF_DEFAULT_NAVIGATION_DEVICE_MAC, "");
        } catch (Throwable ignored) {
            return "";
        }
    }

    public static void setDefaultNavigationDeviceMac(@Nullable String mac) {
        String value = mac != null ? mac.trim() : "";
        GBApplication.getPrefs().getPreferences().edit()
                .putString(HuaweiConstants.PREF_DEFAULT_NAVIGATION_DEVICE_MAC, value)
                .apply();
    }

    public static boolean isDefaultNavigationDevice(@Nullable GBDevice device) {
        if (device == null || device.getAddress() == null) return false;
        String def = getDefaultNavigationDeviceMac();
        return !def.isEmpty() && def.equalsIgnoreCase(device.getAddress());
    }

    public static String getTomTomApiKey(@Nullable Context context, @Nullable String deviceMac) {
        if (deviceMac != null && !deviceMac.isEmpty()) {
            try {
                String perDevice = GBApplication.getDeviceSpecificSharedPrefs(deviceMac)
                        .getString(HuaweiConstants.PREF_BAND7_MAPS_TOMTOM_API_KEY, "");
                if (perDevice != null && !perDevice.trim().isEmpty()) {
                    return perDevice.trim();
                }
            } catch (Throwable ignored) {
            }
        }
        try {
            String global = GBApplication.getPrefs().getString(HuaweiConstants.PREF_BAND7_MAPS_TOMTOM_API_KEY, "");
            if (global != null && !global.trim().isEmpty()) {
                return global.trim();
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    public static void setTomTomApiKey(@Nullable String apiKey) {
        String val = apiKey != null ? apiKey.trim() : "";
        GBApplication.getPrefs().getPreferences().edit()
                .putString(HuaweiConstants.PREF_BAND7_MAPS_TOMTOM_API_KEY, val)
                .apply();
    }

    public static TomTomApiClient.TravelMode getTomTomTravelMode() {
        try {
            String raw = GBApplication.getPrefs().getString(
                    HuaweiConstants.PREF_BAND7_MAPS_TOMTOM_TRAVEL_MODE,
                    TomTomApiClient.TravelMode.MOTORCYCLE.apiValue);
            if (TomTomApiClient.TravelMode.CAR.apiValue.equalsIgnoreCase(raw)) {
                return TomTomApiClient.TravelMode.CAR;
            }
        } catch (Throwable ignored) {
        }
        return TomTomApiClient.TravelMode.MOTORCYCLE;
    }

    public static void setTomTomTravelMode(TomTomApiClient.TravelMode mode) {
        TomTomApiClient.TravelMode safe = mode != null ? mode : TomTomApiClient.TravelMode.MOTORCYCLE;
        GBApplication.getPrefs().getPreferences().edit()
                .putString(HuaweiConstants.PREF_BAND7_MAPS_TOMTOM_TRAVEL_MODE, safe.apiValue)
                .apply();
    }

    public static void setTomTomRouteAndTraffic(boolean active,
                                                @Nullable List<OsmRouteMatcher.LatLonPoint> routePolyline,
                                                @Nullable List<TrafficSegment> trafficSegments,
                                                int trafficDelaySec) {
        tomTomSessionActive = active;
        activeRoutePolyline = routePolyline != null ? routePolyline : Collections.emptyList();
        activeTrafficSegments = trafficSegments != null ? trafficSegments : Collections.emptyList();
        activeTrafficDelaySec = Math.max(0, trafficDelaySec);
    }

    public static void updateTrafficOverlay(@Nullable List<TrafficSegment> trafficSegments, int trafficDelaySec) {
        activeTrafficSegments = trafficSegments != null ? trafficSegments : Collections.emptyList();
        if (trafficDelaySec >= 0) {
            activeTrafficDelaySec = trafficDelaySec;
        }
    }

    public static void setLastUserLocation(double lat, double lon, float bearing, boolean hasBearing) {
        lastUserLat = lat;
        lastUserLon = lon;
        lastUserBearing = bearing;
        userBearingAvailable = hasBearing;
        lastUserLocationTimeMs = System.currentTimeMillis();
        userLocationAvailable = true;
    }

    public static void clearTomTomSession() {
        tomTomSessionActive = false;
        activeRoutePolyline = Collections.emptyList();
        activeTrafficSegments = Collections.emptyList();
        activeTrafficDelaySec = 0;
        userLocationAvailable = false;
        userBearingAvailable = false;
        lastUserLocationTimeMs = 0L;
    }

    public static boolean isTomTomSessionActive() {
        return tomTomSessionActive;
    }

    public static List<OsmRouteMatcher.LatLonPoint> getActiveRoutePolyline() {
        return activeRoutePolyline;
    }

    public static List<TrafficSegment> getActiveTrafficSegments() {
        return activeTrafficSegments;
    }

    public static int getActiveTrafficDelaySec() {
        return activeTrafficDelaySec;
    }

    public static boolean hasUserLocation() {
        return userLocationAvailable;
    }

    public static double getLastUserLat() {
        return lastUserLat;
    }

    public static double getLastUserLon() {
        return lastUserLon;
    }

    public static float getLastUserBearing() {
        return lastUserBearing;
    }

    public static boolean hasUserBearing() {
        return userBearingAvailable;
    }

    public static long getLastUserLocationTimeMs() {
        return lastUserLocationTimeMs;
    }
}
