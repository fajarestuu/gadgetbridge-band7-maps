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
package nodomain.freeyourgadget.gadgetbridge.activities;

import android.Manifest;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import nodomain.freeyourgadget.gadgetbridge.GBApplication;
import nodomain.freeyourgadget.gadgetbridge.R;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.Band7NavigationSession;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.HuaweiBand7OsmMapRenderer;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.OsmOverpassClient;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.OsmRouteMatcher;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.TomTomApiClient;
import nodomain.freeyourgadget.gadgetbridge.impl.GBDevice;
import nodomain.freeyourgadget.gadgetbridge.model.NavigationInfoSpec;
import nodomain.freeyourgadget.gadgetbridge.util.GB;

/**
 * Google Maps-style TomTom navigation preview & active turn-by-turn screen launched via Share/geo intents.
 * Streams route, red/orange congestion overlay, and TBT instructions to the Default Navigation Device.
 */
public class Band7TomTomNavigationActivity extends AppCompatActivity implements LocationListener {
    private static final Logger LOG = LoggerFactory.getLogger(Band7TomTomNavigationActivity.class);
    private static final int REQ_LOCATION_PERM = 921;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private Band7PhoneMapView mapView;
    private LinearLayout tbtBanner;
    private TextView tbtDistanceView;
    private TextView tbtInstructionView;
    private TextView destTitleView;
    private TextView deviceBadgeView;
    private TextView etaHeadlineView;
    private TextView trafficStatusView;
    private Button startBtn;
    private Button recenterBtn;
    private Button modeBtn;
    private Button apiKeyBtn;

    private OsmOverpassClient osmClient;
    private TomTomApiClient.ResolvedDestination destination;
    private TomTomApiClient.TomTomRouteResult activeRoute;
    private Location currentLocation;
    private TomTomApiClient.TravelMode travelMode = TomTomApiClient.TravelMode.MOTORCYCLE;

