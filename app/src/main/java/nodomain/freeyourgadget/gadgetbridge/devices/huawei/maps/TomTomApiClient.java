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

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import nodomain.freeyourgadget.gadgetbridge.model.NavigationInfoSpec;

/**
 * Pure-Java TomTom Maps client (Routing API v1 with traffic sections, Search Geocoding v2,
 * Vector Flow Tiles v4 MVT decoder, and Google Maps Share URL/geo URI resolver).
 */
public final class TomTomApiClient {
    private static final Logger LOG = LoggerFactory.getLogger(TomTomApiClient.class);

    private static final long TRAFFIC_TILE_TTL_MS = 45_000L;
    private static final int TRAFFIC_TILE_ZOOM = 14;

    private static final Pattern URL_PATTERN = Pattern.compile("(https?://[^\\s]+)");
    private static final Pattern GEO_URI_PATTERN = Pattern.compile(
            "^geo:(-?\\d+(?:\\.\\d+)?),(-?\\d+(?:\\.\\d+)?)(?:\\?(.*))?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern AT_COORD_PATTERN = Pattern.compile("@(-?\\d+\\.\\d+),(-?\\d+\\.\\d+)");
    private static final Pattern BANG_3D4D_PATTERN = Pattern.compile("!3d(-?\\d+\\.\\d+)!4d(-?\\d+\\.\\d+)");
    private static final Pattern QUERY_COORD_PATTERN = Pattern.compile(
            "(?:[?&](?:q|query|daddr|destination|ll|center)=|^)(-?\\d+\\.\\d+)\\s*,\\s*(-?\\d+\\.\\d+)");
    private static final Pattern QUERY_TEXT_PATTERN = Pattern.compile(
            "[?&](?:q|query|daddr|destination)=([^&#]+)");

    private static final Map<String, CachedTrafficTile> trafficTileCache = new HashMap<>();

    private TomTomApiClient() {}

    public enum TravelMode {
        MOTORCYCLE("motorcycle"),
        CAR("car");

        public final String apiValue;

        TravelMode(String apiValue) {
            this.apiValue = apiValue;
        }
    }

    public static final class ResolvedDestination {
        public final boolean hasCoordinates;
        public final double lat;
        public final double lon;
        public final String label;
        public final String shareUrl;
        @Nullable
        public final TravelMode detectedTravelMode;

        public ResolvedDestination(boolean hasCoordinates, double lat, double lon, String label, String shareUrl) {
            this(hasCoordinates, lat, lon, label, shareUrl, null);
        }

        public ResolvedDestination(boolean hasCoordinates,
                                   double lat,
                                   double lon,
                                   String label,
                                   String shareUrl,
                                   @Nullable TravelMode detectedTravelMode) {
            this.hasCoordinates = hasCoordinates;
            this.lat = lat;
            this.lon = lon;
            this.label = label != null ? label.trim() : "";
            this.shareUrl = shareUrl != null ? shareUrl.trim() : "";
            this.detectedTravelMode = detectedTravelMode;
        }
    }

    public static final class TomTomInstruction {
        public final int routeOffsetMeters;
        public final double lat;
        public final double lon;
        public final String maneuver;
        public final String message;
        public final String street;
        public final int navAction;

        public TomTomInstruction(int routeOffsetMeters,
                                 double lat,
                                 double lon,
                                 String maneuver,
                                 String message,
                                 String street,
                                 int navAction) {
            this.routeOffsetMeters = routeOffsetMeters;
            this.lat = lat;
            this.lon = lon;
            this.maneuver = maneuver != null ? maneuver : "";
            this.message = message != null ? message : "";
            this.street = street != null ? street : "";
            this.navAction = navAction;
        }
    }

    public static final class TomTomRouteResult {
        public final int lengthMeters;
        public final int travelTimeSeconds;
        public final int trafficDelaySeconds;
        public final String arrivalTimeIso;
        public final List<OsmRouteMatcher.LatLonPoint> polyline;
        public final List<TomTomInstruction> instructions;
        public final List<Band7NavigationSession.TrafficSegment> trafficSegments;

        public TomTomRouteResult(int lengthMeters,
                                 int travelTimeSeconds,
                                 int trafficDelaySeconds,
                                 String arrivalTimeIso,
                                 List<OsmRouteMatcher.LatLonPoint> polyline,
                                 List<TomTomInstruction> instructions,
                                 List<Band7NavigationSession.TrafficSegment> trafficSegments) {
            this.lengthMeters = lengthMeters;
            this.travelTimeSeconds = travelTimeSeconds;
            this.trafficDelaySeconds = trafficDelaySeconds;
            this.arrivalTimeIso = arrivalTimeIso != null ? arrivalTimeIso : "";
            this.polyline = polyline != null ? polyline : Collections.emptyList();
            this.instructions = instructions != null ? instructions : Collections.emptyList();
            this.trafficSegments = trafficSegments != null ? trafficSegments : Collections.emptyList();
        }
    }

    private static final class CachedTrafficTile {
        final long fetchedAtMs;
        final List<Band7NavigationSession.TrafficSegment> segments;

        CachedTrafficTile(long fetchedAtMs, List<Band7NavigationSession.TrafficSegment> segments) {
            this.fetchedAtMs = fetchedAtMs;
            this.segments = segments;
        }
    }

    @Nullable
    public static TravelMode detectTravelMode(@Nullable String rawInput) {
        if (rawInput == null || rawInput.isEmpty()) return null;
        String lower = rawInput.toLowerCase(Locale.US);
        if (lower.contains("travelmode=two-wheeler")
                || lower.contains("travelmode=two_wheeler")
                || lower.contains("travelmode=motorcycle")
                || lower.contains("dirflg=m")
                || lower.contains("!3e9")) {
            return TravelMode.MOTORCYCLE;
        }
        if (lower.contains("travelmode=driving")
                || lower.contains("travelmode=car")
                || lower.contains("dirflg=d")
                || lower.contains("!3e0")) {
            return TravelMode.CAR;
        }
        return null;
    }

    public static ResolvedDestination parseSharedInput(@Nullable String rawInput) {
        if (rawInput == null || rawInput.trim().isEmpty()) {
            return new ResolvedDestination(false, 0.0, 0.0, "", "", null);
        }
        String trimmed = rawInput.trim();
        TravelMode detectedMode = detectTravelMode(trimmed);

        Matcher geoM = GEO_URI_PATTERN.matcher(trimmed);
        if (geoM.find()) {
            double lat = Double.parseDouble(geoM.group(1));
            double lon = Double.parseDouble(geoM.group(2));
            String queryPart = geoM.group(3);
            String label = "";
            if (queryPart != null) {
                Matcher qm = Pattern.compile("(?:^|&)q=([^&]+)").matcher(queryPart);
                if (qm.find()) {
                    try {
                        label = java.net.URLDecoder.decode(qm.group(1), "UTF-8");
                    } catch (Exception ignored) {
                    }
                }
            }
            if (lat == 0.0 && lon == 0.0 && !label.isEmpty()) {
                Matcher innerCoord = QUERY_COORD_PATTERN.matcher(label);
                if (innerCoord.find()) {
                    return new ResolvedDestination(true,
                            Double.parseDouble(innerCoord.group(1)),
                            Double.parseDouble(innerCoord.group(2)),
                            label, trimmed, detectedMode);
                }
                return new ResolvedDestination(false, 0.0, 0.0, label, trimmed, detectedMode);
            }
            return new ResolvedDestination(true, lat, lon, label.isEmpty() ? formatLatLon(lat, lon) : label, trimmed, detectedMode);
        }

        Matcher bangM = BANG_3D4D_PATTERN.matcher(trimmed);
        if (bangM.find()) {
            double lat = Double.parseDouble(bangM.group(1));
            double lon = Double.parseDouble(bangM.group(2));
            return new ResolvedDestination(true, lat, lon, extractSharedTitle(trimmed, lat, lon), extractUrl(trimmed), detectedMode);
        }

        Matcher qCoordM = QUERY_COORD_PATTERN.matcher(trimmed);
        if (qCoordM.find()) {
            double lat = Double.parseDouble(qCoordM.group(1));
            double lon = Double.parseDouble(qCoordM.group(2));
            return new ResolvedDestination(true, lat, lon, extractSharedTitle(trimmed, lat, lon), extractUrl(trimmed), detectedMode);
        }

        Matcher atM = AT_COORD_PATTERN.matcher(trimmed);
        if (atM.find()) {
            double lat = Double.parseDouble(atM.group(1));
            double lon = Double.parseDouble(atM.group(2));
            return new ResolvedDestination(true, lat, lon, extractSharedTitle(trimmed, lat, lon), extractUrl(trimmed), detectedMode);
        }

        String shareUrl = extractUrl(trimmed);
        String label = extractSharedTitle(trimmed, 0.0, 0.0);
        if (label.isEmpty()) {
            Matcher qtM = QUERY_TEXT_PATTERN.matcher(trimmed);
            if (qtM.find()) {
                try {
                    label = java.net.URLDecoder.decode(qtM.group(1), "UTF-8").replace('+', ' ');
                } catch (Exception ignored) {
                }
            }
        }
        return new ResolvedDestination(false, 0.0, 0.0, label, shareUrl, detectedMode);
    }

    private static String extractUrl(String text) {
        Matcher m = URL_PATTERN.matcher(text);
        return m.find() ? m.group(1) : "";
    }

    private static String extractSharedTitle(String text, double lat, double lon) {
        String withoutUrl = text.replaceAll("https?://[^\\s]+", "").trim();
        withoutUrl = withoutUrl.replaceAll("(?m)^\\s+|\\s+$", "");
        if (!withoutUrl.isEmpty()) {
            String[] lines = withoutUrl.split("\\r?\\n");
            if (lines.length > 0 && !lines[0].trim().isEmpty()) {
                return lines[0].trim();
            }
        }
        if (lat != 0.0 || lon != 0.0) {
            return formatLatLon(lat, lon);
        }
        return "";
    }

    private static String formatLatLon(double lat, double lon) {
        return String.format(Locale.US, "%.5f, %.5f", lat, lon);
    }

    /** Follows HTTP redirects on maps.app.goo.gl links and falls back to TomTom Geocoding if needed. */
    public static ResolvedDestination resolveDestinationOnline(@Nullable String rawInput, @Nullable String apiKey) {
        ResolvedDestination initial = parseSharedInput(rawInput);
        if (initial.hasCoordinates) {
            return initial;
        }

        String resolvedLabel = initial.label;
        if (!initial.shareUrl.isEmpty()) {
            String expandedUrl = followRedirectsAndExtractUrl(initial.shareUrl);
            if (expandedUrl != null && !expandedUrl.isEmpty()) {
                ResolvedDestination fromExpanded = parseSharedInput(
                        (resolvedLabel.isEmpty() ? "" : resolvedLabel + "\n") + expandedUrl);
                if (fromExpanded.hasCoordinates) {
                    return fromExpanded;
                }
                if (resolvedLabel.isEmpty() && !fromExpanded.label.isEmpty()) {
                    resolvedLabel = fromExpanded.label;
                }
            }
        }

        if (!resolvedLabel.isEmpty() && apiKey != null && !apiKey.trim().isEmpty()) {
            ResolvedDestination geocoded = geocodeTomTom(resolvedLabel, apiKey.trim());
            if (geocoded != null && geocoded.hasCoordinates) {
                return geocoded;
            }
        }

        return initial;
    }

    @Nullable
    private static String followRedirectsAndExtractUrl(String startUrl) {
        String current = startUrl;
        for (int hop = 0; hop < 5; hop++) {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(current).openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(6000);
                conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36");
                int code = conn.getResponseCode();
                if (code >= 300 && code < 400) {
                    String loc = conn.getHeaderField("Location");
                    if (loc == null || loc.isEmpty()) break;
                    current = loc;
                    if (AT_COORD_PATTERN.matcher(current).find()
                            || BANG_3D4D_PATTERN.matcher(current).find()
                            || QUERY_COORD_PATTERN.matcher(current).find()) {
                        return current;
                    }
                    continue;
                }
                if (code == 200) {
                    String body = readUtf8Limited(conn.getInputStream(), 131_072);
                    Matcher bang = BANG_3D4D_PATTERN.matcher(body);
                    if (bang.find()) {
                        return current + " " + bang.group(0);
                    }
                    Matcher at = AT_COORD_PATTERN.matcher(body);
                    if (at.find()) {
                        return current + " " + at.group(0);
                    }
                }
                break;
            } catch (Exception e) {
                LOG.warn("Failed expanding share URL {}", current, e);
                break;
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        return current;
    }

    @Nullable
    public static ResolvedDestination geocodeTomTom(String query, String apiKey) {
        HttpURLConnection conn = null;
        try {
            String encoded = URLEncoder.encode(query, "UTF-8");
            String urlStr = "https://api.tomtom.com/search/2/geocode/" + encoded
                    + ".json?key=" + URLEncoder.encode(apiKey, "UTF-8") + "&limit=1";
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(8000);
            if (conn.getResponseCode() != 200) {
                return null;
            }
            String json = readUtf8Limited(conn.getInputStream(), 262_144);
            JSONObject root = new JSONObject(json);
            JSONArray results = root.optJSONArray("results");
            if (results != null && results.length() > 0) {
                JSONObject first = results.getJSONObject(0);
                JSONObject pos = first.optJSONObject("position");
                if (pos != null) {
                    double lat = pos.getDouble("lat");
                    double lon = pos.getDouble("lon");
                    JSONObject addr = first.optJSONObject("address");
                    String freeform = addr != null ? addr.optString("freeformAddress", query) : query;
                    return new ResolvedDestination(true, lat, lon, freeform, "");
                }
            }
        } catch (Exception e) {
            LOG.warn("TomTom geocode failed for '{}'", query, e);
        } finally {
            if (conn != null) conn.disconnect();
        }
        return null;
    }

    public static String buildCalculateRouteUrl(double origLat,
                                                double origLon,
                                                double destLat,
                                                double destLon,
                                                String apiKey,
                                                @Nullable TravelMode travelMode) throws IOException {
        TravelMode mode = travelMode != null ? travelMode : TravelMode.MOTORCYCLE;
        String extra = mode == TravelMode.MOTORCYCLE ? "&avoid=tollRoads" : "";
        return String.format(
                Locale.US,
                "https://api.tomtom.com/routing/1/calculateRoute/%.6f,%.6f:%.6f,%.6f/json?key=%s&travelMode=%s%s&traffic=true&sectionType=traffic&instructionsType=text&language=id-ID&routeRepresentation=polyline&computeTravelTimeFor=all",
                origLat, origLon, destLat, destLon,
                URLEncoder.encode(apiKey.trim(), "UTF-8"),
                mode.apiValue,
                extra
        );
    }

    @Nullable
    public static TomTomRouteResult calculateRoute(double origLat,
                                                   double origLon,
                                                   double destLat,
                                                   double destLon,
                                                   String apiKey) throws IOException, JSONException {
        return calculateRoute(origLat, origLon, destLat, destLon, apiKey, TravelMode.MOTORCYCLE);
    }

    @Nullable
    public static TomTomRouteResult calculateRoute(double origLat,
                                                   double origLon,
                                                   double destLat,
                                                   double destLon,
                                                   String apiKey,
                                                   @Nullable TravelMode travelMode) throws IOException, JSONException {
        if (apiKey == null || apiKey.trim().isEmpty()) {
            return null;
        }
        String urlStr = buildCalculateRouteUrl(origLat, origLon, destLat, destLon, apiKey, travelMode);
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(10000);
            int code = conn.getResponseCode();
            if (code != 200) {
                throw new IOException("TomTom Routing HTTP " + code);
            }
            String json = readUtf8Limited(conn.getInputStream(), 2 * 1024 * 1024);
            return parseRouteResponse(json);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public static TomTomRouteResult parseRouteResponse(String json) throws JSONException {
        JSONObject root = new JSONObject(json);
        JSONArray routes = root.getJSONArray("routes");
        if (routes.length() == 0) {
            throw new JSONException("TomTom returned 0 routes");
        }
        JSONObject route = routes.getJSONObject(0);
        JSONObject summary = route.getJSONObject("summary");
        int lengthMeters = summary.optInt("lengthInMeters", 0);
        int travelTimeSeconds = summary.optInt("travelTimeInSeconds", 0);
        int trafficDelaySeconds = summary.optInt("trafficDelayInSeconds", 0);
        String arrivalTime = summary.optString("arrivalTime", "");

        List<OsmRouteMatcher.LatLonPoint> polyline = new ArrayList<>();
        JSONArray legs = route.optJSONArray("legs");
        if (legs != null) {
            for (int l = 0; l < legs.length(); l++) {
                JSONArray pts = legs.getJSONObject(l).optJSONArray("points");
                if (pts == null) continue;
                for (int i = 0; i < pts.length(); i++) {
                    JSONObject p = pts.getJSONObject(i);
                    polyline.add(new OsmRouteMatcher.LatLonPoint(p.getDouble("latitude"), p.getDouble("longitude")));
                }
            }
        }

        List<TomTomInstruction> instructions = new ArrayList<>();
        JSONObject guidance = route.optJSONObject("guidance");
        if (guidance != null) {
            JSONArray instArr = guidance.optJSONArray("instructions");
            if (instArr != null) {
                for (int i = 0; i < instArr.length(); i++) {
                    JSONObject item = instArr.getJSONObject(i);
                    JSONObject pt = item.optJSONObject("point");
                    double lat = pt != null ? pt.optDouble("latitude", 0.0) : 0.0;
                    double lon = pt != null ? pt.optDouble("longitude", 0.0) : 0.0;
                    int offset = item.optInt("routeOffsetInMeters", 0);
                    String maneuver = item.optString("maneuver", "");
                    String street = item.optString("street", "");
                    String message = item.optString("message", "");
                    if (message.isEmpty()) {
                        message = item.optString("combinedMessage", "");
                    }
                    int action = mapTomTomManeuverToNavAction(maneuver, message);
                    instructions.add(new TomTomInstruction(offset, lat, lon, maneuver, message, street, action));
                }
            }
        }

        List<Band7NavigationSession.TrafficSegment> trafficSegments = new ArrayList<>();
        JSONArray sections = route.optJSONArray("sections");
        if (sections != null && !polyline.isEmpty()) {
            for (int i = 0; i < sections.length(); i++) {
                JSONObject sec = sections.getJSONObject(i);
                if (!"TRAFFIC".equalsIgnoreCase(sec.optString("sectionType"))) continue;
                int startIdx = Math.max(0, sec.optInt("startPointIndex", 0));
                int endIdx = Math.min(polyline.size() - 1, sec.optInt("endPointIndex", 0));
                if (endIdx <= startIdx) continue;

                int mag = sec.optInt("magnitudeOfDelay", 1);
                String cat = sec.optString("simpleCategory", "");
                int delaySec = sec.optInt("delayInSeconds", 0);
                float ratio;
                if (mag >= 3 || "JAM".equalsIgnoreCase(cat) || "STATIONARY_TRAFFIC".equalsIgnoreCase(cat)) {
                    ratio = 0.25f; // red
                } else {
                    ratio = 0.55f; // orange
                }

                int count = endIdx - startIdx + 1;
                double[] lats = new double[count];
                double[] lons = new double[count];
                for (int k = 0; k < count; k++) {
                    OsmRouteMatcher.LatLonPoint ll = polyline.get(startIdx + k);
                    lats[k] = ll.lat;
                    lons[k] = ll.lon;
                }
                trafficSegments.add(new Band7NavigationSession.TrafficSegment(lats, lons, ratio, delaySec));
            }
        }

        return new TomTomRouteResult(
                lengthMeters,
                travelTimeSeconds,
                trafficDelaySeconds,
                arrivalTime,
                polyline,
                instructions,
                trafficSegments
        );
    }

    public static int mapTomTomManeuverToNavAction(@Nullable String maneuver, @Nullable String message) {
        if (maneuver != null) {
            switch (maneuver.toUpperCase(Locale.US)) {
                case "TURN_LEFT":
                case "ROUNDABOUT_LEFT":
                    return NavigationInfoSpec.ACTION_TURN_LEFT;
                case "BEAR_LEFT":
                case "KEEP_LEFT":
                    return NavigationInfoSpec.ACTION_TURN_LEFT_SLIGHTLY;
                case "SHARP_LEFT":
                    return NavigationInfoSpec.ACTION_TURN_LEFT_SHARPLY;
                case "TURN_RIGHT":
                case "ROUNDABOUT_RIGHT":
                    return NavigationInfoSpec.ACTION_TURN_RIGHT;
                case "BEAR_RIGHT":
                case "KEEP_RIGHT":
                    return NavigationInfoSpec.ACTION_TURN_RIGHT_SLIGHTLY;
                case "SHARP_RIGHT":
                    return NavigationInfoSpec.ACTION_TURN_RIGHT_SHARPLY;
                case "MAKE_UTURN":
                    return NavigationInfoSpec.ACTION_UTURN_LEFT;
                case "ARRIVE":
                case "ARRIVE_LEFT":
                case "ARRIVE_RIGHT":
                    return NavigationInfoSpec.ACTION_FINISH;
                case "ENTER_HIGHWAY":
                case "ENTER_FREEWAY":
                case "TAKE_EXIT":
                case "MOTORWAY_EXIT_LEFT":
                case "MOTORWAY_EXIT_RIGHT":
                    return NavigationInfoSpec.ACTION_MERGE;
                case "STRAIGHT":
                case "FOLLOW":
                case "DEPART":
                    return NavigationInfoSpec.ACTION_CONTINUE;
                default:
                    break;
            }
        }
        return GoogleMapsNavigationParser.inferActionFromText(message);
    }

    /**
     * Fetches TomTom Vector Flow Tile (z=14, relative0) around (lat, lon) with a 45s cache
     * and decodes road segments with traffic_level < 0.70 (orange) or < 0.40 (red).
     */
    public static List<Band7NavigationSession.TrafficSegment> fetchTrafficFlowAround(double lat, double lon, String apiKey) {
        if (apiKey == null || apiKey.trim().isEmpty()) {
            return Collections.emptyList();
        }
        int[] xy = latLonToTileXY(lat, lon, TRAFFIC_TILE_ZOOM);
        String key = TRAFFIC_TILE_ZOOM + "_" + xy[0] + "_" + xy[1];
        long now = System.currentTimeMillis();
        synchronized (trafficTileCache) {
            CachedTrafficTile cached = trafficTileCache.get(key);
            if (cached != null && (now - cached.fetchedAtMs) < TRAFFIC_TILE_TTL_MS) {
                return cached.segments;
            }
        }

        HttpURLConnection conn = null;
        try {
            String urlStr = String.format(
                    Locale.US,
                    "https://api.tomtom.com/traffic/map/4/tile/flow/relative0/%d/%d/%d.pbf?key=%s",
                    TRAFFIC_TILE_ZOOM, xy[0], xy[1], URLEncoder.encode(apiKey.trim(), "UTF-8")
            );
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(7000);
            if (conn.getResponseCode() != 200) {
                return Collections.emptyList();
            }
            byte[] pbf = readBytesLimited(conn.getInputStream(), 1024 * 1024);
            List<Band7NavigationSession.TrafficSegment> decoded = decodeMvtTrafficTile(pbf, TRAFFIC_TILE_ZOOM, xy[0], xy[1]);
            synchronized (trafficTileCache) {
                trafficTileCache.put(key, new CachedTrafficTile(now, decoded));
            }
            return decoded;
        } catch (Exception e) {
            LOG.warn("Failed fetching TomTom traffic tile {}", key, e);
            return Collections.emptyList();
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public static int[] latLonToTileXY(double lat, double lon, int zoom) {
        int n = 1 << zoom;
        int x = (int) Math.floor((lon + 180.0) / 360.0 * n);
        double latRad = Math.toRadians(lat);
        int y = (int) Math.floor((1.0 - Math.log(Math.tan(latRad) + 1.0 / Math.cos(latRad)) / Math.PI) / 2.0 * n);
        x = Math.max(0, Math.min(n - 1, x));
        y = Math.max(0, Math.min(n - 1, y));
        return new int[]{x, y};
    }

    /** Lightweight pure-Java Mapbox Vector Tile (MVT v2) Protobuf decoder for TomTom Traffic Flow tiles. */
    public static List<Band7NavigationSession.TrafficSegment> decodeMvtTrafficTile(byte[] pbf, int z, int tileX, int tileY) {
        List<Band7NavigationSession.TrafficSegment> out = new ArrayList<>();
        if (pbf == null || pbf.length == 0) return out;

        ProtoReader root = new ProtoReader(pbf, 0, pbf.length);
        while (root.hasMore()) {
            int tag = root.readTag();
            int field = tag >>> 3;
            int wire = tag & 7;
            if (field == 3 && wire == 2) { // Layer
                byte[] layerBytes = root.readBytes();
                parseMvtLayer(layerBytes, z, tileX, tileY, out);
            } else {
                root.skipField(wire);
            }
        }
        return out;
    }

    private static void parseMvtLayer(byte[] data, int z, int tileX, int tileY,
                                      List<Band7NavigationSession.TrafficSegment> out) {
        int extent = 4096;
        List<String> keys = new ArrayList<>();
        List<Object> values = new ArrayList<>();
        List<byte[]> rawFeatures = new ArrayList<>();

        ProtoReader r = new ProtoReader(data, 0, data.length);
        while (r.hasMore()) {
            int tag = r.readTag();
            int field = tag >>> 3;
            int wire = tag & 7;
            if (field == 2 && wire == 2) {
                rawFeatures.add(r.readBytes());
            } else if (field == 3 && wire == 2) {
                keys.add(new String(r.readBytes(), StandardCharsets.UTF_8));
            } else if (field == 4 && wire == 2) {
                values.add(parseMvtValue(r.readBytes()));
            } else if (field == 5 && wire == 0) {
                extent = (int) r.readVarint();
            } else {
                r.skipField(wire);
            }
        }

        int trafficLevelKeyIdx = keys.indexOf("traffic_level");
        if (trafficLevelKeyIdx < 0) {
            return;
        }

        for (byte[] feat : rawFeatures) {
            parseMvtFeature(feat, trafficLevelKeyIdx, values, extent, z, tileX, tileY, out);
        }
    }

    @Nullable
    private static Object parseMvtValue(byte[] data) {
        ProtoReader r = new ProtoReader(data, 0, data.length);
        Object val = null;
        while (r.hasMore()) {
            int tag = r.readTag();
            int field = tag >>> 3;
            int wire = tag & 7;
            if (field == 1 && wire == 2) val = new String(r.readBytes(), StandardCharsets.UTF_8);
            else if (field == 2 && wire == 5) val = Float.intBitsToFloat(r.readFixed32());
            else if (field == 3 && wire == 1) val = Double.longBitsToDouble(r.readFixed64());
            else if (field == 4 && wire == 0) val = r.readVarint();
            else if (field == 5 && wire == 0) val = r.readVarint();
            else if (field == 6 && wire == 0) val = decodeZigZag64(r.readVarint());
            else r.skipField(wire);
        }
        return val;
    }

    private static void parseMvtFeature(byte[] data,
                                        int trafficLevelKeyIdx,
                                        List<Object> values,
                                        int extent,
                                        int z,
                                        int tileX,
                                        int tileY,
                                        List<Band7NavigationSession.TrafficSegment> out) {
        int geomType = 0;
        List<Integer> tags = new ArrayList<>();
        List<Integer> geomCmds = new ArrayList<>();

        ProtoReader r = new ProtoReader(data, 0, data.length);
        while (r.hasMore()) {
            int tag = r.readTag();
            int field = tag >>> 3;
            int wire = tag & 7;
            if (field == 2 && wire == 2) {
                byte[] packed = r.readBytes();
                ProtoReader pr = new ProtoReader(packed, 0, packed.length);
                while (pr.hasMore()) tags.add((int) pr.readVarint());
            } else if (field == 3 && wire == 0) {
                geomType = (int) r.readVarint();
            } else if (field == 4 && wire == 2) {
                byte[] packed = r.readBytes();
                ProtoReader pr = new ProtoReader(packed, 0, packed.length);
                while (pr.hasMore()) geomCmds.add((int) pr.readVarint());
            } else {
                r.skipField(wire);
            }
        }

        if (geomType != 2 || geomCmds.isEmpty()) return; // 2 = LINESTRING

        float trafficLevel = -1f;
        for (int i = 0; i + 1 < tags.size(); i += 2) {
            if (tags.get(i) == trafficLevelKeyIdx) {
                int vIdx = tags.get(i + 1);
                if (vIdx >= 0 && vIdx < values.size() && values.get(vIdx) instanceof Number) {
                    trafficLevel = ((Number) values.get(vIdx)).floatValue();
                }
                break;
            }
        }
        if (trafficLevel < 0f || trafficLevel >= 0.70f) {
            return; // Only keep congested/slow segments (< 70% free-flow)
        }

        List<double[]> curLatsLons = new ArrayList<>();
        int cx = 0;
        int cy = 0;
        int idx = 0;
        double n = 1 << z;

        while (idx < geomCmds.size()) {
            int cmdInt = geomCmds.get(idx++);
            int cmdId = cmdInt & 0x7;
            int count = cmdInt >>> 3;
            if (cmdId == 1 || cmdId == 2) { // MoveTo or LineTo
                for (int c = 0; c < count && idx + 1 < geomCmds.size(); c++) {
                    if (cmdId == 1 && curLatsLons.size() >= 2) {
                        emitDecodedSegment(curLatsLons, trafficLevel, out);
                        curLatsLons.clear();
                    }
                    cx += decodeZigZag32(geomCmds.get(idx++));
                    cy += decodeZigZag32(geomCmds.get(idx++));
                    double lon = ((tileX + (cx / (double) extent)) / n) * 360.0 - 180.0;
                    double mercY = Math.PI * (1.0 - 2.0 * (tileY + (cy / (double) extent)) / n);
                    double lat = Math.toDegrees(Math.atan(Math.sinh(mercY)));
                    curLatsLons.add(new double[]{lat, lon});
                }
            } else {
                break;
            }
        }
        if (curLatsLons.size() >= 2) {
            emitDecodedSegment(curLatsLons, trafficLevel, out);
        }
    }

    private static void emitDecodedSegment(List<double[]> pts,
                                           float trafficLevel,
                                           List<Band7NavigationSession.TrafficSegment> out) {
        double[] lats = new double[pts.size()];
        double[] lons = new double[pts.size()];
        for (int i = 0; i < pts.size(); i++) {
            lats[i] = pts.get(i)[0];
            lons[i] = pts.get(i)[1];
        }
        out.add(new Band7NavigationSession.TrafficSegment(lats, lons, trafficLevel, 0));
    }

    private static int decodeZigZag32(int n) {
        return (n >>> 1) ^ -(n & 1);
    }

    private static long decodeZigZag64(long n) {
        return (n >>> 1) ^ -(n & 1L);
    }

    private static final class ProtoReader {
        private final byte[] buf;
        private int pos;
        private final int limit;

        ProtoReader(byte[] buf, int offset, int len) {
            this.buf = buf;
            this.pos = offset;
            this.limit = offset + len;
        }

        boolean hasMore() {
            return pos < limit;
        }

        int readTag() {
            return (int) readVarint();
        }

        long readVarint() {
            long res = 0;
            int shift = 0;
            while (pos < limit) {
                int b = buf[pos++] & 0xFF;
                res |= (long) (b & 0x7F) << shift;
                if ((b & 0x80) == 0) return res;
                shift += 7;
            }
            return res;
        }

        int readFixed32() {
            if (pos + 4 > limit) {
                pos = limit;
                return 0;
            }
            int v = (buf[pos] & 0xFF)
                    | ((buf[pos + 1] & 0xFF) << 8)
                    | ((buf[pos + 2] & 0xFF) << 16)
                    | ((buf[pos + 3] & 0xFF) << 24);
            pos += 4;
            return v;
        }

        long readFixed64() {
            if (pos + 8 > limit) {
                pos = limit;
                return 0L;
            }
            long lo = readFixed32() & 0xFFFFFFFFL;
            long hi = readFixed32() & 0xFFFFFFFFL;
            return lo | (hi << 32);
        }

        byte[] readBytes() {
            int len = Math.max(0, (int) readVarint());
            int actual = Math.min(len, limit - pos);
            byte[] out = new byte[actual];
            System.arraycopy(buf, pos, out, 0, actual);
            pos += actual;
            return out;
        }

        void skipField(int wireType) {
            switch (wireType) {
                case 0:
                    readVarint();
                    break;
                case 1:
                    pos = Math.min(limit, pos + 8);
                    break;
                case 2:
                    int len = Math.max(0, (int) readVarint());
                    pos = Math.min(limit, pos + len);
                    break;
                case 5:
                    pos = Math.min(limit, pos + 4);
                    break;
                default:
                    pos = limit;
                    break;
            }
        }
    }

    private static String readUtf8Limited(InputStream is, int maxBytes) throws IOException {
        return new String(readBytesLimited(is, maxBytes), StandardCharsets.UTF_8);
    }

    private static byte[] readBytesLimited(InputStream is, int maxBytes) throws IOException {
        try (InputStream in = is; ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int total = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                int toWrite = Math.min(n, maxBytes - total);
                if (toWrite > 0) {
                    baos.write(buf, 0, toWrite);
                    total += toWrite;
                }
                if (total >= maxBytes) break;
            }
            return baos.toByteArray();
        }
    }
}
