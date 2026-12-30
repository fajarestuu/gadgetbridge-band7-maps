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
package nodomain.freeyourgadget.gadgetbridge.service.devices.huawei;

import android.Manifest;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import nodomain.freeyourgadget.gadgetbridge.GBApplication;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.HuaweiConstants;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.GoogleMapsNavigationParser;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.HuaweiBand7OsmMapRenderer;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.OsmOverpassClient;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.packets.Notifications;
import nodomain.freeyourgadget.gadgetbridge.model.NavigationInfoSpec;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huawei.requests.Request;
import nodomain.freeyourgadget.gadgetbridge.util.GB;

/**
 * Coordinates live Google Maps navigation notifications and OpenStreetMap vector map rendering
 * for Huawei Band 7 with independent Maps/Notification toggles and anti-flash-wear gatekeeping.
 */
public class Band7NavigationBridgeManager implements LocationListener {
    private static final Logger LOG = LoggerFactory.getLogger(Band7NavigationBridgeManager.class);

    private static final String GMAPS_PACKAGE = "com.google.android.apps.maps";
    private static final String NAV_CHANNEL_ID = "navigation";
    private static final long MIN_TBT_INTERVAL_MS = 1_500L;
    private static final long DEFAULT_MAP_REFRESH_INTERVAL_MS = 15_000L;
    private static final long STALE_MAP_REFRESH_INTERVAL_MS = 60_000L;
    private static final long MIN_URGENT_TURN_GAP_MS = 3_500L;
    private static final double MIN_DISTANCE_TRIGGER_METERS = 100.0;
    private static final double MIN_BEARING_TRIGGER_DEG = 35.0;
    private static final double PRELOAD_TURN_METERS = 260.0;
    private static final double FREEZE_TURN_METERS = 140.0;

    private final HuaweiSupportProvider support;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService testExecutor = Executors.newSingleThreadExecutor();
    @Nullable
    private OsmOverpassClient osmClient;

    private GoogleMapsNavigationParser.NavState activeNavState = GoogleMapsNavigationParser.NavState.cleared();

    // Kanal 1 (TBT Notifications 02/01 + 02/06) state
    private String lastTbtDedupKey = "";
    private String lastTbtManeuverSig = "";
    private long lastTbtSentMs = 0L;
    @Nullable
    private String activeTbtNotifKey = null;
    private int activeTbtNotifId = 7800;

    // Kanal 2 (OSM Photo Watch Face) state
    private boolean locationTrackingActive = false;
    private Location lastLocation = null;
    private boolean hasGpsBearing = false;
    private double lastBearingDeg = 0.0;
    private long lastGpsFixMs = 0L;

    private boolean hasUploadedMapFrame = false;
    private boolean lastUploadHadOsmRoads = false;
    private boolean lastUploadUsedTomTomRoute = false;
    private boolean mapUploadedInSession = false;
    private boolean pendingUrgentTurnRefresh = false;
    private boolean pendingRestoreWatchface = false;
    private long lastMapUploadMs = 0L;
    private long lastLiveErrorToastMs = 0L;
    private Location lastUploadedLocation = null;
    private boolean hasUploadedCoords = false;
    private double lastUploadedLat = 0.0;
    private double lastUploadedLon = 0.0;
    private long lastLocalLocationTimeMs = 0L;
    private double lastUploadedBearingDeg = 0.0;
    private String lastUploadedManeuverSig = "";
    private String lastUploadedPreloadedTurnSig = "";

    public Band7NavigationBridgeManager(HuaweiSupportProvider support) {
        this.support = support;
    }

    private OsmOverpassClient getOsmClient() {
        if (osmClient == null) {
            osmClient = new OsmOverpassClient(support.getContext());
        }
        return osmClient;
    }

    public boolean isRenderMapsEnabled() {
        SharedPreferences prefs = getDevicePrefs();
        return prefs == null || prefs.getBoolean(HuaweiConstants.PREF_BAND7_MAPS_RENDER_ENABLED, true);
    }

    public boolean isNotifEnabled() {
        SharedPreferences prefs = getDevicePrefs();
        return prefs == null || prefs.getBoolean(HuaweiConstants.PREF_BAND7_MAPS_NOTIF_ENABLED, true);
    }

