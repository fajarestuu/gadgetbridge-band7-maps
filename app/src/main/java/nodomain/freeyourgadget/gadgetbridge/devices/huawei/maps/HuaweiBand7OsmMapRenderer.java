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

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;

import androidx.annotation.Nullable;

import java.io.ByteArrayOutputStream;
import java.util.List;

import nodomain.freeyourgadget.gadgetbridge.devices.huawei.HuaweiBand7TestMapRenderer;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.HuaweiBand7TestMapRenderer.RenderedMap;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.HuaweiPhotoFaceCodec;
import nodomain.freeyourgadget.gadgetbridge.model.NavigationInfoSpec;

/**
 * Renders live OpenStreetMap highway vectors in a heading-up AMOLED `#000000` canvas (`194 x 368`)
 * optimized for Huawei Band 7 RGB565 RLE compression (`45 23 65 F5`).
 */
public final class HuaweiBand7OsmMapRenderer {
    public static final double DEFAULT_RADIUS_METERS = 350.0;
    public static final double TURN_RADIUS_METERS = 200.0;
    public static final double CLOSE_TURN_RADIUS_METERS = 150.0;

    private static final double METERS_PER_DEG_LAT = 111_320.0;

    private HuaweiBand7OsmMapRenderer() {}

    public static final class ProjectedPoint {
        public final float x;
        public final float y;

        public ProjectedPoint(float x, float y) {
            this.x = x;
            this.y = y;
        }
    }

    public static double chooseRadiusMeters(@Nullable GoogleMapsNavigationParser.NavState navState) {
        if (navState != null && navState.active && !Double.isNaN(navState.distanceMeters)) {
            if (navState.distanceMeters <= 60.0) return CLOSE_TURN_RADIUS_METERS;
            if (navState.distanceMeters <= 150.0) return TURN_RADIUS_METERS;
        }
        return DEFAULT_RADIUS_METERS;
    }

    public static ProjectedPoint projectPoint(double lat,
                                              double lon,
                                              double centerLat,
                                              double centerLon,
                                              double bearingDeg,
                                              double radiusMeters,
                                              float mapCenterX,
                                              float mapCenterY,
                                              float mapHalfWidthPx) {
        double cosLat = Math.max(0.1, Math.cos(Math.toRadians(centerLat)));
        double eastMeters = (lon - centerLon) * (METERS_PER_DEG_LAT * cosLat);
        double northMeters = (lat - centerLat) * METERS_PER_DEG_LAT;

        double rad = Math.toRadians(bearingDeg);
        double cosB = Math.cos(rad);
        double sinB = Math.sin(rad);

        double rightMeters = eastMeters * cosB - northMeters * sinB;
        double forwardMeters = eastMeters * sinB + northMeters * cosB;

        double pxPerMeter = mapHalfWidthPx / Math.max(50.0, radiusMeters);
        float sx = (float) (mapCenterX + rightMeters * pxPerMeter);
        float sy = (float) (mapCenterY - forwardMeters * pxPerMeter);
        return new ProjectedPoint(sx, sy);
    }

