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
import java.util.ArrayList;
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
        return renderFrame(width, height, format, centerLat, centerLon, bearingDeg, roads, navState, hasValidGps, true);
    }

    public static RenderedMap renderFrame(int width,
                                          int height,
                                          HuaweiPhotoFaceCodec.Format format,
                                          double centerLat,
                                          double centerLon,
                                          double bearingDeg,
                                          @Nullable List<OsmOverpassClient.OsmPolyline> roads,
                                          @Nullable GoogleMapsNavigationParser.NavState navState,
                                          boolean hasValidGps,
                                          boolean bearingReliable) {
        return renderFrame(
                width, height, format, centerLat, centerLon, bearingDeg,
                roads, navState, hasValidGps, bearingReliable,
                null, null, 0
        );
    }

    public static RenderedMap renderFrame(int width,
                                          int height,
                                          HuaweiPhotoFaceCodec.Format format,
                                          double centerLat,
                                          double centerLon,
                                          double bearingDeg,
                                          @Nullable List<OsmOverpassClient.OsmPolyline> roads,
                                          @Nullable GoogleMapsNavigationParser.NavState navState,
                                          boolean hasValidGps,
                                          boolean bearingReliable,
                                          @Nullable List<OsmRouteMatcher.LatLonPoint> activeRoutePolyline,
                                          @Nullable List<Band7NavigationSession.TrafficSegment> trafficSegments,
                                          int trafficDelaySec) {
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

        OsmRouteMatcher.MatchedRoute matchedRoute;
        if (hasValidGps && navState != null && navState.active
                && activeRoutePolyline != null && activeRoutePolyline.size() >= 2) {
            matchedRoute = sliceRouteAhead(
                    centerLat, centerLon, bearingDeg,
                    radiusMeters, activeRoutePolyline,
                    navState.action == NavigationInfoSpec.ACTION_FINISH
            );
        } else if (hasValidGps && navState != null && navState.active) {
            matchedRoute = OsmRouteMatcher.matchNextManeuver(
                    centerLat, centerLon, bearingDeg, bearingReliable, radiusMeters, roads, navState);
        } else {
            matchedRoute = OsmRouteMatcher.MatchedRoute.unmatched(bearingDeg);
        }

        double effectiveBearing = (!bearingReliable && matchedRoute.turnMatched)
                ? matchedRoute.effectiveBearingDeg
                : bearingDeg;

        // Clipped road map viewport
        canvas.save();
        canvas.clipRect(0f, hudBottom + 2f, w, safeTop - 2f);

        boolean drewRoads = false;
        if (hasValidGps && roads != null && !roads.isEmpty()) {
            drewRoads = drawRoadsPass(canvas, roads, OsmOverpassClient.RoadClass.LOCAL,
                    0xFF2D3945, 2.5f, w, h, centerLat, centerLon, effectiveBearing, radiusMeters, mapCenterX, mapCenterY);
            drewRoads |= drawRoadsPass(canvas, roads, OsmOverpassClient.RoadClass.SECONDARY,
                    0xFF4B6278, 4.0f, w, h, centerLat, centerLon, effectiveBearing, radiusMeters, mapCenterX, mapCenterY);
            drewRoads |= drawRoadsPass(canvas, roads, OsmOverpassClient.RoadClass.MAJOR,
                    0xFF7B94AA, 5.5f, w, h, centerLat, centerLon, effectiveBearing, radiusMeters, mapCenterX, mapCenterY);
        }

        if (!drewRoads) {
            drawOfflineRadarFallback(canvas, w, hudBottom + 2f, safeTop - 2f, mapCenterX, mapCenterY, effectiveBearing, hasValidGps);
        }

        if (navState != null && navState.active) {
            if (hasValidGps && activeRoutePolyline != null && activeRoutePolyline.size() >= 2) {
                drawFullTomTomRouteOverlay(
                        canvas, w, hudBottom, safeTop,
                        mapCenterX, mapCenterY,
                        centerLat, centerLon, effectiveBearing, radiusMeters,
                        activeRoutePolyline
                );
            }
            if (matchedRoute.snappedToRoad && matchedRoute.pathPoints.size() >= 2) {
                drawMatchedRouteOverlay(
                        canvas, w, hudBottom, safeTop,
                        mapCenterX, mapCenterY,
                        centerLat, centerLon, effectiveBearing, radiusMeters,
                        matchedRoute
                );
            } else {
                drawManeuverVectorOverlay(canvas, mapCenterX, mapCenterY, navState);
            }
        }

        boolean hasHeavyTraffic = false;
        if (hasValidGps && trafficSegments != null && !trafficSegments.isEmpty()) {
            hasHeavyTraffic = drawTrafficOverlay(
                    canvas, trafficSegments, w, h,
                    centerLat, centerLon, effectiveBearing, radiusMeters,
                    mapCenterX, mapCenterY
            );
        }

        drawUserChevron(canvas, mapCenterX, mapCenterY);
        canvas.restore();

        drawTopHud(canvas, w, hudBottom, navState, drewRoads, hasValidGps, hasHeavyTraffic, trafficDelaySec);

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
        Paint paint = new Paint();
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

    private static void drawMatchedRouteOverlay(Canvas canvas,
                                                int w,
                                                float hudBottom,
                                                float safeTop,
                                                float mapCenterX,
                                                float mapCenterY,
                                                double centerLat,
                                                double centerLon,
                                                double bearingDeg,
                                                double radiusMeters,
                                                OsmRouteMatcher.MatchedRoute matchedRoute) {
        List<OsmRouteMatcher.LatLonPoint> rawPts = matchedRoute.pathPoints;
        if (rawPts.size() < 2) return;

        List<ProjectedPoint> projected = new ArrayList<>(rawPts.size());
        for (OsmRouteMatcher.LatLonPoint ll : rawPts) {
            projected.add(projectPoint(
                    ll.lat, ll.lon,
                    centerLat, centerLon, bearingDeg, radiusMeters,
                    mapCenterX, mapCenterY, w * 0.50f
            ));
        }

        List<ProjectedPoint> clipped = clipRoutePolyline(projected, w, hudBottom, safeTop);
        if (clipped.size() < 2) return;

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

        Path path = new Path();
        path.moveTo(clipped.get(0).x, clipped.get(0).y);
        for (int i = 1; i < clipped.size(); i++) {
            path.lineTo(clipped.get(i).x, clipped.get(i).y);
        }
        canvas.drawPath(path, outline);
        canvas.drawPath(path, inner);

        ProjectedPoint tip = clipped.get(clipped.size() - 1);
        if (matchedRoute.reachedDestination) {
            drawDestinationPin(canvas, tip.x, tip.y);
            return;
        }

        ProjectedPoint dirRef = clipped.get(clipped.size() - 2);
        for (int i = clipped.size() - 2; i >= 0; i--) {
            ProjectedPoint cand = clipped.get(i);
            if (Math.hypot(tip.x - cand.x, tip.y - cand.y) >= 3f) {
                dirRef = cand;
                break;
            }
        }
        float angleRad = (float) Math.atan2(tip.y - dirRef.y, tip.x - dirRef.x);
        if (Math.hypot(tip.x - dirRef.x, tip.y - dirRef.y) < 1f) {
            angleRad = (float) (-Math.PI / 2.0);
        }
        drawTriangleArrowhead(canvas, tip.x, tip.y, angleRad, 6.5f);
    }

    public static List<ProjectedPoint> clipRoutePolyline(List<ProjectedPoint> projected,
                                                         int w,
                                                         float hudBottom,
                                                         float safeTop) {
        List<ProjectedPoint> clipped = new ArrayList<>();
        if (projected == null || projected.size() < 2) return clipped;

        float minX = 14f;
        float minY = hudBottom + 12f;
        float maxX = w - 14f;
        float maxY = safeTop - 12f;

        ProjectedPoint p0 = projected.get(0);
        ProjectedPoint clampedStart = new ProjectedPoint(
                Math.max(minX, Math.min(maxX, p0.x)),
                Math.max(minY, Math.min(maxY, p0.y))
        );
        clipped.add(clampedStart);

        for (int i = 1; i < projected.size(); i++) {
            ProjectedPoint prev = clipped.get(clipped.size() - 1);
            ProjectedPoint curr = projected.get(i);
            boolean currInside = curr.x >= minX && curr.x <= maxX && curr.y >= minY && curr.y <= maxY;
            if (currInside) {
                clipped.add(curr);
            } else {
                ProjectedPoint exit = intersectExitPoint(prev.x, prev.y, curr.x, curr.y, minX, minY, maxX, maxY);
                if (exit != null) {
                    clipped.add(exit);
                }
                break;
            }
        }
        return clipped;
    }

    @Nullable
    private static ProjectedPoint intersectExitPoint(float ax, float ay, float bx, float by,
                                                     float minX, float minY, float maxX, float maxY) {
        float dx = bx - ax;
        float dy = by - ay;
        float bestT = 2.0f;

        if (Math.abs(dx) > 1e-4f) {
            float[] xs = {minX, maxX};
            for (float edgeX : xs) {
                float t = (edgeX - ax) / dx;
                if (t > 0f && t <= 1f && t < bestT) {
                    float iy = ay + t * dy;
                    if (iy >= minY - 0.5f && iy <= maxY + 0.5f) {
                        bestT = t;
                    }
                }
            }
        }
        if (Math.abs(dy) > 1e-4f) {
            float[] ys = {minY, maxY};
            for (float edgeY : ys) {
                float t = (edgeY - ay) / dy;
                if (t > 0f && t <= 1f && t < bestT) {
                    float ix = ax + t * dx;
                    if (ix >= minX - 0.5f && ix <= maxX + 0.5f) {
                        bestT = t;
                    }
                }
            }
        }
        if (bestT <= 1.0f) {
            float ex = Math.max(minX, Math.min(maxX, ax + bestT * dx));
            float ey = Math.max(minY, Math.min(maxY, ay + bestT * dy));
            return new ProjectedPoint(ex, ey);
        }
        return null;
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
        float prevX = cx;
        float prevY = cy - 12f;
        float tipX = cx;
        float tipY = turnY - 26f;

        Path p = new Path();
        p.moveTo(cx, cy - 12f);

        switch (action) {
            case NavigationInfoSpec.ACTION_TURN_RIGHT:
            case NavigationInfoSpec.ACTION_TURN_RIGHT_SHARPLY:
                p.lineTo(cx, turnY);
                prevX = cx;
                prevY = turnY;
                tipX = cx + 48f;
                tipY = turnY;
                p.lineTo(tipX, tipY);
                break;
            case NavigationInfoSpec.ACTION_TURN_RIGHT_SLIGHTLY:
            case NavigationInfoSpec.ACTION_KEEP_RIGHT:
                prevY = turnY + 12f;
                p.lineTo(cx, prevY);
                prevX = cx;
                tipX = cx + 30f;
                tipY = turnY - 28f;
                p.lineTo(tipX, tipY);
                break;
            case NavigationInfoSpec.ACTION_TURN_LEFT:
            case NavigationInfoSpec.ACTION_TURN_LEFT_SHARPLY:
                p.lineTo(cx, turnY);
                prevX = cx;
                prevY = turnY;
                tipX = cx - 48f;
                tipY = turnY;
                p.lineTo(tipX, tipY);
                break;
            case NavigationInfoSpec.ACTION_TURN_LEFT_SLIGHTLY:
            case NavigationInfoSpec.ACTION_KEEP_LEFT:
                prevY = turnY + 12f;
                p.lineTo(cx, prevY);
                prevX = cx;
                tipX = cx - 30f;
                tipY = turnY - 28f;
                p.lineTo(tipX, tipY);
                break;
            case NavigationInfoSpec.ACTION_UTURN_LEFT:
                p.lineTo(cx, turnY);
                prevX = cx - 26f;
                prevY = turnY;
                p.lineTo(prevX, prevY);
                tipX = cx - 26f;
                tipY = turnY + 34f;
                p.lineTo(tipX, tipY);
                break;
            case NavigationInfoSpec.ACTION_UTURN_RIGHT:
                p.lineTo(cx, turnY);
                prevX = cx + 26f;
                prevY = turnY;
                p.lineTo(prevX, prevY);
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

        if (action == NavigationInfoSpec.ACTION_FINISH) {
            drawDestinationPin(canvas, tipX, tipY);
        } else {
            float angleRad = (float) Math.atan2(tipY - prevY, tipX - prevX);
            drawTriangleArrowhead(canvas, tipX, tipY, angleRad, 6.5f);
        }
    }

    private static void drawTriangleArrowhead(Canvas canvas, float tipX, float tipY, float angleRad, float size) {
        drawTriangleArrowhead(canvas, tipX, tipY, angleRad, size, 0xFF004D25, 0xFF00E676);
    }

    private static void drawTriangleArrowhead(Canvas canvas,
                                              float tipX,
                                              float tipY,
                                              float angleRad,
                                              float size,
                                              int rimColor,
                                              int fillColor) {
        float cos = (float) Math.cos(angleRad);
        float sin = (float) Math.sin(angleRad);
        float px = -sin;
        float py = cos;

        Path arrow = new Path();
        arrow.moveTo(tipX + size * 1.1f * cos, tipY + size * 1.1f * sin);
        arrow.lineTo(tipX - size * 0.85f * cos + size * px, tipY - size * 0.85f * sin + size * py);
        arrow.lineTo(tipX - size * 0.85f * cos - size * px, tipY - size * 0.85f * sin - size * py);
        arrow.close();

        Paint rim = new Paint(Paint.ANTI_ALIAS_FLAG);
        rim.setColor(rimColor);
        rim.setStyle(Paint.Style.STROKE);
        rim.setStrokeWidth(1.5f);
        rim.setStrokeJoin(Paint.Join.MITER);
        canvas.drawPath(arrow, rim);

        Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        fill.setColor(fillColor);
        fill.setStyle(Paint.Style.FILL);
        canvas.drawPath(arrow, fill);
    }

    private static void drawFullTomTomRouteOverlay(Canvas canvas,
                                                   int w,
                                                   float hudBottom,
                                                   float safeTop,
                                                   float mapCenterX,
                                                   float mapCenterY,
                                                   double centerLat,
                                                   double centerLon,
                                                   double bearingDeg,
                                                   double radiusMeters,
                                                   List<OsmRouteMatcher.LatLonPoint> fullPolyline) {
        if (fullPolyline == null || fullPolyline.size() < 2) return;

        List<ProjectedPoint> projected = new ArrayList<>(fullPolyline.size());
        for (OsmRouteMatcher.LatLonPoint ll : fullPolyline) {
            projected.add(projectPoint(
                    ll.lat, ll.lon,
                    centerLat, centerLon, bearingDeg, radiusMeters,
                    mapCenterX, mapCenterY, w * 0.50f
            ));
        }

        Paint outline = new Paint(Paint.ANTI_ALIAS_FLAG);
        outline.setColor(0xFF0D2B4E);
        outline.setStyle(Paint.Style.STROKE);
        outline.setStrokeCap(Paint.Cap.ROUND);
        outline.setStrokeJoin(Paint.Join.ROUND);
        outline.setStrokeWidth(7.0f);

        Paint inner = new Paint(Paint.ANTI_ALIAS_FLAG);
        inner.setColor(0xFF29B6F6);
        inner.setStyle(Paint.Style.STROKE);
        inner.setStrokeCap(Paint.Cap.ROUND);
        inner.setStrokeJoin(Paint.Join.ROUND);
        inner.setStrokeWidth(4.0f);

        Path path = new Path();
        path.moveTo(projected.get(0).x, projected.get(0).y);
        for (int i = 1; i < projected.size(); i++) {
            path.lineTo(projected.get(i).x, projected.get(i).y);
        }
        canvas.drawPath(path, outline);
        canvas.drawPath(path, inner);

        ProjectedPoint endPt = projected.get(projected.size() - 1);
        if (endPt.x >= -10f && endPt.x <= w + 10f && endPt.y >= hudBottom - 10f && endPt.y <= safeTop + 10f) {
            ProjectedPoint dirRef = projected.get(projected.size() - 2);
            for (int i = projected.size() - 2; i >= 0; i--) {
                ProjectedPoint cand = projected.get(i);
                if (Math.hypot(endPt.x - cand.x, endPt.y - cand.y) >= 3f) {
                    dirRef = cand;
                    break;
                }
            }
            float angleRad = (float) Math.atan2(endPt.y - dirRef.y, endPt.x - dirRef.x);
            if (Math.hypot(endPt.x - dirRef.x, endPt.y - dirRef.y) < 1f) {
                angleRad = (float) (-Math.PI / 2.0);
            }
            drawTriangleArrowhead(canvas, endPt.x, endPt.y, angleRad, 6.0f, 0xFF0D2B4E, 0xFF29B6F6);
        }
    }

    private static void drawDestinationPin(Canvas canvas, float x, float y) {
        Paint outer = new Paint(Paint.ANTI_ALIAS_FLAG);
        outer.setColor(0xFF004D25);
        outer.setStyle(Paint.Style.FILL);
        canvas.drawCircle(x, y, 8.5f, outer);

        Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        ring.setColor(0xFF00E676);
        ring.setStyle(Paint.Style.FILL);
        canvas.drawCircle(x, y, 6.5f, ring);

        Paint core = new Paint(Paint.ANTI_ALIAS_FLAG);
        core.setColor(Color.WHITE);
        core.setStyle(Paint.Style.FILL);
        canvas.drawCircle(x, y, 3.0f, core);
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

    public static OsmRouteMatcher.MatchedRoute sliceRouteAhead(double centerLat,
                                                      double centerLon,
                                                      double bearingDeg,
                                                      double radiusMeters,
                                                      List<OsmRouteMatcher.LatLonPoint> polyline,
                                                      boolean isFinish) {
        int nearestIdx = 0;
        double bestDist = Double.MAX_VALUE;
        for (int i = 0; i < polyline.size(); i++) {
            OsmRouteMatcher.LatLonPoint p = polyline.get(i);
            double d = haversineMeters(centerLat, centerLon, p.lat, p.lon);
            if (d < bestDist) {
                bestDist = d;
                nearestIdx = i;
            }
        }
        List<OsmRouteMatcher.LatLonPoint> ahead = new ArrayList<>();
        ahead.add(new OsmRouteMatcher.LatLonPoint(centerLat, centerLon));
        double accum = 0.0;
        double maxSpan = Math.max(radiusMeters * 1.8, 550.0);
        OsmRouteMatcher.LatLonPoint prev = ahead.get(0);
        for (int i = nearestIdx; i < polyline.size(); i++) {
            OsmRouteMatcher.LatLonPoint p = polyline.get(i);
            double seg = haversineMeters(prev.lat, prev.lon, p.lat, p.lon);
            if (seg >= 1.5 || i == polyline.size() - 1) {
                if (seg >= 0.5 || ahead.size() == 1) {
                    ahead.add(p);
                    accum += seg;
                    prev = p;
                }
                if (accum >= maxSpan) break;
            }
        }
        if (ahead.size() < 2 && nearestIdx + 1 < polyline.size()) {
            ahead.add(polyline.get(nearestIdx + 1));
        }

        double routeBearing = bearingDeg;
        if (ahead.size() >= 2) {
            OsmRouteMatcher.LatLonPoint origin = ahead.get(0);
            OsmRouteMatcher.LatLonPoint target = ahead.get(1);
            double distFromOrigin = 0.0;
            for (int i = 1; i < ahead.size(); i++) {
                distFromOrigin += haversineMeters(ahead.get(i - 1).lat, ahead.get(i - 1).lon,
                        ahead.get(i).lat, ahead.get(i).lon);
                target = ahead.get(i);
                if (distFromOrigin >= 20.0) {
                    break;
                }
            }
            if (haversineMeters(origin.lat, origin.lon, target.lat, target.lon) >= 0.5) {
                routeBearing = computeBearingDeg(origin.lat, origin.lon, target.lat, target.lon);
            }
        }

        boolean reachedEnd = isFinish && (polyline.size() - 1 - nearestIdx) <= 6;
        return new OsmRouteMatcher.MatchedRoute(
                ahead.size() >= 2,
                true,
                reachedEnd,
                centerLat,
                centerLon,
                routeBearing,
                ahead
        );
    }

    private static double computeBearingDeg(double lat1, double lon1, double lat2, double lon2) {
        double phi1 = Math.toRadians(lat1);
        double phi2 = Math.toRadians(lat2);
        double dLambda = Math.toRadians(lon2 - lon1);
        double y = Math.sin(dLambda) * Math.cos(phi2);
        double x = Math.cos(phi1) * Math.sin(phi2)
                - Math.sin(phi1) * Math.cos(phi2) * Math.cos(dLambda);
        double deg = Math.toDegrees(Math.atan2(y, x));
        return (deg + 360.0) % 360.0;
    }

    private static boolean drawTrafficOverlay(Canvas canvas,
                                              List<Band7NavigationSession.TrafficSegment> segments,
                                              int w,
                                              int h,
                                              double centerLat,
                                              double centerLon,
                                              double bearingDeg,
                                              double radiusMeters,
                                              float mapCenterX,
                                              float mapCenterY) {
        Paint orangePaint = new Paint();
        orangePaint.setColor(0xFFFF9100);
        orangePaint.setStyle(Paint.Style.STROKE);
        orangePaint.setStrokeCap(Paint.Cap.ROUND);
        orangePaint.setStrokeJoin(Paint.Join.ROUND);
        orangePaint.setStrokeWidth(4.5f);

        Paint redPaint = new Paint();
        redPaint.setColor(0xFFFF1744);
        redPaint.setStyle(Paint.Style.STROKE);
        redPaint.setStrokeCap(Paint.Cap.ROUND);
        redPaint.setStrokeJoin(Paint.Join.ROUND);
        redPaint.setStrokeWidth(5.5f);

        float margin = 40f;
        boolean heavyVisible = false;
        Path path = new Path();

        // Draw moderate/orange first, then heavy/red on top
        for (int pass = 0; pass < 2; pass++) {
            boolean redPass = (pass == 1);
            Paint paint = redPass ? redPaint : orangePaint;
            for (Band7NavigationSession.TrafficSegment seg : segments) {
                if (seg.lats == null || seg.lons == null || seg.lats.length < 2) continue;
                boolean isRed = seg.speedRatio < 0.40f;
                if (isRed != redPass) continue;

                path.reset();
                boolean visible = false;
                for (int i = 0; i < seg.lats.length; i++) {
                    ProjectedPoint pt = projectPoint(
                            seg.lats[i], seg.lons[i],
                            centerLat, centerLon, bearingDeg, radiusMeters,
                            mapCenterX, mapCenterY, w * 0.50f
                    );
                    if (pt.x >= -margin && pt.x <= w + margin && pt.y >= -margin && pt.y <= h + margin) {
                        visible = true;
                    }
                    if (i == 0) path.moveTo(pt.x, pt.y);
                    else path.lineTo(pt.x, pt.y);
                }
                if (visible) {
                    canvas.drawPath(path, paint);
                    if (redPass) heavyVisible = true;
                }
            }
        }
        return heavyVisible;
    }

    private static void drawTopHud(Canvas canvas,
                                   int w,
                                   float hudBottom,
                                   @Nullable GoogleMapsNavigationParser.NavState navState,
                                   boolean drewRoads,
                                   boolean hasValidGps,
                                   boolean hasHeavyTraffic,
                                   int trafficDelaySec) {
        boolean urgentTurn = navState != null && navState.active
                && !Double.isNaN(navState.distanceMeters) && navState.distanceMeters <= 80.0;
        boolean showTurnGlyph = navState != null && navState.active
                && navState.action > 0
                && navState.action != NavigationInfoSpec.ACTION_CONTINUE;

        Paint bg = new Paint();
        bg.setColor(0xFF0D1B2A);
        canvas.drawRect(4f, 4f, w - 4f, hudBottom, bg);

        Paint border = new Paint();
        if (hasHeavyTraffic || trafficDelaySec >= 120) {
            border.setColor(0xFFFF1744);
        } else if (urgentTurn) {
            border.setColor(0xFFFF9100);
        } else {
            border.setColor(0xFF00E676);
        }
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
            if (trafficDelaySec >= 60) {
                int mins = Math.max(1, Math.round(trafficDelaySec / 60f));
                subtitle = "[MACET +" + mins + "m] " + subtitle;
            } else if (hasHeavyTraffic) {
                subtitle = "[MACET] " + subtitle;
            }
        } else {
            headline = drewRoads ? "PETA OSM AKTIF" : "MODE KOMPAS";
            subtitle = hasValidGps
                    ? (drewRoads ? "Siap navigasi Google Maps" : "Menunggu data jalan...")
                    : "Aktifkan GPS untuk peta sekitar";
        }

        float textMaxWidth = showTurnGlyph ? (w - 50f) : (w - 22f);

        Paint titlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        titlePaint.setColor(Color.WHITE);
        titlePaint.setTypeface(Typeface.DEFAULT_BOLD);
        titlePaint.setTextSize(15f);
        canvas.drawText(ellipsize(headline, titlePaint, textMaxWidth), 11f, 25f, titlePaint);

        Paint subPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        subPaint.setColor((hasHeavyTraffic || trafficDelaySec >= 60) ? 0xFFFF8A80 : 0xFF80CBC4);
        subPaint.setTextSize(11.5f);
        canvas.drawText(ellipsize(subtitle, subPaint, textMaxWidth), 11f, 44f, subPaint);

        if (showTurnGlyph) {
            drawHudTurnGlyph(canvas, w - 21f, 29f, navState.action, urgentTurn ? 0xFFFF9100 : 0xFF00E676);
        }
    }

    private static void drawHudTurnGlyph(Canvas canvas, float gx, float gy, int action, int accentColor) {
        if (action == NavigationInfoSpec.ACTION_FINISH) {
            Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
            ring.setColor(accentColor);
            ring.setStyle(Paint.Style.STROKE);
            ring.setStrokeWidth(2.4f);
            canvas.drawCircle(gx, gy, 7f, ring);

            Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
            dot.setColor(Color.WHITE);
            dot.setStyle(Paint.Style.FILL);
            canvas.drawCircle(gx, gy, 2.8f, dot);
            return;
        }

        Paint stem = new Paint(Paint.ANTI_ALIAS_FLAG);
        stem.setColor(accentColor);
        stem.setStyle(Paint.Style.STROKE);
        stem.setStrokeWidth(2.6f);
        stem.setStrokeCap(Paint.Cap.ROUND);
        stem.setStrokeJoin(Paint.Join.ROUND);

        float tipX = gx;
        float tipY = gy - 9f;
        float prevX = gx;
        float prevY = gy + 9f;

        Path p = new Path();
        switch (action) {
            case NavigationInfoSpec.ACTION_TURN_LEFT:
            case NavigationInfoSpec.ACTION_TURN_LEFT_SHARPLY:
            case NavigationInfoSpec.ACTION_ROUNDABOUT_LEFT:
                p.moveTo(gx + 3f, gy + 9f);
                p.lineTo(gx + 3f, gy - 2f);
                prevX = gx + 3f;
                prevY = gy - 2f;
                tipX = gx - 8f;
                tipY = gy - 2f;
                p.lineTo(tipX, tipY);
                break;
            case NavigationInfoSpec.ACTION_TURN_LEFT_SLIGHTLY:
            case NavigationInfoSpec.ACTION_KEEP_LEFT:
                p.moveTo(gx + 4f, gy + 9f);
                p.lineTo(gx + 4f, gy + 1f);
                prevX = gx + 4f;
                prevY = gy + 1f;
                tipX = gx - 6f;
                tipY = gy - 8f;
                p.lineTo(tipX, tipY);
                break;
            case NavigationInfoSpec.ACTION_TURN_RIGHT:
            case NavigationInfoSpec.ACTION_TURN_RIGHT_SHARPLY:
            case NavigationInfoSpec.ACTION_ROUNDABOUT_RIGHT:
                p.moveTo(gx - 3f, gy + 9f);
                p.lineTo(gx - 3f, gy - 2f);
                prevX = gx - 3f;
                prevY = gy - 2f;
                tipX = gx + 8f;
                tipY = gy - 2f;
                p.lineTo(tipX, tipY);
                break;
            case NavigationInfoSpec.ACTION_TURN_RIGHT_SLIGHTLY:
            case NavigationInfoSpec.ACTION_KEEP_RIGHT:
                p.moveTo(gx - 4f, gy + 9f);
                p.lineTo(gx - 4f, gy + 1f);
                prevX = gx - 4f;
                prevY = gy + 1f;
                tipX = gx + 6f;
                tipY = gy - 8f;
                p.lineTo(tipX, tipY);
                break;
            case NavigationInfoSpec.ACTION_UTURN_LEFT:
                p.moveTo(gx + 5f, gy + 9f);
                p.lineTo(gx + 5f, gy - 5f);
                p.lineTo(gx - 5f, gy - 5f);
                prevX = gx - 5f;
                prevY = gy - 5f;
                tipX = gx - 5f;
                tipY = gy + 5f;
                p.lineTo(tipX, tipY);
                break;
            case NavigationInfoSpec.ACTION_UTURN_RIGHT:
                p.moveTo(gx - 5f, gy + 9f);
                p.lineTo(gx - 5f, gy - 5f);
                p.lineTo(gx + 5f, gy - 5f);
                prevX = gx + 5f;
                prevY = gy - 5f;
                tipX = gx + 5f;
                tipY = gy + 5f;
                p.lineTo(tipX, tipY);
                break;
            default:
                p.moveTo(gx, gy + 9f);
                p.lineTo(tipX, tipY);
                break;
        }
        canvas.drawPath(p, stem);

        float ang = (float) Math.atan2(tipY - prevY, tipX - prevX);
        float cos = (float) Math.cos(ang);
        float sin = (float) Math.sin(ang);
        float px = -sin;
        float py = cos;
        float hs = 4.2f;

        Path head = new Path();
        head.moveTo(tipX + hs * 0.9f * cos, tipY + hs * 0.9f * sin);
        head.lineTo(tipX - hs * 0.8f * cos + hs * 0.85f * px, tipY - hs * 0.8f * sin + hs * 0.85f * py);
        head.lineTo(tipX - hs * 0.8f * cos - hs * 0.85f * px, tipY - hs * 0.8f * sin - hs * 0.85f * py);
        head.close();

        Paint headFill = new Paint(Paint.ANTI_ALIAS_FLAG);
        headFill.setColor(accentColor);
        headFill.setStyle(Paint.Style.FILL);
        canvas.drawPath(head, headFill);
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
