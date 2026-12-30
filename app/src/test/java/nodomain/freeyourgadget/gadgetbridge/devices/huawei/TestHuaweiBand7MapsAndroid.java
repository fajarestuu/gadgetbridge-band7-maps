package nodomain.freeyourgadget.gadgetbridge.devices.huawei;

import android.app.Notification;
import android.content.SharedPreferences;
import android.os.UserHandle;
import android.service.notification.StatusBarNotification;

import org.junit.Test;
import org.mockito.Mockito;

import java.util.Collections;

import nodomain.freeyourgadget.gadgetbridge.GBApplication;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.GoogleMapsNavigationParser;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.HuaweiBand7OsmMapRenderer;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.OsmOverpassClient;
import nodomain.freeyourgadget.gadgetbridge.externalevents.notifications.GoogleMapsNotificationHandler;
import nodomain.freeyourgadget.gadgetbridge.impl.GBDevice;
import nodomain.freeyourgadget.gadgetbridge.model.DeviceType;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huawei.Band7NavigationBridgeManager;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huawei.HuaweiSupportProvider;
import nodomain.freeyourgadget.gadgetbridge.test.TestBase;

import static org.junit.Assert.*;
import static org.mockito.Mockito.when;

public class TestHuaweiBand7MapsAndroid extends TestBase {

    @Test
    public void testOsmMapRendererProducesCompactRgb565RleFrame() {
        double centerLat = -6.2088;
        double centerLon = 106.8456;
        OsmOverpassClient.OsmPolyline road = new OsmOverpassClient.OsmPolyline(
                OsmOverpassClient.RoadClass.MAJOR,
                "Jl. Sudirman",
                new double[]{centerLat - 0.002, centerLat, centerLat + 0.002},
                new double[]{centerLon, centerLon, centerLon + 0.001}
        );
        GoogleMapsNavigationParser.NavState nav = new GoogleMapsNavigationParser.NavState(
                "120 m", 120.0, "Belok kanan ke Jl. MH Thamrin", "Jl. MH Thamrin",
                "14.15", "5 mnt • 1,4 km",
                nodomain.freeyourgadget.gadgetbridge.model.NavigationInfoSpec.ACTION_TURN_RIGHT, true
        );

        HuaweiBand7TestMapRenderer.RenderedMap frame = HuaweiBand7OsmMapRenderer.renderFrame(
                194, 368, HuaweiPhotoFaceCodec.Format.RGB565,
                centerLat, centerLon, 15.0,
                Collections.singletonList(road), nav, true
        );
        assertEquals(194, frame.width);
        assertEquals(368, frame.height);
        assertEquals(194 * 368, frame.argbPixels.length);
        assertTrue(frame.binBytes.length > 16);
        assertTrue("Expected compact RLE payload < 40 KB, got " + frame.binBytes.length, frame.binBytes.length < 40_000);
        // Header magic 45 23 65 F5 (RGB565)
        assertEquals((byte) 0x45, frame.binBytes[0]);
        assertEquals((byte) 0x23, frame.binBytes[1]);
        assertEquals((byte) 0x65, frame.binBytes[2]);
        assertEquals((byte) 0xF5, frame.binBytes[3]);

        // Offline / no-GPS fallback renders cleanly without crashing
        HuaweiBand7TestMapRenderer.RenderedMap offline = HuaweiBand7OsmMapRenderer.renderFrame(
                194, 368, HuaweiPhotoFaceCodec.Format.RGB565,
                0.0, 0.0, 0.0, null, null, false
        );
        assertTrue(offline.binBytes.length > 16);
    }