    private boolean navigating = false;
    private boolean arrivedNotified = false;
    private long lastRerouteMs = 0L;
    private long lastNavEmitMs = 0L;
    private String rawIntentPayload = "";

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_band7_tomtom_nav);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        osmClient = new OsmOverpassClient(this);
        travelMode = Band7NavigationSession.getTomTomTravelMode();

        mapView = findViewById(R.id.band7_phone_map_view);
        tbtBanner = findViewById(R.id.band7_nav_tbt_banner);
        tbtDistanceView = findViewById(R.id.band7_nav_tbt_distance);
        tbtInstructionView = findViewById(R.id.band7_nav_tbt_instruction);
        destTitleView = findViewById(R.id.band7_nav_dest_title);
        deviceBadgeView = findViewById(R.id.band7_nav_device_badge);
        etaHeadlineView = findViewById(R.id.band7_nav_eta_headline);
        trafficStatusView = findViewById(R.id.band7_nav_traffic_status);
        startBtn = findViewById(R.id.band7_nav_start_btn);
        recenterBtn = findViewById(R.id.band7_nav_recenter_btn);
        modeBtn = findViewById(R.id.band7_nav_mode_btn);
        apiKeyBtn = findViewById(R.id.band7_nav_apikey_btn);

        updateModeButtonUi();
        modeBtn.setOnClickListener(v -> {
            travelMode = (travelMode == TomTomApiClient.TravelMode.MOTORCYCLE)
                    ? TomTomApiClient.TravelMode.CAR
                    : TomTomApiClient.TravelMode.MOTORCYCLE;
            Band7NavigationSession.setTomTomTravelMode(travelMode);
            updateModeButtonUi();
            if (destination != null && destination.hasCoordinates && currentLocation != null) {
                resolveDestinationAndCalculateRoute();
            }
        });

        startBtn.setEnabled(false);
        startBtn.setOnClickListener(v -> {
            if (navigating) {
                stopTomTomNavigation();
            } else {
                startTomTomNavigation();
            }
        });
        recenterBtn.setOnClickListener(v -> mapView.recenterOnUser());
        apiKeyBtn.setOnClickListener(v -> promptTomTomApiKey());

        updateDefaultDeviceBadge();
        handleIncomingIntent(getIntent());
    }

    private void updateModeButtonUi() {
        if (modeBtn == null) return;
        if (travelMode == TomTomApiClient.TravelMode.MOTORCYCLE) {
            modeBtn.setText("Motor • Non-Tol");
            modeBtn.setBackgroundTintList(android.content.res.ColorStateList.valueOf(0xFF00897B));
        } else {
            modeBtn.setText("Mobil");
            modeBtn.setBackgroundTintList(android.content.res.ColorStateList.valueOf(0xFF1E88E5));
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncomingIntent(intent);
    }

    private void updateDefaultDeviceBadge() {
        String defMac = Band7NavigationSession.getDefaultNavigationDeviceMac();
        String label = "Semua perangkat terhubung (belum set Default)";
        if (!defMac.isEmpty()) {
            label = defMac + " (Default Navigation Device)";
            try {
                for (GBDevice dev : GBApplication.app().getDeviceManager().getDevices()) {
                    if (defMac.equalsIgnoreCase(dev.getAddress())) {
                        String name = (dev.getAlias() != null && !dev.getAlias().isEmpty())
                                ? dev.getAlias() : dev.getName();
                        label = name + " • Default Navigation Device";
                        break;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        deviceBadgeView.setText(label);
    }

    private void handleIncomingIntent(@Nullable Intent intent) {
        if (intent == null) return;
        String payload = "";
        String action = intent.getAction();
        if (Intent.ACTION_SEND.equals(action)) {
            String extraText = intent.getStringExtra(Intent.EXTRA_TEXT);
            String extraSubject = intent.getStringExtra(Intent.EXTRA_SUBJECT);
            if (extraSubject != null && !extraSubject.isEmpty() && extraText != null && !extraText.contains(extraSubject)) {
                payload = extraSubject + "\n" + extraText;
            } else if (extraText != null) {
                payload = extraText;
            }
        } else if (Intent.ACTION_VIEW.equals(action)) {
            Uri data = intent.getData();
            if (data != null) {
                payload = data.toString();
            }
        }
        rawIntentPayload = payload;
        if (rawIntentPayload.isEmpty()) {
            destTitleView.setText("Tidak ada tujuan dari intent");
            return;
        }
        ensureLocationPermissionAndStart();
    }

    private void ensureLocationPermissionAndStart() {
        boolean fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
        boolean coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
        if (!fine && !coarse) {
            ActivityCompat.requestPermissions(this,
                    new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, REQ_LOCATION_PERM);
            return;
        }
        startLocationUpdates();
        resolveDestinationAndCalculateRoute();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_LOCATION_PERM) {
            startLocationUpdates();
            resolveDestinationAndCalculateRoute();
        }
    }

    private void startLocationUpdates() {
        LocationManager lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return;
        try {
            Location best = null;
            for (String p : new String[]{LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER}) {
                Location cand = lm.getLastKnownLocation(p);
                if (cand != null && (best == null || cand.getTime() > best.getTime())) {
                    best = cand;
                }
            }
            if (best != null) {
                currentLocation = best;
                mapView.setUserLocation(best.getLatitude(), best.getLongitude());
                loadOsmRoadsForMap(best.getLatitude(), best.getLongitude());
            }
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1500L, 5f, this, Looper.getMainLooper());
            }
            if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 4000L, 15f, this, Looper.getMainLooper());
            }
        } catch (SecurityException se) {
            LOG.warn("Missing location permission in Band7TomTomNavigationActivity", se);
        }
    }

    private void loadOsmRoadsForMap(double lat, double lon) {
        List<OsmOverpassClient.OsmPolyline> roads = osmClient.getCachedRoadsAround(lat, lon,
                cellKey -> mainHandler.post(() -> {
                    if (currentLocation != null) {
                        mapView.setOsmRoads(osmClient.getCachedRoadsAround(
                                currentLocation.getLatitude(), currentLocation.getLongitude(), null));
                    }
                }));
        if (!roads.isEmpty()) {
            mapView.setOsmRoads(roads);
        }
    }

    private void resolveDestinationAndCalculateRoute() {
        String apiKey = Band7NavigationSession.getTomTomApiKey(this, Band7NavigationSession.getDefaultNavigationDeviceMac());
        if (apiKey.isEmpty()) {
            apiKeyBtn.setVisibility(View.VISIBLE);
            etaHeadlineView.setText("TomTom API Key diperlukan");
            trafficStatusView.setText("Tekan tombol di bawah untuk memasukkan API key gratis");
            return;
        }
        apiKeyBtn.setVisibility(View.GONE);
        etaHeadlineView.setText("Menghitung rute TomTom...");

        executor.execute(() -> {
            TomTomApiClient.ResolvedDestination resolved =
                    TomTomApiClient.resolveDestinationOnline(rawIntentPayload, apiKey);
            if (!resolved.hasCoordinates) {
                mainHandler.post(() -> {
                    destTitleView.setText(resolved.label.isEmpty() ? "Tujuan tidak dikenali" : resolved.label);
                    etaHeadlineView.setText("Gagal membaca koordinat tujuan");
                    trafficStatusView.setText("Pastikan internet aktif atau bagikan ulang pin lokasi Google Maps");
                });
                return;
            }
            destination = resolved;
            if (resolved.detectedTravelMode != null) {
                travelMode = resolved.detectedTravelMode;
                Band7NavigationSession.setTomTomTravelMode(travelMode);
            }
            final TomTomApiClient.TravelMode routeMode = travelMode;
            mainHandler.post(() -> {
                updateModeButtonUi();
                destTitleView.setText(resolved.label.isEmpty() ? "Tujuan Terpilih" : resolved.label);
                mapView.setDestination(resolved.lat, resolved.lon);
            });

            if (currentLocation == null) {
                mainHandler.post(() -> {
                    etaHeadlineView.setText("Menunggu sinyal GPS...");
                    mapView.fitOverview();
                });
                return;
            }

            try {
                TomTomApiClient.TomTomRouteResult route = TomTomApiClient.calculateRoute(
                        currentLocation.getLatitude(), currentLocation.getLongitude(),
                        resolved.lat, resolved.lon, apiKey, routeMode);
                if (route == null) return;
                activeRoute = route;
                mainHandler.post(() -> {
                    mapView.setRouteAndTraffic(route.polyline, route.trafficSegments);
                    if (!navigating) {
                        mapView.fitOverview();
                    }
                    updateRouteSummaryUi(route);
                    startBtn.setEnabled(true);
                });
            } catch (Exception e) {
                LOG.error("TomTom calculateRoute failed", e);
                mainHandler.post(() -> {
                    etaHeadlineView.setText("Gagal menghitung rute");
                    trafficStatusView.setText(e.getMessage());
                });
            }
        });
    }

    private void updateRouteSummaryUi(TomTomApiClient.TomTomRouteResult route) {
        int mins = Math.max(1, Math.round(route.travelTimeSeconds / 60f));
        String distText = route.lengthMeters >= 1000
                ? String.format(Locale.US, "%.1f km", route.lengthMeters / 1000.0)
                : (route.lengthMeters + " m");
        long etaMs = System.currentTimeMillis() + route.travelTimeSeconds * 1000L;
        String etaStr = new SimpleDateFormat("HH.mm", Locale.US).format(new Date(etaMs));

        etaHeadlineView.setText(mins + " mnt (" + distText + ") • Tiba " + etaStr);
        if (route.trafficDelaySeconds >= 60) {
            int delayMins = Math.max(1, Math.round(route.trafficDelaySeconds / 60f));
            trafficStatusView.setText("Macet: keterlambatan +" + delayMins + " mnt di rute");
            trafficStatusView.setTextColor(0xFFFF8A80);
        } else if (!route.trafficSegments.isEmpty()) {
            trafficStatusView.setText("Lalu lintas padat terdeteksi di sebagian rute");
            trafficStatusView.setTextColor(0xFFFFB74D);
        } else {
            trafficStatusView.setText("Lalu lintas lancar");
            trafficStatusView.setTextColor(0xFF80CBC4);
        }
    }

    private void startTomTomNavigation() {
        if (activeRoute == null || activeRoute.polyline.isEmpty()) {
            GB.toast(this, "Rute belum siap", Toast.LENGTH_SHORT, GB.WARN);
            return;
        }
        navigating = true;
        arrivedNotified = false;
        startBtn.setText("Selesai");
        startBtn.setBackgroundTintList(android.content.res.ColorStateList.valueOf(0xFFD32F2F));
        tbtBanner.setVisibility(View.VISIBLE);
        mapView.recenterOnUser();

        if (currentLocation != null) {
            Band7NavigationSession.setLastUserLocation(
                    currentLocation.getLatitude(),
                    currentLocation.getLongitude(),
                    currentLocation.getBearing(),
                    currentLocation.hasBearing());
        }
        Band7NavigationSession.setTomTomRouteAndTraffic(
                true, activeRoute.polyline, activeRoute.trafficSegments, activeRoute.trafficDelaySeconds);

        if (currentLocation != null) {
            emitCurrentTomTomGuidance(currentLocation);
        }
    }

    private void stopTomTomNavigation() {
        navigating = false;
        arrivedNotified = false;
        startBtn.setText("Mulai");
        startBtn.setBackgroundTintList(android.content.res.ColorStateList.valueOf(0xFF1A73E8));
        tbtBanner.setVisibility(View.GONE);
        Band7NavigationSession.clearTomTomSession();

        // Send cleared NavigationInfoSpec so watch auto-restores previous watchface
        GBApplication.deviceService().onSetNavigationInfo(new NavigationInfoSpec());
        GB.toast(this, "Navigasi TomTom dihentikan", Toast.LENGTH_SHORT, GB.INFO);
    }

    private void emitCurrentTomTomGuidance(Location loc) {
        if (!navigating || activeRoute == null || activeRoute.polyline.isEmpty()) return;

        // Check distance to destination
        if (destination != null && destination.hasCoordinates) {
            double toDest = HuaweiBand7OsmMapRenderer.haversineMeters(
                    loc.getLatitude(), loc.getLongitude(), destination.lat, destination.lon);
            if (toDest <= 30.0) {
                if (!arrivedNotified) {
                    arrivedNotified = true;
                    NavigationInfoSpec finishSpec = new NavigationInfoSpec();
                    finishSpec.nextAction = NavigationInfoSpec.ACTION_FINISH;
                    finishSpec.distanceToTurn = "0 m";
                    finishSpec.instruction = "Anda telah tiba di " + destination.label;
                    finishSpec.ETA = new SimpleDateFormat("HH.mm", Locale.US).format(new Date());
                    tbtDistanceView.setText("Tiba");
                    tbtInstructionView.setText(finishSpec.instruction);
                    GBApplication.deviceService().onSetNavigationInfo(finishSpec);
                    mainHandler.postDelayed(() -> {
                        if (navigating && !isFinishing() && !isDestroyed()) {
                            stopTomTomNavigation();
                        }
                    }, 5000L);
                }
                return;
            }
        }

        // Find nearest point on polyline & check off-route
        int nearestIdx = 0;
        double minDistToRoute = Double.MAX_VALUE;
        for (int i = 0; i < activeRoute.polyline.size(); i++) {
            OsmRouteMatcher.LatLonPoint p = activeRoute.polyline.get(i);
            double d = HuaweiBand7OsmMapRenderer.haversineMeters(loc.getLatitude(), loc.getLongitude(), p.lat, p.lon);
            if (d < minDistToRoute) {
                minDistToRoute = d;
                nearestIdx = i;
            }
        }

        // Off-route (> 65 m) -> auto-reroute (max 1x per 15s)
        long now = SystemClock.elapsedRealtime();
        if (minDistToRoute > 65.0 && destination != null && destination.hasCoordinates && (now - lastRerouteMs) >= 15_000L) {
            lastRerouteMs = now;
            tbtDistanceView.setText("Rute ulang...");
            tbtInstructionView.setText("Menghitung rute baru TomTom");
            String apiKey = Band7NavigationSession.getTomTomApiKey(this, Band7NavigationSession.getDefaultNavigationDeviceMac());
            final TomTomApiClient.TravelMode rerouteMode = travelMode;
            executor.execute(() -> {
                try {
                    TomTomApiClient.TomTomRouteResult rerouted = TomTomApiClient.calculateRoute(
                            loc.getLatitude(), loc.getLongitude(), destination.lat, destination.lon, apiKey, rerouteMode);
                    if (rerouted != null) {
                        activeRoute = rerouted;
                        Band7NavigationSession.setTomTomRouteAndTraffic(
                                true, rerouted.polyline, rerouted.trafficSegments, rerouted.trafficDelaySeconds);
                        mainHandler.post(() -> {
                            mapView.setRouteAndTraffic(rerouted.polyline, rerouted.trafficSegments);
                            updateRouteSummaryUi(rerouted);
                            emitCurrentTomTomGuidance(loc);
                        });
                    }
                } catch (Exception e) {
                    LOG.warn("TomTom reroute failed", e);
                }
            });
            return;
        }

        // Estimate route offset covered so far
        double coveredMeters = 0.0;
        for (int i = 1; i <= nearestIdx; i++) {
            OsmRouteMatcher.LatLonPoint a = activeRoute.polyline.get(i - 1);
            OsmRouteMatcher.LatLonPoint b = activeRoute.polyline.get(i);
            coveredMeters += HuaweiBand7OsmMapRenderer.haversineMeters(a.lat, a.lon, b.lat, b.lon);
        }

        TomTomApiClient.TomTomInstruction nextInst = null;
        for (TomTomApiClient.TomTomInstruction inst : activeRoute.instructions) {
            if (inst.routeOffsetMeters > coveredMeters + 12.0) {
                nextInst = inst;
                break;
            }
        }
        if (nextInst == null && !activeRoute.instructions.isEmpty()) {
            nextInst = activeRoute.instructions.get(activeRoute.instructions.size() - 1);
        }

        if (nextInst == null) return;

        int distToTurnM = Math.max(5, (int) Math.round(nextInst.routeOffsetMeters - coveredMeters));
        String distText = distToTurnM >= 1000
                ? String.format(Locale.US, "%.1f km", distToTurnM / 1000.0)
                : (distToTurnM + " m");
        String instrText = !nextInst.message.isEmpty()
                ? nextInst.message
                : (!nextInst.street.isEmpty() ? nextInst.street : "Lurus terus");

        long etaMs = System.currentTimeMillis() + activeRoute.travelTimeSeconds * 1000L;
        String etaStr = new SimpleDateFormat("HH.mm", Locale.US).format(new Date(etaMs));

        tbtDistanceView.setText(distText);
        tbtInstructionView.setText(instrText);

        if ((now - lastNavEmitMs) >= 1200L) {
            lastNavEmitMs = now;
            NavigationInfoSpec spec = new NavigationInfoSpec();
            spec.nextAction = nextInst.navAction;
            spec.distanceToTurn = distText;
            spec.instruction = instrText;
            spec.ETA = etaStr;
            GBApplication.deviceService().onSetNavigationInfo(spec);
        }
    }

    private void promptTomTomApiKey() {
        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        input.setHint("Tempel TomTom API Key");
        new AlertDialog.Builder(this)
                .setTitle("TomTom API Key")
                .setMessage("Masukkan API key gratis dari developer.tomtom.com")
                .setView(input)
                .setPositiveButton("Simpan", (d, w) -> {
                    String val = input.getText().toString().trim();
                    if (!val.isEmpty()) {
                        Band7NavigationSession.setTomTomApiKey(val);
                        resolveDestinationAndCalculateRoute();
                    }
                })
                .setNegativeButton("Batal", null)
                .show();
    }

    @Override
    public void onLocationChanged(@NonNull Location location) {
        currentLocation = location;
        if (navigating) {
            Band7NavigationSession.setLastUserLocation(
                    location.getLatitude(),
                    location.getLongitude(),
                    location.getBearing(),
                    location.hasBearing());
        }
        mapView.setUserLocation(location.getLatitude(), location.getLongitude());
        loadOsmRoadsForMap(location.getLatitude(), location.getLongitude());
        if (activeRoute == null && destination != null && destination.hasCoordinates) {
            resolveDestinationAndCalculateRoute();
        } else if (navigating) {
            emitCurrentTomTomGuidance(location);
        }
    }

    @Override
    public void onStatusChanged(String provider, int status, Bundle extras) {}

    @Override
    public void onProviderEnabled(@NonNull String provider) {}

    @Override
    public void onProviderDisabled(@NonNull String provider) {}

    @Override
    protected void onDestroy() {
        if (navigating && !isChangingConfigurations()) {
            stopTomTomNavigation();
        }
        mainHandler.removeCallbacksAndMessages(null);
        LocationManager lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        if (lm != null) {
            try {
                lm.removeUpdates(this);
            } catch (Exception ignored) {
            }
        }
        executor.shutdownNow();
        super.onDestroy();
    }
}
