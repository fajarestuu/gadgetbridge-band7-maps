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
import android.util.LruCache;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Grid-cached OpenStreetMap Overpass vector road client (`0.01 deg` cells ~1.1 km).
 * Fetches lightweight `way["highway"]` geometries and exposes offline/timeout-safe cached tiles.
 */
public class OsmOverpassClient {
    private static final Logger LOG = LoggerFactory.getLogger(OsmOverpassClient.class);

    public static final double CELL_DEGREES = 0.01;
    private static final double BORDER_PREFETCH_MARGIN_METERS = 250.0;
    private static final long CACHE_TTL_MS = 7L * 24L * 3600L * 1000L;
    private static final long ERROR_COOLDOWN_MS = 30_000L;
    private static final int MAX_MEMORY_TILES = 24;
    private static final String[] OVERPASS_ENDPOINTS = {
            "https://overpass-api.de/api/interpreter",
            "https://overpass.kumi.systems/api/interpreter"
    };

    public enum RoadClass {
        MAJOR,
        SECONDARY,
        LOCAL
    }

    public static final class OsmPolyline {
        public final RoadClass roadClass;
        public final String name;
        public final double[] lats;
        public final double[] lons;

        public OsmPolyline(RoadClass roadClass, String name, double[] lats, double[] lons) {
            this.roadClass = roadClass;
            this.name = name != null ? name : "";
            this.lats = lats;
            this.lons = lons;
        }
    }

    public static final class OsmRoadTile {
        public final String cellKey;
        public final long fetchedAtMs;
        public final List<OsmPolyline> roads;

        public OsmRoadTile(String cellKey, long fetchedAtMs, List<OsmPolyline> roads) {
            this.cellKey = cellKey;
            this.fetchedAtMs = fetchedAtMs;
            this.roads = roads;
        }
    }

    public interface TileReadyCallback {
        void onTileFetched(String cellKey);
    }

    private final File cacheDir;
    private final LruCache<String, OsmRoadTile> memoryCache = new LruCache<>(MAX_MEMORY_TILES);
    private final Set<String> inFlightKeys = Collections.synchronizedSet(new HashSet<>());
    private final Map<String, Long> failureCooldownUntilMs = new HashMap<>();
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    public OsmOverpassClient(@Nullable Context context) {
        if (context != null) {
            File dir = new File(context.getCacheDir(), "osm_band7_tiles");
            if (!dir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
            }
            this.cacheDir = dir;
        } else {
            this.cacheDir = null;
        }
    }

    public static String cellKeyFor(double lat, double lon) {
        int cLat = (int) Math.floor(lat / CELL_DEGREES);
        int cLon = (int) Math.floor(lon / CELL_DEGREES);
        return cLat + "_" + cLon;
    }

    public static double[] cellBounds(String cellKey) {
        String[] parts = cellKey.split("_");
        int cLat = Integer.parseInt(parts[0]);
        int cLon = Integer.parseInt(parts[1]);
        double south = cLat * CELL_DEGREES;
        double west = cLon * CELL_DEGREES;
        return new double[]{south, west, south + CELL_DEGREES, west + CELL_DEGREES};
    }

    public static List<String> activeCellsAround(double lat, double lon) {
        int cLat = (int) Math.floor(lat / CELL_DEGREES);
        int cLon = (int) Math.floor(lon / CELL_DEGREES);
        List<String> keys = new ArrayList<>(4);
        keys.add(cLat + "_" + cLon);

        double south = cLat * CELL_DEGREES;
        double north = south + CELL_DEGREES;
        double west = cLon * CELL_DEGREES;
        double east = west + CELL_DEGREES;

        double metersPerDegLat = 111_320.0;
        double metersPerDegLon = Math.max(10_000.0, 111_320.0 * Math.cos(Math.toRadians(lat)));
        int dLat = 0;
        if ((lat - south) * metersPerDegLat < BORDER_PREFETCH_MARGIN_METERS) dLat = -1;
        else if ((north - lat) * metersPerDegLat < BORDER_PREFETCH_MARGIN_METERS) dLat = 1;

        int dLon = 0;
        if ((lon - west) * metersPerDegLon < BORDER_PREFETCH_MARGIN_METERS) dLon = -1;
        else if ((east - lon) * metersPerDegLon < BORDER_PREFETCH_MARGIN_METERS) dLon = 1;

        if (dLat != 0) keys.add((cLat + dLat) + "_" + cLon);
        if (dLon != 0) keys.add(cLat + "_" + (cLon + dLon));
        if (dLat != 0 && dLon != 0) keys.add((cLat + dLat) + "_" + (cLon + dLon));
        return keys;
    }

    public List<OsmPolyline> getCachedRoadsAround(double lat, double lon, @Nullable TileReadyCallback asyncCallback) {
        List<String> keys = activeCellsAround(lat, lon);
        List<OsmPolyline> collected = new ArrayList<>();
        long now = System.currentTimeMillis();

        for (String key : keys) {
            OsmRoadTile tile = getCachedTile(key, now);
            if (tile != null) {
                collected.addAll(tile.roads);
            } else {
                scheduleFetch(key, asyncCallback);
            }
        }
        return collected;
    }