    @Test
    public void testGoogleMapsNotificationHandlerIndonesianAndPromoFilter() {
        GoogleMapsNotificationHandler handler = new GoogleMapsNotificationHandler();

        Notification navNotif = new Notification.Builder(app)
                .setContentTitle("150 m")
                .setContentText("Belok kanan ke Jl. MH Thamrin")
                .setSubText("8 mnt · 2,4 km · 14.30 WIB")
                .setOngoing(true)
                .setCategory("navigation")
                .setLocalOnly(true)
                .build();

        StatusBarNotification sbnNav = Mockito.mock(StatusBarNotification.class);
        when(sbnNav.getPackageName()).thenReturn("com.google.android.apps.maps");
        when(sbnNav.getNotification()).thenReturn(navNotif);
        when(sbnNav.isOngoing()).thenReturn(true);
        when(sbnNav.getKey()).thenReturn("0|com.google.android.apps.maps|1||0");

        assertTrue(handler.handle(app, sbnNav));
        assertTrue(handler.handleRemove(sbnNav));

        // Promotional / non-navigation Google Maps alert should NOT be hijacked
        Notification promoNotif = new Notification.Builder(app)
                .setContentTitle("Bagikan ulasan Anda")
                .setContentText("Bagaimana kunjungan Anda ke Monas?")
                .setCategory("recommendation")
                .build();

        StatusBarNotification sbnPromo = Mockito.mock(StatusBarNotification.class);
        when(sbnPromo.getPackageName()).thenReturn("com.google.android.apps.maps");
        when(sbnPromo.getNotification()).thenReturn(promoNotif);
        when(sbnPromo.isOngoing()).thenReturn(false);
        when(sbnPromo.getKey()).thenReturn("0|com.google.android.apps.maps|2||0");

        assertFalse(handler.handle(app, sbnPromo));
    }

    @Test
    public void testIndependentChannelTogglesPreferences() {
        String mac = "14:51:20:9E:25:46";
        GBDevice device = new GBDevice(mac, "Huawei Band 7", "Band 7", null, DeviceType.HUAWEIBAND7);
        HuaweiSupportProvider support = Mockito.mock(HuaweiSupportProvider.class);
        when(support.getDevice()).thenReturn(device);
        when(support.getDeviceMac()).thenReturn(mac);
        when(support.getContext()).thenReturn(app);

        Band7NavigationBridgeManager bridge = new Band7NavigationBridgeManager(support);
        SharedPreferences prefs = GBApplication.getDeviceSpecificSharedPrefs(mac);
        prefs.edit().clear().commit();

        // Defaults: both enabled + auto-restore + 15s interval
        assertTrue(bridge.isRenderMapsEnabled());
        assertTrue(bridge.isNotifEnabled());
        assertTrue(bridge.isAutoRestoreEnabled());
        assertEquals(15_000L, bridge.getMinRefreshIntervalMs());

        // Turn off Maps only -> notifications still enabled
        prefs.edit()
                .putBoolean(HuaweiConstants.PREF_BAND7_MAPS_RENDER_ENABLED, false)
                .putBoolean(HuaweiConstants.PREF_BAND7_MAPS_NOTIF_ENABLED, true)
                .commit();
        assertFalse(bridge.isRenderMapsEnabled());
        assertTrue(bridge.isNotifEnabled());

        // Turn off Notifications only -> Maps enabled
        prefs.edit()
                .putBoolean(HuaweiConstants.PREF_BAND7_MAPS_RENDER_ENABLED, true)
                .putBoolean(HuaweiConstants.PREF_BAND7_MAPS_NOTIF_ENABLED, false)
                .commit();
        assertTrue(bridge.isRenderMapsEnabled());
        assertFalse(bridge.isNotifEnabled());

        // Turn off both
        prefs.edit()
                .putBoolean(HuaweiConstants.PREF_BAND7_MAPS_RENDER_ENABLED, false)
                .putBoolean(HuaweiConstants.PREF_BAND7_MAPS_NOTIF_ENABLED, false)
                .putString(HuaweiConstants.PREF_BAND7_MAPS_REFRESH_INTERVAL, "45")
                .commit();
        assertFalse(bridge.isRenderMapsEnabled());
        assertFalse(bridge.isNotifEnabled());
        assertEquals(45_000L, bridge.getMinRefreshIntervalMs());
    }

    @Test
    public void testCoordinatorDimensionFallbackWithoutWatchfaceParams() {
        nodomain.freeyourgadget.gadgetbridge.devices.huawei.huaweiband7.HuaweiBand7Coordinator coord =
                new nodomain.freeyourgadget.gadgetbridge.devices.huawei.huaweiband7.HuaweiBand7Coordinator();
        assertEquals(0, coord.getHuaweiCoordinator().getWidth());
        assertEquals(0, coord.getHuaweiCoordinator().getHeight());
    }

