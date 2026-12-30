package nodomain.freeyourgadget.gadgetbridge.devices.huawei;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.GoogleMapsNavigationParser;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.HuaweiBand7OsmMapRenderer;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.OsmOverpassClient;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.OsmRouteMatcher;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.packets.Watchface;
import nodomain.freeyourgadget.gadgetbridge.model.NavigationInfoSpec;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huawei.Band7NavigationBridgeManager;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huawei.HuaweiPhotoFaceManager;

import static org.junit.Assert.*;

public class TestHuaweiBand7Maps {

    private static double dLat(double meters) {
        return meters / 111_320.0;
    }

    private static double dLon(double meters, double refLat) {
        return meters / (111_320.0 * Math.cos(Math.toRadians(refLat)));
    }

    @Test
    public void testGoogleMapsIndonesianAndEnglishParsing() {
        GoogleMapsNavigationParser.SubTextParts id3 =
                GoogleMapsNavigationParser.parseSubText("13 mnt · 4,6 km · 11.55 WIB");
        assertTrue(id3.looksLikeNavigation);
        assertEquals("11.55", id3.eta);
        assertEquals("13 mnt • 4,6 km", id3.remainingSummary);

        GoogleMapsNavigationParser.SubTextParts id2 =
                GoogleMapsNavigationParser.parseSubText("5 mnt • 1,2 km");
        assertTrue(id2.looksLikeNavigation);
        assertEquals("5 mnt • 1,2 km", id2.remainingSummary);

        assertFalse(GoogleMapsNavigationParser.parseSubText("Bagikan lokasi Anda").looksLikeNavigation);

        assertEquals(200.0, GoogleMapsNavigationParser.parseDistanceMeters("200 m"), 0.01);
        assertEquals(1500.0, GoogleMapsNavigationParser.parseDistanceMeters("1,5 km"), 0.01);
        assertEquals(274.32, GoogleMapsNavigationParser.parseDistanceMeters("300 yd"), 0.1);
        assertEquals(804.67, GoogleMapsNavigationParser.parseDistanceMeters("0.5 mi"), 0.1);

        assertEquals(NavigationInfoSpec.ACTION_TURN_RIGHT,
                GoogleMapsNavigationParser.inferActionFromText("Belok kanan ke Jl. MH Thamrin"));
        assertEquals(NavigationInfoSpec.ACTION_TURN_LEFT_SLIGHTLY,
                GoogleMapsNavigationParser.inferActionFromText("Serong kiri menuju Jl. Sudirman"));
        assertEquals(NavigationInfoSpec.ACTION_ROUNDABOUT_RIGHT,
                GoogleMapsNavigationParser.inferActionFromText("Ambil jalan keluar kanan di bundaran"));
        assertEquals(NavigationInfoSpec.ACTION_UTURN_LEFT,
                GoogleMapsNavigationParser.inferActionFromText("Putar balik di perempatan"));
        assertEquals(NavigationInfoSpec.ACTION_FINISH,
                GoogleMapsNavigationParser.inferActionFromText("Anda telah tiba di tujuan"));

        NavigationInfoSpec spec = new NavigationInfoSpec();
        spec.distanceToTurn = "180 m";
        spec.instruction = "Belok kanan ke Jl. Sudirman";
        spec.nextAction = 0; // force text inference fallback
        spec.ETA = "11.55";
        GoogleMapsNavigationParser.NavState state = GoogleMapsNavigationParser.fromSpec(spec);
        assertTrue(state.active);
        assertEquals(180.0, state.distanceMeters, 0.01);
        assertEquals(NavigationInfoSpec.ACTION_TURN_RIGHT, state.action);
        assertEquals("Jl. Sudirman", state.roadName);
        assertEquals("180 m -> KANAN", GoogleMapsNavigationParser.formatCompactHudHeadline(state));

        assertFalse(GoogleMapsNavigationParser.fromSpec(new NavigationInfoSpec()).active);
        assertFalse(GoogleMapsNavigationParser.fromSpec(null).active);
    }