    @Nullable
    public OsmRoadTile getCachedTile(String cellKey, long nowMs) {
        OsmRoadTile mem = memoryCache.get(cellKey);
        if (mem != null) {
            return mem;
        }
        if (cacheDir == null) return null;
        File diskFile = new File(cacheDir, cellKey + ".json");
        if (!diskFile.exists()) return null;
        if ((nowMs - diskFile.lastModified()) > CACHE_TTL_MS) {
            return null;
        }
        try (FileInputStream fis = new FileInputStream(diskFile)) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = fis.read(buf)) > 0) {
                baos.write(buf, 0, n);
            }
            OsmRoadTile parsed = parseOverpassJson(cellKey, baos.toString("UTF-8"), diskFile.lastModified());
            memoryCache.put(cellKey, parsed);
            return parsed;
        } catch (Exception e) {
            LOG.warn("Failed reading cached OSM tile {}", cellKey, e);
            return null;
        }
    }

    private void scheduleFetch(String cellKey, @Nullable TileReadyCallback callback) {
        long now = System.currentTimeMillis();
        synchronized (failureCooldownUntilMs) {
            Long retryAfter = failureCooldownUntilMs.get(cellKey);
            if (retryAfter != null && now < retryAfter) {
                return;
            }
        }
        if (!inFlightKeys.add(cellKey)) {
            return;
        }
        executor.execute(() -> {
            try {
                String json = fetchOverpassCellJson(cellKey);
                if (json != null) {
                    OsmRoadTile tile = parseOverpassJson(cellKey, json, System.currentTimeMillis());
                    memoryCache.put(cellKey, tile);
                    saveTileToDisk(cellKey, json);
                    LOG.info("OSM tile {} fetched: {} roads", cellKey, tile.roads.size());
                    if (callback != null) {
                        callback.onTileFetched(cellKey);
                    }
                } else {
                    markCooldown(cellKey);
                }
            } catch (Exception e) {
                LOG.warn("OSM fetch failed for {}", cellKey, e);
                markCooldown(cellKey);
            } finally {
                inFlightKeys.remove(cellKey);
            }
        });
    }

    private void markCooldown(String cellKey) {
        synchronized (failureCooldownUntilMs) {
            failureCooldownUntilMs.put(cellKey, System.currentTimeMillis() + ERROR_COOLDOWN_MS);
        }
    }

    private void saveTileToDisk(String cellKey, String json) {
        if (cacheDir == null) return;
        File diskFile = new File(cacheDir, cellKey + ".json");
        try (FileOutputStream fos = new FileOutputStream(diskFile)) {
            fos.write(json.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            LOG.warn("Failed caching OSM tile {}", cellKey, e);
        }
    }

    public static String buildOverpassQuery(String cellKey) {
        double[] b = cellBounds(cellKey);
        return String.format(
                Locale.US,
                "[out:json][timeout:10];way[\"highway\"~\"^(motorway|motorway_link|trunk|trunk_link|primary|primary_link|secondary|secondary_link|tertiary|tertiary_link|unclassified|residential|service|living_street)$\"](%.5f,%.5f,%.5f,%.5f);out geom qt;",
                b[0], b[1], b[2], b[3]
        );
    }

    @Nullable
    private String fetchOverpassCellJson(String cellKey) {
        String query = buildOverpassQuery(cellKey);
        for (String endpoint : OVERPASS_ENDPOINTS) {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(endpoint).openConnection();
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(8000);
                conn.setDoOutput(true);
                conn.setRequestProperty("User-Agent", "GadgetbridgeBand7Maps/0.83");
                conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");

                byte[] body = ("data=" + URLEncoder.encode(query, "UTF-8")).getBytes(StandardCharsets.UTF_8);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body);
                }

                int status = conn.getResponseCode();
                if (status != 200) {
                    LOG.warn("Overpass {} returned HTTP {}", endpoint, status);
                    continue;
                }
                try (InputStream is = conn.getInputStream();
                     BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                    StringBuilder sb = new StringBuilder();
                    String line;
                    while ((line = br.readLine()) != null) {
                        sb.append(line).append('\n');
                    }
                    return sb.toString();
                }
            } catch (Exception e) {
                LOG.warn("Overpass error at {} for {}: {}", endpoint, cellKey, e.getMessage());
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        return null;
    }

    public static OsmRoadTile parseOverpassJson(String cellKey, String json, long nowMs) throws JSONException {
        JSONObject root = new JSONObject(json);
        JSONArray elements = root.optJSONArray("elements");
        List<OsmPolyline> roads = new ArrayList<>();
        if (elements == null) {
            return new OsmRoadTile(cellKey, nowMs, roads);
        }
        for (int i = 0; i < elements.length(); i++) {
            JSONObject el = elements.optJSONObject(i);
            if (el == null || !"way".equals(el.optString("type"))) continue;
            JSONArray geom = el.optJSONArray("geometry");
            if (geom == null || geom.length() < 2) continue;

            JSONObject tags = el.optJSONObject("tags");
            String highway = tags != null ? tags.optString("highway", "residential") : "residential";
            String name = tags != null ? tags.optString("name", "") : "";
            RoadClass cls = classifyHighway(highway);

            double[] lats = new double[geom.length()];
            double[] lons = new double[geom.length()];
            for (int j = 0; j < geom.length(); j++) {
                JSONObject pt = geom.getJSONObject(j);
                lats[j] = pt.getDouble("lat");
                lons[j] = pt.getDouble("lon");
            }
            roads.add(new OsmPolyline(cls, name, lats, lons));
        }
        return new OsmRoadTile(cellKey, nowMs, roads);
    }

    public static RoadClass classifyHighway(String highway) {
        if (highway == null) return RoadClass.LOCAL;
        switch (highway) {
            case "motorway":
            case "motorway_link":
            case "trunk":
            case "trunk_link":
            case "primary":
            case "primary_link":
                return RoadClass.MAJOR;
            case "secondary":
            case "secondary_link":
            case "tertiary":
            case "tertiary_link":
                return RoadClass.SECONDARY;
            default:
                return RoadClass.LOCAL;
        }
    }
}