    public boolean isAutoRestoreEnabled() {
        SharedPreferences prefs = getDevicePrefs();
        return prefs == null || prefs.getBoolean(HuaweiConstants.PREF_BAND7_MAPS_AUTO_RESTORE, true);
    }

    public long getMinRefreshIntervalMs() {
        SharedPreferences prefs = getDevicePrefs();
        if (prefs == null) return DEFAULT_MAP_REFRESH_INTERVAL_MS;
        String raw = prefs.getString(HuaweiConstants.PREF_BAND7_MAPS_REFRESH_INTERVAL, "15");
        try {
            long sec = Long.parseLong(raw);
            return Math.max(10_000L, Math.min(120_000L, sec * 1000L));
        } catch (NumberFormatException e) {
            return DEFAULT_MAP_REFRESH_INTERVAL_MS;
        }
    }

    @Nullable
    private SharedPreferences getDevicePrefs() {
        String mac = support.getDeviceMac();
        if (mac == null && support.getDevice() != null) {
            mac = support.getDevice().getAddress();
        }
        if (mac == null) return null;
        return GBApplication.getDeviceSpecificSharedPrefs(mac);
    }

    /** Gatekeeper pure logic (legacy signature kept for compatibility). */
    public static boolean shouldTriggerMapUpload(boolean renderEnabled,
                                                 boolean photoFaceBusy,
                                                 long nowMs,
                                                 long lastUploadMs,
                                                 long minIntervalMs,
                                                 boolean hasUploadedFrameYet,
                                                 double distanceMovedMeters,
                                                 double bearingDeltaDeg,
                                                 boolean maneuverChangedNearTurn,
                                                 boolean osmRoadsNewlyAvailable) {
        return shouldTriggerMapUpload(
                renderEnabled,
                photoFaceBusy,
                nowMs,
                lastUploadMs,
                minIntervalMs,
                hasUploadedFrameYet,
                distanceMovedMeters,
                bearingDeltaDeg,
                maneuverChangedNearTurn,
                false,
                false,
                osmRoadsNewlyAvailable
        );
    }

    /**
     * 3-Zone gatekeeper:
     * 1. Pre-load turn (<= 260m) or post-turn maneuver change: bypasses 15s cruise cooldown (respects 3.5s BLE gap).
     * 2. Freeze zone (<= 140m) when turn frame is already on watch: holds image updates so "Memuat..." won't cover the turn.
     * 3. Cruise zone: refreshes every minIntervalMs (default 15s) on distance/bearing/stale thresholds.
     */
    public static boolean shouldTriggerMapUpload(boolean renderEnabled,
                                                 boolean photoFaceBusy,
                                                 long nowMs,
                                                 long lastUploadMs,
                                                 long minIntervalMs,
                                                 boolean hasUploadedFrameYet,
                                                 double distanceMovedMeters,
                                                 double bearingDeltaDeg,
                                                 boolean urgentTurnPreload,
                                                 boolean inTurnFreezeZone,
                                                 boolean postTurnRecovery,
                                                 boolean osmRoadsNewlyAvailable) {
        if (!renderEnabled || photoFaceBusy) {
            return false;
        }
        if (!hasUploadedFrameYet) {
            return true;
        }
        long elapsed = nowMs - lastUploadMs;
        if ((urgentTurnPreload || postTurnRecovery) && elapsed >= MIN_URGENT_TURN_GAP_MS) {
            return true;
        }
        if (inTurnFreezeZone) {
            return false;
        }
        if (osmRoadsNewlyAvailable && elapsed >= Math.max(8_000L, minIntervalMs / 2L)) {
            return true;
        }
        if (elapsed < minIntervalMs) {
            return false;
        }
        return distanceMovedMeters >= MIN_DISTANCE_TRIGGER_METERS
                || bearingDeltaDeg >= MIN_BEARING_TRIGGER_DEG
                || elapsed >= STALE_MAP_REFRESH_INTERVAL_MS;
    }