    @Test
    public void testCompassAndRoadNameMatching() {
        assertEquals(270.0, GoogleMapsNavigationParser.inferCompassBearingDeg("Ke arah barat"), 0.01);
        assertEquals(45.0, GoogleMapsNavigationParser.inferCompassBearingDeg("Arah Timur Laut di Jl. Sudirman"), 0.01);
        assertEquals(225.0, GoogleMapsNavigationParser.inferCompassBearingDeg("Head southwest onto Oak St"), 0.01);
        assertTrue(Double.isNaN(GoogleMapsNavigationParser.inferCompassBearingDeg("Belok kiri ke Jl. Raya Barat")));

        assertTrue(GoogleMapsNavigationParser.roadNamesMatch("Jl. MH Thamrin", "Jalan MH. Thamrin"));
        assertTrue(GoogleMapsNavigationParser.roadNamesMatch("Jl. Sudirman", "Jalan Jenderal Sudirman"));
        assertTrue(GoogleMapsNavigationParser.roadNamesMatch("Gg. Mawar II", "Gang Mawar II"));
        assertFalse(GoogleMapsNavigationParser.roadNamesMatch("Jl. Melati", "Jl. Anggrek"));
    }

    @Test
    public void testOsmGridQuantizationAndOverpassJsonParsing() throws Exception {
        double lat = -6.2088;
        double lon = 106.8456;
        String key = OsmOverpassClient.cellKeyFor(lat, lon);
        assertEquals("-621_10684", key);

        double[] bounds = OsmOverpassClient.cellBounds(key);
        assertEquals(-6.21, bounds[0], 1e-6);
        assertEquals(106.84, bounds[1], 1e-6);
        assertEquals(-6.20, bounds[2], 1e-6);
        assertEquals(106.85, bounds[3], 1e-6);

        // Near northern edge (< 250m from -6.20) should prefetch neighbor
        List<String> nearBorder = OsmOverpassClient.activeCellsAround(-6.201, 106.845);
        assertTrue(nearBorder.size() >= 2);
        assertTrue(nearBorder.contains("-621_10684"));
        assertTrue(nearBorder.contains("-620_10684"));

        String json = "{"
                + "\"elements\":["
                + "{\"type\":\"way\",\"id\":1,\"tags\":{\"highway\":\"primary\",\"name\":\"Jl. Thamrin\"},"
                + "\"geometry\":[{\"lat\":-6.19,\"lon\":106.82},{\"lat\":-6.20,\"lon\":106.82}]},"
                + "{\"type\":\"way\",\"id\":2,\"tags\":{\"highway\":\"residential\"},"
                + "\"geometry\":[{\"lat\":-6.205,\"lon\":106.845},{\"lat\":-6.206,\"lon\":106.846}]},"
                + "{\"type\":\"way\",\"id\":3,\"tags\":{\"highway\":\"service\"},\"geometry\":[{\"lat\":-6.2,\"lon\":106.8}]},"
                + "{\"type\":\"node\",\"id\":4,\"lat\":-6.2,\"lon\":106.8}"
                + "]}";
        OsmOverpassClient.OsmRoadTile tile = OsmOverpassClient.parseOverpassJson(key, json, 12345L);
        assertEquals(2, tile.roads.size());
        assertEquals(OsmOverpassClient.RoadClass.MAJOR, tile.roads.get(0).roadClass);
        assertEquals("Jl. Thamrin", tile.roads.get(0).name);
        assertEquals(2, tile.roads.get(0).lats.length);
        assertEquals(OsmOverpassClient.RoadClass.LOCAL, tile.roads.get(1).roadClass);
    }