    @Test
    public void testPhotoFaceTimeoutAndDisposeCleanup() {
        GBDevice device = Mockito.mock(GBDevice.class);
        when(device.isConnected()).thenReturn(true);
        HuaweiSupportProvider support = Mockito.mock(HuaweiSupportProvider.class);
        nodomain.freeyourgadget.gadgetbridge.service.devices.huawei.HuaweiWatchfaceManager wfMgr =
                Mockito.mock(nodomain.freeyourgadget.gadgetbridge.service.devices.huawei.HuaweiWatchfaceManager.class);
        when(support.getDevice()).thenReturn(device);
        when(support.getContext()).thenReturn(app);
        when(support.getHuaweiWatchfaceManager()).thenReturn(wfMgr);
        HuaweiPacket.ParamsProvider paramsProvider = new HuaweiPacket.ParamsProvider();
        paramsProvider.setTransactionsCrypted(false);
        paramsProvider.setSliceSize(250);
        paramsProvider.setMtu(240);
        when(support.getParamsProvider()).thenReturn(paramsProvider);
        when(support.isBLE()).thenReturn(true);
        when(support.createLeTransactionBuilder(Mockito.anyString())).thenReturn(
                Mockito.mock(nodomain.freeyourgadget.gadgetbridge.service.btle.TransactionBuilder.class));
        when(support.getHuaweiCoordinator()).thenReturn(
                new nodomain.freeyourgadget.gadgetbridge.devices.huawei.huaweiband7.HuaweiBand7Coordinator().getHuaweiCoordinator());

        nodomain.freeyourgadget.gadgetbridge.service.devices.huawei.HuaweiPhotoFaceManager manager =
                new nodomain.freeyourgadget.gadgetbridge.service.devices.huawei.HuaweiPhotoFaceManager(support);
        assertFalse(manager.isBusy());

        manager.startMapUpload(
                (w, h, fmt, idx) -> HuaweiBand7TestMapRenderer.renderTestFrame(w, h, fmt, idx),
                true,
                null
        );
        assertTrue(manager.isBusy());
        // Should exit busy cleanly after dispose and clear active ResponseManager handler
        manager.dispose();
        assertFalse(manager.isBusy());
        Mockito.verify(support, Mockito.atLeastOnce()).removeInProgressRequests(Mockito.any());

        // When serialization throws (crypted=true without secret key), callback reports error and exits busy
        paramsProvider.setTransactionsCrypted(true);
        final boolean[] errSuccess = {true};
        final String[] errMsg = {null};
        manager.startMapUpload(
                (w, h, fmt, idx) -> HuaweiBand7TestMapRenderer.renderTestFrame(w, h, fmt, idx),
                true,
                (success, message) -> {
                    errSuccess[0] = success;
                    errMsg[0] = message;
                }
        );
        assertFalse(errSuccess[0]);
        assertNotNull(errMsg[0]);
        assertFalse(manager.isBusy());
    }