    public synchronized void onNavigationInfo(@Nullable NavigationInfoSpec spec) {
        GoogleMapsNavigationParser.NavState next = GoogleMapsNavigationParser.fromSpec(spec);
        if (!next.active) {
            handleNavigationStopped();
            return;
        }

        boolean renderOn = isRenderMapsEnabled();
        boolean notifOn = isNotifEnabled();
        pendingRestoreWatchface = false;
        activeNavState = next;

        if (!renderOn && !notifOn) {
            LOG.debug("Band7Navigation: both Maps render and TBT notifications are disabled; ignoring nav update");
            stopLocationTracking();
            clearActiveTbtNotification();
            return;
        }

        if (notifOn) {
            maybeSendTbtNotification(next);
        } else {
            clearActiveTbtNotification();
        }

        if (renderOn) {
            ensureLocationTrackingStarted();
            evaluateMapRefreshTrigger(false);
        } else {
            stopLocationTracking();
        }
    }

    public synchronized void onPreferenceChanged(String key) {
        if (HuaweiConstants.PREF_BAND7_MAPS_NOTIF_ENABLED.equals(key)) {
            if (!isNotifEnabled()) {
                clearActiveTbtNotification();
            } else if (activeNavState.active) {
                lastTbtDedupKey = "";
                maybeSendTbtNotification(activeNavState);
            }
        } else if (HuaweiConstants.PREF_BAND7_MAPS_RENDER_ENABLED.equals(key)) {
            if (!isRenderMapsEnabled()) {
                stopLocationTracking();
                if (mapUploadedInSession && isAutoRestoreEnabled() && !support.huaweiPhotoFaceManager.isBusy()) {
                    mapUploadedInSession = false;
                    hasUploadedMapFrame = false;
                    support.huaweiPhotoFaceManager.restoreOriginalPhotos(true, null);
                }
            } else if (activeNavState.active) {
                ensureLocationTrackingStarted();
                evaluateMapRefreshTrigger(false);
            }
        }
    }