    @Test
    public void testHeadingUpProjectionAndBearingGeometry() {
        double centerLat = -6.2000;
        double centerLon = 106.8400;
        double northLat = centerLat + (100.0 / 111_320.0);
        double eastLon = centerLon + (100.0 / (111_320.0 * Math.cos(Math.toRadians(centerLat))));

        // Facing North (0 deg): North is up (smaller Y), East is right (larger X)
        HuaweiBand7OsmMapRenderer.ProjectedPoint northWhenFacingN =
                HuaweiBand7OsmMapRenderer.projectPoint(northLat, centerLon, centerLat, centerLon, 0.0, 200.0, 97f, 206f, 97f);
        assertEquals(97f, northWhenFacingN.x, 0.5f);
        assertTrue(northWhenFacingN.y < 206f);

        HuaweiBand7OsmMapRenderer.ProjectedPoint eastWhenFacingN =
                HuaweiBand7OsmMapRenderer.projectPoint(centerLat, eastLon, centerLat, centerLon, 0.0, 200.0, 97f, 206f, 97f);
        assertTrue(eastWhenFacingN.x > 97f);
        assertEquals(206f, eastWhenFacingN.y, 0.5f);

        // Facing East (90 deg): East is straight up (x=97, y<206), North is left (x<97)
        HuaweiBand7OsmMapRenderer.ProjectedPoint eastWhenFacingE =
                HuaweiBand7OsmMapRenderer.projectPoint(centerLat, eastLon, centerLat, centerLon, 90.0, 200.0, 97f, 206f, 97f);
        assertEquals(97f, eastWhenFacingE.x, 0.5f);
        assertTrue(eastWhenFacingE.y < 206f);

        HuaweiBand7OsmMapRenderer.ProjectedPoint northWhenFacingE =
                HuaweiBand7OsmMapRenderer.projectPoint(northLat, centerLon, centerLat, centerLon, 90.0, 200.0, 97f, 206f, 97f);
        assertTrue(northWhenFacingE.x < 97f);
        assertEquals(206f, northWhenFacingE.y, 0.5f);

        assertEquals(40.0, HuaweiBand7OsmMapRenderer.bearingDeltaDeg(350.0, 30.0), 0.01);
        assertEquals(350.0, HuaweiBand7OsmMapRenderer.chooseRadiusMeters(null), 0.01);

        // Polyline leaving top of viewport gets cleanly clipped to inset HUD boundary (y = 54 + 12 = 66)
        List<HuaweiBand7OsmMapRenderer.ProjectedPoint> offscreen = Arrays.asList(
                new HuaweiBand7OsmMapRenderer.ProjectedPoint(97f, 206f),
                new HuaweiBand7OsmMapRenderer.ProjectedPoint(97f, -40f)
        );
        List<HuaweiBand7OsmMapRenderer.ProjectedPoint> clippedTop =
                HuaweiBand7OsmMapRenderer.clipRoutePolyline(offscreen, 194, 54f, 257.6f);
        assertEquals(2, clippedTop.size());
        assertEquals(97f, clippedTop.get(1).x, 0.5f);
        assertEquals(66f, clippedTop.get(1).y, 0.5f);

        // In-viewport T-junction turn remains completely unclipped
        List<HuaweiBand7OsmMapRenderer.ProjectedPoint> inViewTurn = Arrays.asList(
                new HuaweiBand7OsmMapRenderer.ProjectedPoint(97f, 206f),
                new HuaweiBand7OsmMapRenderer.ProjectedPoint(97f, 148f),
                new HuaweiBand7OsmMapRenderer.ProjectedPoint(48f, 148f)
        );
        List<HuaweiBand7OsmMapRenderer.ProjectedPoint> clippedTurn =
                HuaweiBand7OsmMapRenderer.clipRoutePolyline(inViewTurn, 194, 54f, 257.6f);
        assertEquals(3, clippedTurn.size());
        assertEquals(48f, clippedTurn.get(2).x, 0.5f);
    }