    @Test
    public void testOsmMapRendererWithSnappedTJunctionAndTriangleArrow() {
        double centerLat = -6.2000;
        double centerLon = 106.8400;
        double dLatNorth = 120.0 / 111_320.0;
        double dLonWest = 100.0 / (111_320.0 * Math.cos(Math.toRadians(centerLat)));

        OsmOverpassClient.OsmPolyline trunk = new OsmOverpassClient.OsmPolyline(
                OsmOverpassClient.RoadClass.SECONDARY,
                "Jl. Raya",
                new double[]{centerLat - 0.0005, centerLat + 0.0022},
                new double[]{centerLon, centerLon}
        );
        OsmOverpassClient.OsmPolyline leftTurn = new OsmOverpassClient.OsmPolyline(
                OsmOverpassClient.RoadClass.LOCAL,
                "Jl. Merdeka",
                new double[]{centerLat + dLatNorth, centerLat + dLatNorth},
                new double[]{centerLon, centerLon - dLonWest}
        );
        java.util.List<OsmOverpassClient.OsmPolyline> roads = java.util.Arrays.asList(trunk, leftTurn);

        int[] actions = {
                nodomain.freeyourgadget.gadgetbridge.model.NavigationInfoSpec.ACTION_TURN_LEFT,
                nodomain.freeyourgadget.gadgetbridge.model.NavigationInfoSpec.ACTION_FINISH,
                nodomain.freeyourgadget.gadgetbridge.model.NavigationInfoSpec.ACTION_UTURN_RIGHT,
                nodomain.freeyourgadget.gadgetbridge.model.NavigationInfoSpec.ACTION_CONTINUE
        };
        for (int act : actions) {
            GoogleMapsNavigationParser.NavState nav = new GoogleMapsNavigationParser.NavState(
                    "120 m", 120.0, "Belok kiri ke Jl. Merdeka", "Jl. Merdeka",
                    "12.05", "4 mnt • 1,2 km", act, true
            );
            HuaweiBand7TestMapRenderer.RenderedMap frame = HuaweiBand7OsmMapRenderer.renderFrame(
                    194, 368, HuaweiPhotoFaceCodec.Format.RGB565,
                    centerLat, centerLon, 0.0,
                    roads, nav, true, false
            );
            assertEquals(194 * 368, frame.argbPixels.length);
            assertTrue(frame.binBytes.length > 16);
            assertTrue(frame.binBytes.length < 40_000);
            assertEquals((byte) 0x45, frame.binBytes[0]);
            assertEquals((byte) 0x23, frame.binBytes[1]);
            assertEquals((byte) 0x65, frame.binBytes[2]);
            assertEquals((byte) 0xF5, frame.binBytes[3]);
        }
    }

    @Test
    public void testTomTomTrafficOverlayAndDefaultNavigationSession() {
        double centerLat = -6.2000;
        double centerLon = 106.8400;

        java.util.List<nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.OsmRouteMatcher.LatLonPoint> routePts =
                java.util.Arrays.asList(
                        new nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.OsmRouteMatcher.LatLonPoint(centerLat, centerLon),
                        new nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.OsmRouteMatcher.LatLonPoint(centerLat + 0.001, centerLon),
                        new nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.OsmRouteMatcher.LatLonPoint(centerLat + 0.001, centerLon + 0.001)
                );
        java.util.List<nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.Band7NavigationSession.TrafficSegment> traffic =
                java.util.Arrays.asList(
                        new nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.Band7NavigationSession.TrafficSegment(
                                new double[]{centerLat, centerLat + 0.001},
                                new double[]{centerLon, centerLon},
                                0.25f, 120
                        ),
                        new nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.Band7NavigationSession.TrafficSegment(
                                new double[]{centerLat + 0.001, centerLat + 0.001},
                                new double[]{centerLon, centerLon + 0.001},
                                0.55f, 30
                        )
                );
        GoogleMapsNavigationParser.NavState nav = new GoogleMapsNavigationParser.NavState(
                "110 m", 110.0, "Belok kanan ke Jl. Merdeka", "Jl. Merdeka",
                "12.05", "", nodomain.freeyourgadget.gadgetbridge.model.NavigationInfoSpec.ACTION_TURN_RIGHT, true
        );
        HuaweiBand7TestMapRenderer.RenderedMap frame = HuaweiBand7OsmMapRenderer.renderFrame(
                194, 368, HuaweiPhotoFaceCodec.Format.RGB565,
                centerLat, centerLon, 0.0,
                Collections.emptyList(), nav, true, true,
                routePts, traffic, 120
        );
        assertEquals(194 * 368, frame.argbPixels.length);
        assertTrue(frame.binBytes.length > 16);
        assertTrue(frame.binBytes.length < 40_000);

        nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.Band7NavigationSession.setDefaultNavigationDeviceMac("14:51:20:9E:25:46");
        assertEquals("14:51:20:9E:25:46",
                nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.Band7NavigationSession.getDefaultNavigationDeviceMac());
        nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.Band7NavigationSession.setDefaultNavigationDeviceMac("");
    }
}