    /** One-tap diagnostic button: acquires current/last GPS, ensures OSM tile if online, and uploads 1 frame to Band 7. */
    public void testOsmMapAroundCurrentLocation() {
        if (support.getDevice() == null || !support.getDevice().isConnected()) {
            showToast("Band 7 belum terhubung di Gadgetbridge", GB.ERROR);
            return;
        }
        if (support.huaweiPhotoFaceManager.isBusy()) {
            showToast("Upload PhotoFace sedang berjalan...", GB.INFO);
            return;
        }

        Location loc = resolveBestLastKnownLocation();
        if (loc == null) {
            showToast("Lokasi GPS belum tersedia. Aktifkan GPS & izin Lokasi lalu coba lagi.", GB.ERROR);
            // Still render compass fallback so user gets immediate feedback
            uploadLiveOsmFrame(0.0, 0.0, 0.0, false, false);
            return;
        }

        showToast("Mengambil data jalan OpenStreetMap sekitar lokasi Anda...", GB.INFO);
        final double lat = loc.getLatitude();
        final double lon = loc.getLongitude();
        final double bearing = (loc.hasBearing() && (!loc.hasSpeed() || loc.getSpeed() >= 0.8f))
                ? loc.getBearing()
                : (hasGpsBearing ? lastBearingDeg : 0.0);

        testExecutor.execute(() -> {
            CountDownLatch latch = new CountDownLatch(1);
            List<OsmOverpassClient.OsmPolyline> roads = getOsmClient().getCachedRoadsAround(lat, lon, cellKey -> latch.countDown());
            if (roads.isEmpty()) {
                try {
                    latch.await(4500L, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                roads = getOsmClient().getCachedRoadsAround(lat, lon, null);
            }
            boolean hasRoads = !roads.isEmpty();
            mainHandler.post(() -> uploadLiveOsmFrame(lat, lon, bearing, true, false));
            LOG.info("OSM test location ({}, {}): roadsCached={}", lat, lon, hasRoads);
        });
    }

    private void handleNavigationStopped() {
        activeNavState = GoogleMapsNavigationParser.NavState.cleared();
        stopLocationTracking();
        clearActiveTbtNotification();

        boolean uploadInProgress = support.huaweiPhotoFaceManager.isBusy();
        boolean shouldRestore = (mapUploadedInSession || uploadInProgress) && isAutoRestoreEnabled();
        resetMapSessionCounters();
        support.huaweiPhotoFaceManager.resetMapSession();
        if (shouldRestore && support.getDevice() != null && support.getDevice().isConnected()) {
            if (uploadInProgress) {
                pendingRestoreWatchface = true;
                LOG.info("Band7Navigation: navigation ended while upload busy; queuing watchface restore");
            } else {
                LOG.info("Band7Navigation: navigation ended; auto-restoring previous watchface");
                triggerRestoreWithRetry(1);
            }
        }
    }

    private void triggerRestoreWithRetry(int remainingRetries) {
        if (activeNavState.active || !isAutoRestoreEnabled()) return;
        if (support.getDevice() == null || !support.getDevice().isConnected()) return;
        support.huaweiPhotoFaceManager.restoreOriginalPhotos(true, (success, msg) -> {
            if (!success && "busy".equals(msg) && remainingRetries > 0) {
                mainHandler.postDelayed(() -> triggerRestoreWithRetry(remainingRetries - 1), 1500L);
            }
        });
    }

    public synchronized void dispose() {
        stopLocationTracking();
        activeNavState = GoogleMapsNavigationParser.NavState.cleared();
        pendingRestoreWatchface = false;
        resetMapSessionCounters();
        lastTbtDedupKey = "";
        lastTbtManeuverSig = "";
        activeTbtNotifKey = null;
    }

    private void resetMapSessionCounters() {
        hasUploadedMapFrame = false;
        lastUploadHadOsmRoads = false;
        lastUploadUsedTomTomRoute = false;
        mapUploadedInSession = false;
        pendingUrgentTurnRefresh = false;
        lastMapUploadMs = 0L;
        hasGpsBearing = false;
        lastBearingDeg = 0.0;
        lastUploadedLocation = null;
        hasUploadedCoords = false;
        lastUploadedLat = 0.0;
        lastUploadedLon = 0.0;
        lastLocalLocationTimeMs = 0L;
        lastUploadedBearingDeg = 0.0;
        lastUploadedManeuverSig = "";
        lastUploadedPreloadedTurnSig = "";
    }

    private void maybeSendTbtNotification(GoogleMapsNavigationParser.NavState navState) {
        if (support.getDevice() == null || !support.getDevice().isConnected()) return;
        String dedup = navState.tbtDedupKey();
        long now = SystemClock.elapsedRealtime();
        boolean maneuverChanged = !navState.maneuverSignature().equals(lastTbtManeuverSig);
        if (!maneuverChanged && support.huaweiPhotoFaceManager.isBusy()) {
            return;
        }
        if (dedup.equals(lastTbtDedupKey) && (now - lastTbtSentMs) < 10_000L) {
            return;
        }
        if (!maneuverChanged && (now - lastTbtSentMs) < MIN_TBT_INTERVAL_MS) {
            return;
        }

        try {
            clearActiveTbtNotification();

            int notifId = ++activeTbtNotifId;
            String notifKey = "0|" + GMAPS_PACKAGE + "|" + notifId + "||0";
            int encoding = Math.max(2, support.getHuaweiCoordinator().getContentFormat());

            String title = GoogleMapsNavigationParser.formatCompactHudHeadline(navState);
            String body = buildTbtBody(navState);

            Notifications.NotificationActionRequest.AdditionalParams add =
                    new Notifications.NotificationActionRequest.AdditionalParams();
            add.supportsRemoveSingle = true;
            add.notificationKey = notifKey;
            add.notificationId = notifId;
            add.channelId = NAV_CHANNEL_ID;
            add.category = NAV_CHANNEL_ID;

            Notifications.NotificationActionRequest req = new Notifications.NotificationActionRequest(
                    support.getParamsProvider(),
                    support.getNotificationId(),
                    Notifications.NotificationType.generic,
                    encoding,
                    title,
                    "Google Maps",
                    body,
                    GMAPS_PACKAGE,
                    add
            );
            sendDirectPacket(req);

            activeTbtNotifKey = notifKey;
            lastTbtDedupKey = dedup;
            lastTbtManeuverSig = navState.maneuverSignature();
            lastTbtSentMs = now;
            LOG.info("Band7Navigation TBT sent: {} | {}", title, body);
        } catch (Exception e) {
            LOG.warn("Band7Navigation failed sending TBT notification", e);
        }
    }

    private static String buildTbtBody(GoogleMapsNavigationParser.NavState navState) {
        String base = !navState.roadName.isEmpty() ? navState.roadName : navState.instruction;
        if (!navState.eta.isEmpty() && !base.contains(navState.eta)) {
            if (base.isEmpty()) return "ETA " + navState.eta;
            return base + " • ETA " + navState.eta;
        }
        return base.isEmpty() ? "Navigasi aktif" : base;
    }

    private void clearActiveTbtNotification() {
        if (activeTbtNotifKey == null || support.getDevice() == null || !support.getDevice().isConnected()) {
            activeTbtNotifKey = null;
            return;
        }
        try {
            Notifications.NotificationRemoveAction removeReq = new Notifications.NotificationRemoveAction(
                    support.getParamsProvider(),
                    Notifications.NotificationType.generic,
                    GMAPS_PACKAGE,
                    activeTbtNotifKey,
                    activeTbtNotifId,
                    NAV_CHANNEL_ID,
                    NAV_CHANNEL_ID
            );
            sendDirectPacket(removeReq);
            LOG.debug("Band7Navigation removed TBT notification {}", activeTbtNotifKey);
        } catch (Exception e) {
            LOG.warn("Band7Navigation failed removing TBT notification", e);
        } finally {
            activeTbtNotifKey = null;
        }
    }

    private void ensureLocationTrackingStarted() {
        if (locationTrackingActive) return;
        Context ctx = support.getContext();
        if (ctx == null) return;
        if (!hasLocationPermission(ctx)) {
            LOG.warn("Band7Navigation: missing location permission, rendering without live GPS");
            return;
        }
        LocationManager lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return;

        if (lastLocation == null) {
            lastLocation = resolveBestLastKnownLocation();
            if (lastLocation != null && lastLocation.hasBearing()
                    && (!lastLocation.hasSpeed() || lastLocation.getSpeed() >= 0.8f)) {
                lastBearingDeg = lastLocation.getBearing();
                hasGpsBearing = true;
            }
        }

        try {
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 2000L, 10f, this, Looper.getMainLooper());
            }
            if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 5000L, 25f, this, Looper.getMainLooper());
            }
            locationTrackingActive = true;
            LOG.info("Band7Navigation: started LocationManager tracking");
        } catch (SecurityException se) {
            LOG.warn("Band7Navigation: SecurityException starting location updates", se);
        }
    }

    private void stopLocationTracking() {
        if (!locationTrackingActive) return;
        Context ctx = support.getContext();
        if (ctx != null) {
            LocationManager lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
            if (lm != null) {
                try {
                    lm.removeUpdates(this);
                } catch (Exception ignored) {
                }
            }
        }
        locationTrackingActive = false;
        LOG.info("Band7Navigation: stopped LocationManager tracking");
    }

    @Nullable
    private Location resolveBestLastKnownLocation() {
        Context ctx = support.getContext();
        if (ctx == null || !hasLocationPermission(ctx)) return null;
        LocationManager lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return null;

        Location best = null;
        String[] providers = {LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER};
        for (String provider : providers) {
            try {
                Location candidate = lm.getLastKnownLocation(provider);
                if (candidate != null && (best == null || candidate.getTime() > best.getTime())) {
                    best = candidate;
                }
            } catch (SecurityException ignored) {
            }
        }
        return best;
    }

    private static boolean hasLocationPermission(Context ctx) {
        return ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                || ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private double resolveEffectiveBearingDeg(double lat,
                                              double lon,
                                              @Nullable List<OsmOverpassClient.OsmPolyline> roads,
                                              @Nullable GoogleMapsNavigationParser.NavState navState,
                                              boolean[] outBearingReliable) {
        boolean useSessionBearing = nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.Band7NavigationSession.isTomTomSessionActive()
                && nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.Band7NavigationSession.hasUserBearing()
                && (!hasGpsBearing
                || nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.Band7NavigationSession.getLastUserLocationTimeMs() >= lastLocalLocationTimeMs);
        if (useSessionBearing) {
            outBearingReliable[0] = true;
            return nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.Band7NavigationSession.getLastUserBearing();
        }
        if (hasGpsBearing) {
            outBearingReliable[0] = true;
            return lastBearingDeg;
        }
        if (navState != null && navState.active) {
            double compassHint = GoogleMapsNavigationParser.inferCompassBearingDeg(
                    navState.distanceText + " " + navState.instruction);
            if (!Double.isNaN(compassHint)) {
                outBearingReliable[0] = true;
                return nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.OsmRouteMatcher
                        .refineBearingWithNearestRoad(lat, lon, roads, compassHint, 50.0);
            }
        }
        outBearingReliable[0] = false;
        return lastBearingDeg;
    }

    private void evaluateMapRefreshTrigger(boolean osmRoadsJustArrived) {
        boolean hasSessionLoc = nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.Band7NavigationSession.isTomTomSessionActive()
                && nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.Band7NavigationSession.hasUserLocation();
        boolean preferSessionLoc = hasSessionLoc
                && (lastLocation == null
                || nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.Band7NavigationSession.getLastUserLocationTimeMs() >= lastLocalLocationTimeMs);
        boolean hasGps = preferSessionLoc || lastLocation != null;
        double lat = preferSessionLoc
                ? nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.Band7NavigationSession.getLastUserLat()
                : (lastLocation != null ? lastLocation.getLatitude() : 0.0);
        double lon = preferSessionLoc
                ? nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.Band7NavigationSession.getLastUserLon()
                : (lastLocation != null ? lastLocation.getLongitude() : 0.0);

        List<OsmOverpassClient.OsmPolyline> roads = hasGps
                ? getOsmClient().getCachedRoadsAround(lat, lon, cellKey -> mainHandler.post(() -> {
                    if (activeNavState.active && isRenderMapsEnabled() && !lastUploadHadOsmRoads) {
                        evaluateMapRefreshTrigger(true);
                    }
                }))
                : null;
        boolean hasRoadsNow = roads != null && !roads.isEmpty();
        boolean[] reliable = new boolean[1];
        double bearing = hasGps
                ? resolveEffectiveBearingDeg(lat, lon, roads, activeNavState, reliable)
                : lastBearingDeg;

        double distMoved = (hasGps && hasUploadedCoords)
                ? HuaweiBand7OsmMapRenderer.haversineMeters(lastUploadedLat, lastUploadedLon, lat, lon)
                : ((hasGps && lastUploadedLocation != null)
                ? HuaweiBand7OsmMapRenderer.haversineMeters(
                        lastUploadedLocation.getLatitude(), lastUploadedLocation.getLongitude(), lat, lon)
                : 0.0);
        double bearingDelta = hasUploadedMapFrame
                ? HuaweiBand7OsmMapRenderer.bearingDeltaDeg(lastUploadedBearingDeg, bearing)
                : 0.0;
        String currentSig = activeNavState.active ? activeNavState.maneuverSignature() : "";
        boolean hasDist = activeNavState.active && !Double.isNaN(activeNavState.distanceMeters);
        boolean isTurnAction = activeNavState.active
                && activeNavState.action != nodomain.freeyourgadget.gadgetbridge.model.NavigationInfoSpec.ACTION_CONTINUE;
        boolean urgentTurnPreload = isTurnAction
                && hasDist
                && activeNavState.distanceMeters <= PRELOAD_TURN_METERS
                && !currentSig.equals(lastUploadedPreloadedTurnSig);
        boolean inTurnFreezeZone = isTurnAction
                && hasDist
                && activeNavState.distanceMeters <= FREEZE_TURN_METERS
                && currentSig.equals(lastUploadedPreloadedTurnSig);
        boolean postTurnRecovery = hasUploadedMapFrame
                && !currentSig.isEmpty()
                && !currentSig.equals(lastUploadedManeuverSig);

        boolean busy = support.huaweiPhotoFaceManager.isBusy();
        if (busy && (urgentTurnPreload || postTurnRecovery)) {
            pendingUrgentTurnRefresh = true;
        }

        boolean hasTomTomRouteNow = nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.Band7NavigationSession.isTomTomSessionActive()
                && !nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.Band7NavigationSession.getActiveRoutePolyline().isEmpty();
        boolean tomTomRouteJustActivated = hasTomTomRouteNow && !lastUploadUsedTomTomRoute;

        long now = SystemClock.elapsedRealtime();
        boolean shouldUpload = shouldTriggerMapUpload(
                isRenderMapsEnabled(),
                busy,
                now,
                lastMapUploadMs,
                getMinRefreshIntervalMs(),
                hasUploadedMapFrame,
                distMoved,
                bearingDelta,
                urgentTurnPreload,
                inTurnFreezeZone,
                postTurnRecovery,
                osmRoadsJustArrived && !lastUploadHadOsmRoads && hasRoadsNow
        ) || (isRenderMapsEnabled() && !busy && tomTomRouteJustActivated);

        if (shouldUpload) {
            pendingUrgentTurnRefresh = false;
            uploadLiveOsmFrame(lat, lon, bearing, hasGps, true);
        }
    }

    private void uploadLiveOsmFrame(double lat, double lon, double bearing, boolean hasValidGps, boolean silentToast) {
        final GoogleMapsNavigationParser.NavState snapshotNav = activeNavState;
        final List<OsmOverpassClient.OsmPolyline> snapshotRoads = hasValidGps
                ? getOsmClient().getCachedRoadsAround(lat, lon, null)
                : null;
        final boolean hasRoads = snapshotRoads != null && !snapshotRoads.isEmpty();
        final Location uploadedLocSnapshot = lastLocation;

        final boolean[] reliableHolder = new boolean[1];
        final double effectiveBearing = hasValidGps
                ? resolveEffectiveBearingDeg(lat, lon, snapshotRoads, snapshotNav, reliableHolder)
                : bearing;
        final boolean bearingReliable = hasValidGps && reliableHolder[0];

        lastMapUploadMs = SystemClock.elapsedRealtime();
        lastUploadedBearingDeg = effectiveBearing;
        String snapSig = snapshotNav.active ? snapshotNav.maneuverSignature() : "";
        lastUploadedManeuverSig = snapSig;
        if (snapshotNav.active
                && !Double.isNaN(snapshotNav.distanceMeters)
                && snapshotNav.distanceMeters <= PRELOAD_TURN_METERS) {
            lastUploadedPreloadedTurnSig = snapSig;
        }
        if (hasValidGps) {
            hasUploadedCoords = true;
            lastUploadedLat = lat;
            lastUploadedLon = lon;
        }
        if (uploadedLocSnapshot != null) {
            lastUploadedLocation = uploadedLocSnapshot;
        }

        final List<nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.OsmRouteMatcher.LatLonPoint> activeRoute =
                nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.Band7NavigationSession.isTomTomSessionActive()
                        ? nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.Band7NavigationSession.getActiveRoutePolyline()
                        : null;
        final List<nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.Band7NavigationSession.TrafficSegment> trafficSegs =
                nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.Band7NavigationSession.getActiveTrafficSegments();
        final int trafficDelaySec =
                nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.Band7NavigationSession.getActiveTrafficDelaySec();

        if (hasValidGps) {
            maybeFetchTrafficOverlayAsync(lat, lon);
        }

        final boolean usedTomTomRoute = activeRoute != null && !activeRoute.isEmpty();

        support.huaweiPhotoFaceManager.startMapUpload(
                (w, h, format, frameIndex) -> HuaweiBand7OsmMapRenderer.renderFrame(
                        w, h, format, lat, lon, effectiveBearing, snapshotRoads, snapshotNav,
                        hasValidGps, bearingReliable, activeRoute, trafficSegs, trafficDelaySec),
                silentToast,
                (success, message) -> {
                    if (success) {
                        hasUploadedMapFrame = true;
                        lastUploadHadOsmRoads = hasRoads;
                        lastUploadUsedTomTomRoute = usedTomTomRoute;
                        mapUploadedInSession = true;
                        lastMapUploadMs = SystemClock.elapsedRealtime();
                    }
                    if (pendingRestoreWatchface) {
                        pendingRestoreWatchface = false;
                        mainHandler.post(() -> {
                            if (!activeNavState.active && isAutoRestoreEnabled()
                                    && support.getDevice() != null && support.getDevice().isConnected()) {
                                LOG.info("Band7Navigation: executing queued watchface restore after upload finished");
                                triggerRestoreWithRetry(1);
                            }
                        });
                        return;
                    }
                    if (success) {
                        if (pendingUrgentTurnRefresh) {
                            pendingUrgentTurnRefresh = false;
                            mainHandler.post(() -> {
                                if (activeNavState.active && isRenderMapsEnabled()) {
                                    evaluateMapRefreshTrigger(false);
                                }
                            });
                        }
                    } else if (silentToast && !hasUploadedMapFrame && message != null
                            && !"busy".equals(message) && !"disconnected".equals(message)) {
                        long errNow = SystemClock.elapsedRealtime();
                        if ((errNow - lastLiveErrorToastMs) >= 60_000L) {
                            lastLiveErrorToastMs = errNow;
                            showToast("Gagal watchface peta: " + message, GB.ERROR);
                        }
                    }
                }
        );
    }

    @Override
    public synchronized void onLocationChanged(@NonNull Location location) {
        long now = SystemClock.elapsedRealtime();
        if (LocationManager.NETWORK_PROVIDER.equals(location.getProvider()) && (now - lastGpsFixMs) < 15_000L) {
            return;
        }
        if (LocationManager.GPS_PROVIDER.equals(location.getProvider())) {
            lastGpsFixMs = now;
        }

        if (location.hasBearing() && (!location.hasSpeed() || location.getSpeed() >= 0.8f)) {
            lastBearingDeg = location.getBearing();
            hasGpsBearing = true;
        } else if (lastLocation != null) {
            double moved = HuaweiBand7OsmMapRenderer.haversineMeters(
                    lastLocation.getLatitude(), lastLocation.getLongitude(),
                    location.getLatitude(), location.getLongitude());
            if (moved >= 8.0) {
                lastBearingDeg = HuaweiBand7OsmMapRenderer.bearingDegrees(
                        lastLocation.getLatitude(), lastLocation.getLongitude(),
                        location.getLatitude(), location.getLongitude());
                hasGpsBearing = true;
            }
        }
        lastLocation = location;
        lastLocalLocationTimeMs = System.currentTimeMillis();

        if (activeNavState.active && isRenderMapsEnabled()) {
            evaluateMapRefreshTrigger(false);
        }
    }

    @Override
    public void onStatusChanged(String provider, int status, Bundle extras) {}

    @Override
    public void onProviderEnabled(@NonNull String provider) {}

    @Override
    public void onProviderDisabled(@NonNull String provider) {}

    private void sendDirectPacket(nodomain.freeyourgadget.gadgetbridge.devices.huawei.HuaweiPacket packet) throws Exception {
        new DirectPacketRequest(support, packet).doPerform();
    }

    private static final class DirectPacketRequest extends Request {
        private final nodomain.freeyourgadget.gadgetbridge.devices.huawei.HuaweiPacket packet;

        DirectPacketRequest(HuaweiSupportProvider support, nodomain.freeyourgadget.gadgetbridge.devices.huawei.HuaweiPacket packet) {
            super(support);
            this.packet = packet;
            this.serviceId = packet.serviceId;
            this.commandId = packet.commandId;
            this.addToResponse = false;
        }

        @Override
        protected List<byte[]> createRequest() throws RequestCreationException {
            try {
                return packet.serialize();
            } catch (nodomain.freeyourgadget.gadgetbridge.devices.huawei.HuaweiPacket.CryptoException e) {
                throw new RequestCreationException(e);
            }
        }
    }

    private long lastTrafficFetchMs = 0L;

    private void maybeFetchTrafficOverlayAsync(double lat, double lon) {
        if (nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.Band7NavigationSession.isTomTomSessionActive()) {
            return; // TomTom active route session manages its own traffic + route overlay
        }
        String key = nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.Band7NavigationSession
                .getTomTomApiKey(support.getContext(), support.getDeviceMac());
        if (key.isEmpty()) return;

        long now = SystemClock.elapsedRealtime();
        if ((now - lastTrafficFetchMs) < 45_000L) return;
        lastTrafficFetchMs = now;

        testExecutor.execute(() -> {
            List<nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.Band7NavigationSession.TrafficSegment> segs =
                    nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.TomTomApiClient
                            .fetchTrafficFlowAround(lat, lon, key);
            if (!segs.isEmpty()) {
                nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.Band7NavigationSession
                        .updateTrafficOverlay(segs, -1);
            }
        });
    }

    private void showToast(String message, int severity) {
        mainHandler.post(() -> {
            if (support.getContext() != null) {
                GB.toast(support.getContext(), message, Toast.LENGTH_LONG, severity);
            }
        });
    }
}