    @Test
    public void testOsmRouteMatcherTurnsAndAmbiguityGate() {
        double lat = -6.2000;
        double lon = 106.8400;

        // 1. Curved road forward trunk when CONTINUE
        OsmOverpassClient.OsmPolyline curvedMain = new OsmOverpassClient.OsmPolyline(
                OsmOverpassClient.RoadClass.MAJOR,
                "Jl. Raya Utama",
                new double[]{lat - dLat(40), lat + dLat(120), lat + dLat(240)},
                new double[]{lon, lon, lon + dLon(90, lat)}
        );
        GoogleMapsNavigationParser.NavState contNav = new GoogleMapsNavigationParser.NavState(
                "500 m", 500.0, "Tetap di Jl. Raya Utama", "Jl. Raya Utama",
                "12.00", "", NavigationInfoSpec.ACTION_CONTINUE, true
        );
        OsmRouteMatcher.MatchedRoute curvedMatched = OsmRouteMatcher.matchNextManeuver(
                lat, lon, 0.0, true, 350.0, Collections.singletonList(curvedMain), contNav
        );
        assertTrue(curvedMatched.snappedToRoad);
        assertFalse(curvedMatched.turnMatched);
        OsmRouteMatcher.LatLonPoint endPt = curvedMatched.pathPoints.get(curvedMatched.pathPoints.size() - 1);
        assertTrue("Curved trunk should bend east along OSM geometry", endPt.lon > lon + dLon(40, lat));

        // 2. Unambiguous T-junction turn LEFT (with slightly unsnapped 2.5m endpoint)
        OsmOverpassClient.OsmPolyline trunkRoad = new OsmOverpassClient.OsmPolyline(
                OsmOverpassClient.RoadClass.SECONDARY,
                "Jl. Raya",
                new double[]{lat - dLat(50), lat + dLat(240)},
                new double[]{lon, lon}
        );
        OsmOverpassClient.OsmPolyline leftBranch = new OsmOverpassClient.OsmPolyline(
                OsmOverpassClient.RoadClass.LOCAL,
                "Jalan Merdeka",
                new double[]{lat + dLat(120), lat + dLat(120)},
                new double[]{lon - dLon(2.5, lat), lon - dLon(110, lat)}
        );
        GoogleMapsNavigationParser.NavState leftNav = new GoogleMapsNavigationParser.NavState(
                "120 m", 120.0, "Belok kiri ke Jl. Merdeka", "Jl. Merdeka",
                "12.05", "", NavigationInfoSpec.ACTION_TURN_LEFT, true
        );
        OsmRouteMatcher.MatchedRoute leftMatched = OsmRouteMatcher.matchNextManeuver(
                lat, lon, 0.0, true, 200.0, Arrays.asList(trunkRoad, leftBranch), leftNav
        );
        assertTrue(leftMatched.snappedToRoad);
        assertTrue("Should lock onto T-junction left branch", leftMatched.turnMatched);
        OsmRouteMatcher.LatLonPoint leftTip = leftMatched.pathPoints.get(leftMatched.pathPoints.size() - 1);
        assertTrue("Turn tip should extend West onto Jl. Merdeka", leftTip.lon < lon - dLon(50, lat));

        // Opposite action (TURN_RIGHT) when only LEFT branch exists -> must reject turning left
        GoogleMapsNavigationParser.NavState rightNav = new GoogleMapsNavigationParser.NavState(
                "120 m", 120.0, "Belok kanan", "",
                "12.05", "", NavigationInfoSpec.ACTION_TURN_RIGHT, true
        );
        OsmRouteMatcher.MatchedRoute wrongTurn = OsmRouteMatcher.matchNextManeuver(
                lat, lon, 0.0, true, 200.0, Arrays.asList(trunkRoad, leftBranch), rightNav
        );
        assertTrue(wrongTurn.snappedToRoad);
        assertFalse(wrongTurn.turnMatched);

        // 3. Strict Ambiguity Gate: two close unnamed left alleys -> refuse to guess
        OsmOverpassClient.OsmPolyline alley1 = new OsmOverpassClient.OsmPolyline(
                OsmOverpassClient.RoadClass.LOCAL,
                "",
                new double[]{lat + dLat(95), lat + dLat(95)},
                new double[]{lon, lon - dLon(90, lat)}
        );
        OsmOverpassClient.OsmPolyline alley2 = new OsmOverpassClient.OsmPolyline(
                OsmOverpassClient.RoadClass.LOCAL,
                "",
                new double[]{lat + dLat(115), lat + dLat(115)},
                new double[]{lon, lon - dLon(90, lat)}
        );
        GoogleMapsNavigationParser.NavState unnamedLeft = new GoogleMapsNavigationParser.NavState(
                "105 m", 105.0, "Belok kiri", "",
                "12.05", "", NavigationInfoSpec.ACTION_TURN_LEFT, true
        );
        OsmRouteMatcher.MatchedRoute ambigMatched = OsmRouteMatcher.matchNextManeuver(
                lat, lon, 0.0, true, 200.0, Arrays.asList(trunkRoad, alley1, alley2), unnamedLeft
        );
        assertTrue(ambigMatched.snappedToRoad);
        assertFalse("Ambiguous unnamed alleys must not guess branch", ambigMatched.turnMatched);

        // 4. Same two close alleys WITH street names -> locks cleanly onto Jl. Mawar
        OsmOverpassClient.OsmPolyline alleyMelati = new OsmOverpassClient.OsmPolyline(
                OsmOverpassClient.RoadClass.LOCAL,
                "Jalan Melati",
                new double[]{lat + dLat(95), lat + dLat(95)},
                new double[]{lon, lon - dLon(90, lat)}
        );
        OsmOverpassClient.OsmPolyline alleyMawar = new OsmOverpassClient.OsmPolyline(
                OsmOverpassClient.RoadClass.LOCAL,
                "Jalan Mawar",
                new double[]{lat + dLat(115), lat + dLat(115)},
                new double[]{lon, lon - dLon(90, lat)}
        );
        GoogleMapsNavigationParser.NavState mawarLeft = new GoogleMapsNavigationParser.NavState(
                "105 m", 105.0, "Belok kiri ke Jl. Mawar", "Jl. Mawar",
                "12.05", "", NavigationInfoSpec.ACTION_TURN_LEFT, true
        );
        OsmRouteMatcher.MatchedRoute namedMatched = OsmRouteMatcher.matchNextManeuver(
                lat, lon, 0.0, true, 200.0, Arrays.asList(trunkRoad, alleyMelati, alleyMawar), mawarLeft
        );
        assertTrue(namedMatched.snappedToRoad);
        assertTrue("Matching street name should break close-alley ambiguity", namedMatched.turnMatched);
        OsmRouteMatcher.LatLonPoint namedTip = namedMatched.pathPoints.get(namedMatched.pathPoints.size() - 1);
        assertEquals(lat + dLat(115), namedTip.lat, dLat(5));
        assertTrue(namedTip.lon < lon - dLon(50, lat));

        // 5. Compass refinement aligns West (270 deg) to a 255 deg WSW street
        OsmOverpassClient.OsmPolyline wswRoad = new OsmOverpassClient.OsmPolyline(
                OsmOverpassClient.RoadClass.SECONDARY,
                "Jl. Barat",
                new double[]{lat - dLat(26), lat + dLat(26)},
                new double[]{lon - dLon(97, lat), lon + dLon(97, lat)}
        );
        double refined = OsmRouteMatcher.refineBearingWithNearestRoad(
                lat, lon, Collections.singletonList(wswRoad), 270.0, 50.0);
        assertEquals(255.0, refined, 3.0);

        // Undirected stationary disambiguation: unique turn North onto Jl. Merdeka fixes orientation
        OsmRouteMatcher.MatchedRoute undirected = OsmRouteMatcher.matchNextManeuver(
                lat, lon, 0.0, false, 200.0, Arrays.asList(trunkRoad, leftBranch), leftNav);
        assertTrue(undirected.turnMatched);
        assertEquals(0.0, undirected.effectiveBearingDeg, 2.0);
    }