    public static double haversineMeters(double lat1, double lon1, double lat2, double lon2) {
        double r = 6_371_000.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2.0) * Math.sin(dLat / 2.0)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2.0) * Math.sin(dLon / 2.0);
        return 2.0 * r * Math.atan2(Math.sqrt(a), Math.sqrt(1.0 - a));
    }

    public static double bearingDegrees(double lat1, double lon1, double lat2, double lon2) {
        double dLon = Math.toRadians(lon2 - lon1);
        double rLat1 = Math.toRadians(lat1);
        double rLat2 = Math.toRadians(lat2);
        double y = Math.sin(dLon) * Math.cos(rLat2);
        double x = Math.cos(rLat1) * Math.sin(rLat2) - Math.sin(rLat1) * Math.cos(rLat2) * Math.cos(dLon);
        double deg = Math.toDegrees(Math.atan2(y, x));
        return (deg + 360.0) % 360.0;
    }

    public static double bearingDeltaDeg(double a, double b) {
        double diff = Math.abs(a - b) % 360.0;
        return diff > 180.0 ? 360.0 - diff : diff;
    }

    public static RenderedMap renderFrame(int width,
                                          int height,
                                          HuaweiPhotoFaceCodec.Format format,
                                          double centerLat,
                                          double centerLon,
                                          double bearingDeg,
                                          @Nullable List<OsmOverpassClient.OsmPolyline> roads,
                                          @Nullable GoogleMapsNavigationParser.NavState navState,
                                          boolean hasValidGps) {
        int w = width > 0 ? width : HuaweiBand7TestMapRenderer.DEFAULT_WIDTH;
        int h = height > 0 ? height : HuaweiBand7TestMapRenderer.DEFAULT_HEIGHT;

        Bitmap bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);

        // Pure AMOLED black background maximizes horizontal RLE run lengths
        canvas.drawColor(Color.BLACK);

        float hudBottom = 54f;
        float safeTop = h * 0.70f; // bottom 30% reserved for Photo Watch Face digital clock
        float mapCenterX = w * 0.50f;
        float mapCenterY = h * 0.56f;
        double radiusMeters = chooseRadiusMeters(navState);

        // Clipped road map viewport
        canvas.save();
        canvas.clipRect(0f, hudBottom + 2f, w, safeTop - 2f);

        boolean drewRoads = false;
        if (hasValidGps && roads != null && !roads.isEmpty()) {
            drewRoads = drawRoadsPass(canvas, roads, OsmOverpassClient.RoadClass.LOCAL,
                    0xFF2D3945, 2.5f, w, h, centerLat, centerLon, bearingDeg, radiusMeters, mapCenterX, mapCenterY);
            drewRoads |= drawRoadsPass(canvas, roads, OsmOverpassClient.RoadClass.SECONDARY,
                    0xFF4B6278, 4.0f, w, h, centerLat, centerLon, bearingDeg, radiusMeters, mapCenterX, mapCenterY);
            drewRoads |= drawRoadsPass(canvas, roads, OsmOverpassClient.RoadClass.MAJOR,
                    0xFF7B94AA, 5.5f, w, h, centerLat, centerLon, bearingDeg, radiusMeters, mapCenterX, mapCenterY);
        }

        if (!drewRoads) {
            drawOfflineRadarFallback(canvas, w, hudBottom + 2f, safeTop - 2f, mapCenterX, mapCenterY, bearingDeg, hasValidGps);
        }

        drawManeuverVectorOverlay(canvas, mapCenterX, mapCenterY, navState);
        drawUserChevron(canvas, mapCenterX, mapCenterY);
        canvas.restore();

        drawTopHud(canvas, w, hudBottom, navState, drewRoads, hasValidGps);

        // Subtle divider above bottom clock safe zone
        Paint safeLine = new Paint();
        safeLine.setColor(0xFF1A232B);
        canvas.drawLine(12f, safeTop, w - 12f, safeTop, safeLine);

        int[] pixels = new int[w * h];
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h);

        ByteArrayOutputStream pngOut = new ByteArrayOutputStream();
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, pngOut);
        bitmap.recycle();
        byte[] pngBytes = pngOut.toByteArray();

        long t0 = System.nanoTime();
        byte[] binBytes = HuaweiPhotoFaceCodec.encodeBin(pixels, w, h, format);
        long encodeMs = (System.nanoTime() - t0) / 1_000_000L;

        return new RenderedMap(w, h, pixels, pngBytes, binBytes, encodeMs);
    }

    private static boolean drawRoadsPass(Canvas canvas,
                                         List<OsmOverpassClient.OsmPolyline> roads,
                                         OsmOverpassClient.RoadClass targetClass,
                                         int color,
                                         float strokeWidth,
                                         int w,
                                         int h,
                                         double centerLat,
                                         double centerLon,
                                         double bearingDeg,
                                         double radiusMeters,
                                         float mapCenterX,
                                         float mapCenterY) {
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(color);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setStrokeWidth(strokeWidth);

        float margin = 40f;
        boolean anyVisible = false;
        Path path = new Path();
        for (OsmOverpassClient.OsmPolyline road : roads) {
            if (road.roadClass != targetClass || road.lats.length < 2) continue;
            path.reset();
            boolean roadHasVisible = false;
            for (int i = 0; i < road.lats.length; i++) {
                ProjectedPoint pt = projectPoint(
                        road.lats[i], road.lons[i],
                        centerLat, centerLon, bearingDeg, radiusMeters,
                        mapCenterX, mapCenterY, w * 0.50f
                );
                if (pt.x >= -margin && pt.x <= w + margin && pt.y >= -margin && pt.y <= h + margin) {
                    roadHasVisible = true;
                }
                if (i == 0) path.moveTo(pt.x, pt.y);
                else path.lineTo(pt.x, pt.y);
            }
            if (roadHasVisible) {
                canvas.drawPath(path, paint);
                anyVisible = true;
            }
        }
        return anyVisible;
    }

    private static void drawOfflineRadarFallback(Canvas canvas,
                                                 int w,
                                                 float top,
                                                 float bottom,
                                                 float cx,
                                                 float cy,
                                                 double bearingDeg,
                                                 boolean hasValidGps) {
        Paint grid = new Paint(Paint.ANTI_ALIAS_FLAG);
        grid.setColor(0xFF1A2630);
        grid.setStyle(Paint.Style.STROKE);
        grid.setStrokeWidth(1.5f);

        canvas.drawCircle(cx, cy, 42f, grid);
        canvas.drawCircle(cx, cy, 82f, grid);
        canvas.drawLine(0f, cy, w, cy, grid);
        canvas.drawLine(cx, top, cx, bottom, grid);

        // North tick on outer ring
        double northRad = Math.toRadians(-bearingDeg);
        float nx = cx + (float) (Math.sin(northRad) * 82.0);
        float ny = cy - (float) (Math.cos(northRad) * 82.0);
        Paint northPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        northPaint.setColor(0xFFEF5350);
        northPaint.setTypeface(Typeface.DEFAULT_BOLD);
        northPaint.setTextSize(11f);
        canvas.drawText("U", Math.max(4f, Math.min(w - 12f, nx - 4f)), Math.max(top + 12f, Math.min(bottom - 4f, ny + 4f)), northPaint);

        if (!hasValidGps) {
            Paint infoPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            infoPaint.setColor(0xFF607D8B);
            infoPaint.setTextSize(11f);
            canvas.drawText("MENUNGGU GPS", cx - 42f, bottom - 10f, infoPaint);
        }
    }

    private static void drawManeuverVectorOverlay(Canvas canvas,
                                                  float cx,
                                                  float cy,
                                                  @Nullable GoogleMapsNavigationParser.NavState navState) {
        int action = (navState != null && navState.active) ? navState.action : NavigationInfoSpec.ACTION_CONTINUE;

        Paint outline = new Paint(Paint.ANTI_ALIAS_FLAG);
        outline.setColor(0xFF004D25);
        outline.setStyle(Paint.Style.STROKE);
        outline.setStrokeCap(Paint.Cap.ROUND);
        outline.setStrokeJoin(Paint.Join.ROUND);
        outline.setStrokeWidth(9f);

        Paint inner = new Paint(Paint.ANTI_ALIAS_FLAG);
        inner.setColor(0xFF00E676);
        inner.setStyle(Paint.Style.STROKE);
        inner.setStrokeCap(Paint.Cap.ROUND);
        inner.setStrokeJoin(Paint.Join.ROUND);
        inner.setStrokeWidth(5f);

        float turnY = cy - 68f;
        float tipX = cx;
        float tipY = turnY - 26f;

        Path p = new Path();
        p.moveTo(cx, cy - 12f);

        switch (action) {
            case NavigationInfoSpec.ACTION_TURN_RIGHT:
            case NavigationInfoSpec.ACTION_TURN_RIGHT_SHARPLY:
                p.lineTo(cx, turnY);
                tipX = cx + 48f;
                tipY = turnY;
                p.lineTo(tipX, tipY);
                break;
            case NavigationInfoSpec.ACTION_TURN_RIGHT_SLIGHTLY:
            case NavigationInfoSpec.ACTION_KEEP_RIGHT:
                p.lineTo(cx, turnY + 12f);
                tipX = cx + 30f;
                tipY = turnY - 28f;
                p.lineTo(tipX, tipY);
                break;
            case NavigationInfoSpec.ACTION_TURN_LEFT:
            case NavigationInfoSpec.ACTION_TURN_LEFT_SHARPLY:
                p.lineTo(cx, turnY);
                tipX = cx - 48f;
                tipY = turnY;
                p.lineTo(tipX, tipY);
                break;
            case NavigationInfoSpec.ACTION_TURN_LEFT_SLIGHTLY:
            case NavigationInfoSpec.ACTION_KEEP_LEFT:
                p.lineTo(cx, turnY + 12f);
                tipX = cx - 30f;
                tipY = turnY - 28f;
                p.lineTo(tipX, tipY);
                break;
            case NavigationInfoSpec.ACTION_UTURN_LEFT:
                p.lineTo(cx, turnY);
                p.lineTo(cx - 26f, turnY);
                tipX = cx - 26f;
                tipY = turnY + 34f;
                p.lineTo(tipX, tipY);
                break;
            case NavigationInfoSpec.ACTION_UTURN_RIGHT:
                p.lineTo(cx, turnY);
                p.lineTo(cx + 26f, turnY);
                tipX = cx + 26f;
                tipY = turnY + 34f;
                p.lineTo(tipX, tipY);
                break;
            default:
                p.lineTo(tipX, tipY);
                break;
        }

        canvas.drawPath(p, outline);
        canvas.drawPath(p, inner);

        // Draw crisp arrowhead aligned with final segment
        Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        fill.setColor(0xFF00E676);
        fill.setStyle(Paint.Style.FILL);
        canvas.drawCircle(tipX, tipY, 5.5f, fill);
    }

    private static void drawUserChevron(Canvas canvas, float cx, float cy) {
        Paint border = new Paint(Paint.ANTI_ALIAS_FLAG);
        border.setColor(Color.WHITE);
        border.setStyle(Paint.Style.FILL);

        Path outer = new Path();
        outer.moveTo(cx, cy - 13f);
        outer.lineTo(cx + 11f, cy + 10f);
        outer.lineTo(cx, cy + 4f);
        outer.lineTo(cx - 11f, cy + 10f);
        outer.close();
        canvas.drawPath(outer, border);

        Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        fill.setColor(0xFF2979FF);
        fill.setStyle(Paint.Style.FILL);

        Path in = new Path();
        in.moveTo(cx, cy - 9f);
        in.lineTo(cx + 8f, cy + 7f);
        in.lineTo(cx, cy + 2f);
        in.lineTo(cx - 8f, cy + 7f);
        in.close();
        canvas.drawPath(in, fill);
    }

    private static void drawTopHud(Canvas canvas,
                                   int w,
                                   float hudBottom,
                                   @Nullable GoogleMapsNavigationParser.NavState navState,
                                   boolean drewRoads,
                                   boolean hasValidGps) {
        boolean urgentTurn = navState != null && navState.active
                && !Double.isNaN(navState.distanceMeters) && navState.distanceMeters <= 80.0;

        Paint bg = new Paint();
        bg.setColor(0xFF0D1B2A);
        canvas.drawRect(4f, 4f, w - 4f, hudBottom, bg);

        Paint border = new Paint();
        border.setColor(urgentTurn ? 0xFFFF9100 : 0xFF00E676);
        border.setStyle(Paint.Style.STROKE);
        border.setStrokeWidth(2f);
        canvas.drawRect(4f, 4f, w - 4f, hudBottom, border);

        String headline;
        String subtitle;
        if (navState != null && navState.active) {
            headline = GoogleMapsNavigationParser.formatCompactHudHeadline(navState);
            if (!navState.roadName.isEmpty()) {
                subtitle = navState.roadName;
            } else if (!navState.eta.isEmpty()) {
                subtitle = "ETA " + navState.eta;
            } else {
                subtitle = drewRoads ? "OSM Live" : "Navigasi Aktif";
            }
        } else {
            headline = drewRoads ? "PETA OSM AKTIF" : "MODE KOMPAS";
            subtitle = hasValidGps
                    ? (drewRoads ? "Siap navigasi Google Maps" : "Menunggu data jalan...")
                    : "Aktifkan GPS untuk peta sekitar";
        }

        Paint titlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        titlePaint.setColor(Color.WHITE);
        titlePaint.setTypeface(Typeface.DEFAULT_BOLD);
        titlePaint.setTextSize(15f);
        canvas.drawText(ellipsize(headline, titlePaint, w - 22f), 11f, 25f, titlePaint);

        Paint subPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        subPaint.setColor(0xFF80CBC4);
        subPaint.setTextSize(11.5f);
        canvas.drawText(ellipsize(subtitle, subPaint, w - 22f), 11f, 44f, subPaint);
    }

    private static String ellipsize(String text, Paint paint, float maxWidth) {
        if (text == null || text.isEmpty()) return "";
        if (paint.measureText(text) <= maxWidth) return text;
        String trimmed = text;
        while (trimmed.length() > 3 && paint.measureText(trimmed + "...") > maxWidth) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed + "...";
    }
}