    @Test
    public void testGatekeeperAndPreviousWatchfaceSelection() throws Exception {
        // Gatekeeper checks
        assertFalse(Band7NavigationBridgeManager.shouldTriggerMapUpload(false, false, 100_000, 0, 20_000, false, 500, 90, true, true));
        assertFalse(Band7NavigationBridgeManager.shouldTriggerMapUpload(true, true, 100_000, 0, 20_000, false, 500, 90, true, true));
        assertTrue(Band7NavigationBridgeManager.shouldTriggerMapUpload(true, false, 1000, 0, 20_000, false, 0, 0, false, false));
        // Inside cooldown window (12s < 20s) even with 300m move -> hold
        assertFalse(Band7NavigationBridgeManager.shouldTriggerMapUpload(true, false, 12_000, 0, 20_000, true, 300, 0, false, false));
        // Outside cooldown + >= 100m -> upload
        assertTrue(Band7NavigationBridgeManager.shouldTriggerMapUpload(true, false, 21_000, 0, 20_000, true, 105, 0, false, false));
        // Outside cooldown + >= 35 deg turn -> upload
        assertTrue(Band7NavigationBridgeManager.shouldTriggerMapUpload(true, false, 21_000, 0, 20_000, true, 10, 40, false, false));
        // Outside cooldown + tiny drift -> skip
        assertFalse(Band7NavigationBridgeManager.shouldTriggerMapUpload(true, false, 25_000, 0, 20_000, true, 12, 5, false, false));
        // New OSM tile arrived after 11s -> upload
        assertTrue(Band7NavigationBridgeManager.shouldTriggerMapUpload(true, false, 11_000, 0, 15_000, true, 5, 0, false, true));

        // 3-Zone gatekeeper checks:
        // Pre-load urgent turn (<= 260m) bypasses 15s cruise cooldown after 4s BLE gap
        assertTrue(Band7NavigationBridgeManager.shouldTriggerMapUpload(
                true, false, 4_000, 0, 15_000, true, 20, 0, true, false, false, false));
        // Inside 3.5s BLE safety gap -> hold even for urgent turn
        assertFalse(Band7NavigationBridgeManager.shouldTriggerMapUpload(
                true, false, 2_500, 0, 15_000, true, 20, 0, true, false, false, false));
        // Inside <= 140m turn freeze zone -> hold even if 16s elapsed and 120m moved
        assertFalse(Band7NavigationBridgeManager.shouldTriggerMapUpload(
                true, false, 16_000, 0, 15_000, true, 120, 45, false, true, false, false));
        // Post-turn recovery (maneuver changed) unfreezes and bypasses 15s cooldown after 4s
        assertTrue(Band7NavigationBridgeManager.shouldTriggerMapUpload(
                true, false, 4_000, 0, 15_000, true, 30, 60, false, false, true, false));

        // Previous non-photo watchface detection matching real Band 7 watchface types
        Watchface.InstalledWatchfaceInfo photo = new Watchface.InstalledWatchfaceInfo(
                new HuaweiTLV().put(3, "103029751").put(4, "2.1.9012").put(5, (byte) 0x2A));
        Watchface.InstalledWatchfaceInfo refreshingCurrent = new Watchface.InstalledWatchfaceInfo(
                new HuaweiTLV().put(3, "103029707").put(4, "2.1.9").put(5, (byte) 0x05));
        assertEquals("103029707_2.1.9",
                HuaweiPhotoFaceManager.selectPreviousNonPhotoWatchface(Arrays.asList(photo, refreshingCurrent)));

        // When Photo Watch Face is currently active (bit 0 = 1 -> 0x2B), should return null
        Watchface.InstalledWatchfaceInfo photoCurrent = new Watchface.InstalledWatchfaceInfo(
                new HuaweiTLV().put(3, "103029751").put(4, "2.1.9012").put(5, (byte) 0x2B));
        Watchface.InstalledWatchfaceInfo refreshingInactive = new Watchface.InstalledWatchfaceInfo(
                new HuaweiTLV().put(3, "103029707").put(4, "2.1.9").put(5, (byte) 0x04));
        assertNull(HuaweiPhotoFaceManager.selectPreviousNonPhotoWatchface(
                Collections.unmodifiableList(Arrays.asList(photoCurrent, refreshingInactive))));
    }

    @Test
    public void testTomTomShareParsingRouteJsonAndMvtDecoder() throws Exception {
        nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.TomTomApiClient.ResolvedDestination geo =
                nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.TomTomApiClient
                        .parseSharedInput("geo:-6.2088,106.8456?q=Monas+Jakarta");
        assertTrue(geo.hasCoordinates);
        assertEquals(-6.2088, geo.lat, 1e-4);
        assertEquals(106.8456, geo.lon, 1e-4);
        assertEquals("Monas Jakarta", geo.label);

        nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.TomTomApiClient.ResolvedDestination gmaps =
                nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.TomTomApiClient
                        .parseSharedInput("Bundaran HI\nhttps://www.google.com/maps/place/Bundaran+HI/@-6.1950,106.8230,17z/data=!3d-6.19496!4d106.82306");
        assertTrue(gmaps.hasCoordinates);
        assertEquals(-6.19496, gmaps.lat, 1e-4);
        assertEquals(106.82306, gmaps.lon, 1e-4);
        assertEquals("Bundaran HI", gmaps.label);

        String routeJson = "{"
                + "\"routes\":[{"
                + "\"summary\":{\"lengthInMeters\":1250,\"travelTimeInSeconds\":360,\"trafficDelayInSeconds\":120,\"arrivalTime\":\"2026-12-30T09:00:00+07:00\"},"
                + "\"legs\":[{\"points\":["
                + "{\"latitude\":-6.2000,\"longitude\":106.8400},"
                + "{\"latitude\":-6.1990,\"longitude\":106.8400},"
                + "{\"latitude\":-6.1990,\"longitude\":106.8415}"
                + "]}],"
                + "\"guidance\":{\"instructions\":["
                + "{\"routeOffsetInMeters\":0,\"point\":{\"latitude\":-6.2000,\"longitude\":106.8400},\"maneuver\":\"DEPART\",\"message\":\"Jalan terus\",\"street\":\"Jl. Sudirman\"},"
                + "{\"routeOffsetInMeters\":120,\"point\":{\"latitude\":-6.1990,\"longitude\":106.8400},\"maneuver\":\"TURN_RIGHT\",\"message\":\"Belok kanan ke Jl. Merdeka\",\"street\":\"Jl. Merdeka\"}"
                + "]},"
                + "\"sections\":[{\"startPointIndex\":0,\"endPointIndex\":1,\"sectionType\":\"TRAFFIC\",\"simpleCategory\":\"JAM\",\"magnitudeOfDelay\":4,\"delayInSeconds\":120}]"
                + "}]}";
        nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.TomTomApiClient.TomTomRouteResult route =
                nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.TomTomApiClient.parseRouteResponse(routeJson);
        assertEquals(1250, route.lengthMeters);
        assertEquals(120, route.trafficDelaySeconds);
        assertEquals(3, route.polyline.size());
        assertEquals(2, route.instructions.size());
        assertEquals(NavigationInfoSpec.ACTION_TURN_RIGHT, route.instructions.get(1).navAction);
        assertEquals(1, route.trafficSegments.size());
        assertTrue(route.trafficSegments.get(0).speedRatio < 0.40f);
    }

    @Test
    public void testTomTomSessionUserLocationAndSliceRouteAheadBearing() {
        double lat = -6.2000;
        double lon = 106.8400;
        nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.Band7NavigationSession.clearTomTomSession();
        assertFalse(nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.Band7NavigationSession.hasUserLocation());

        nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.Band7NavigationSession.setLastUserLocation(lat, lon, 88.5f, true);
        assertTrue(nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.Band7NavigationSession.hasUserLocation());
        assertEquals(lat, nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.Band7NavigationSession.getLastUserLat(), 1e-6);
        assertEquals(lon, nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.Band7NavigationSession.getLastUserLon(), 1e-6);
        assertTrue(nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.Band7NavigationSession.hasUserBearing());
        assertEquals(88.5f, nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.Band7NavigationSession.getLastUserBearing(), 0.01f);

        nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.Band7NavigationSession.clearTomTomSession();
        assertFalse(nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.Band7NavigationSession.hasUserLocation());
        assertFalse(nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.Band7NavigationSession.hasUserBearing());

        // Eastbound route starting at user location; stationary bearing (0.0) should orient East (~90 deg)
        List<OsmRouteMatcher.LatLonPoint> eastRoute = Arrays.asList(
                new OsmRouteMatcher.LatLonPoint(lat, lon),
                new OsmRouteMatcher.LatLonPoint(lat, lon + dLon(60, lat)),
                new OsmRouteMatcher.LatLonPoint(lat, lon + dLon(180, lat))
        );
        OsmRouteMatcher.MatchedRoute sliced = HuaweiBand7OsmMapRenderer.sliceRouteAhead(
                lat, lon, 0.0, 220.0, eastRoute, false
        );
        assertTrue("TomTom route slice must produce at least 2 points", sliced.snappedToRoad);
        assertTrue(sliced.pathPoints.size() >= 2);
        assertEquals(90.0, sliced.effectiveBearingDeg, 5.0);
    }

    @Test
    public void testTomTomTravelModeDetectionAndRouteUrl() throws Exception {
        assertEquals(
                nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.TomTomApiClient.TravelMode.MOTORCYCLE,
                nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.TomTomApiClient.detectTravelMode(
                        "https://www.google.com/maps/dir/?api=1&destination=-6.2,106.8&travelmode=two-wheeler"
                )
        );
        assertEquals(
                nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.TomTomApiClient.TravelMode.MOTORCYCLE,
                nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.TomTomApiClient.detectTravelMode(
                        "https://www.google.com/maps/dir/A/B/@-6.2,106.8,15z/data=!4m2!4m1!3e9"
                )
        );
        assertEquals(
                nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.TomTomApiClient.TravelMode.CAR,
                nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.TomTomApiClient.detectTravelMode(
                        "https://www.google.com/maps/dir/?api=1&destination=-6.2,106.8&travelmode=driving"
                )
        );
        assertNull(
                nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.TomTomApiClient.detectTravelMode(
                        "https://www.google.com/maps/place/Monas/@-6.1754,106.8272,17z"
                )
        );

        String motoUrl = nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.TomTomApiClient.buildCalculateRouteUrl(
                -6.2, 106.8, -6.1754, 106.8272, "TEST_KEY",
                nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.TomTomApiClient.TravelMode.MOTORCYCLE
        );
        assertTrue(motoUrl.contains("travelMode=motorcycle"));
        assertTrue(motoUrl.contains("avoid=tollRoads"));

        String carUrl = nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.TomTomApiClient.buildCalculateRouteUrl(
                -6.2, 106.8, -6.1754, 106.8272, "TEST_KEY",
                nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.TomTomApiClient.TravelMode.CAR
        );
        assertTrue(carUrl.contains("travelMode=car"));
        assertFalse(carUrl.contains("avoid=tollRoads"));
    }
}
