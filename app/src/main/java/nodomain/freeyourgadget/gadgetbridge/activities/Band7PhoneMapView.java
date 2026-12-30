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

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;

import androidx.annotation.Nullable;

import java.util.Collections;
import java.util.List;

import nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.Band7NavigationSession;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.OsmOverpassClient;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.maps.OsmRouteMatcher;

/**
 * Interactive phone-side vector map view for TomTom route preview and live navigation.
 */
public class Band7PhoneMapView extends View {
    private static final double METERS_PER_DEG_LAT = 111_320.0;

    private double centerLat = -6.2088;
    private double centerLon = 106.8456;
    private double userLat = 0.0;
    private double userLon = 0.0;
    private boolean hasUserLoc = false;
    private double destLat = 0.0;
    private double destLon = 0.0;
    private boolean hasDestLoc = false;
    private double radiusMeters = 1200.0;
    private boolean followUser = true;

    private List<OsmOverpassClient.OsmPolyline> osmRoads = Collections.emptyList();
    private List<OsmRouteMatcher.LatLonPoint> routePolyline = Collections.emptyList();
    private List<Band7NavigationSession.TrafficSegment> trafficSegments = Collections.emptyList();

    private final Paint bgPaint = new Paint();
    private final Paint gridPaint = new Paint();
    private final Paint roadLocalPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint roadSecPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint roadMajorPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint routeBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint routeFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint trafficOrangePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint trafficRedPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint userDotBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint userDotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint destPinPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint destCorePaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private ScaleGestureDetector scaleDetector;
    private float lastTouchX;
    private float lastTouchY;
    private boolean dragging = false;

    public Band7PhoneMapView(Context context) {
        super(context);
        init(context);
    }

    public Band7PhoneMapView(Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        init(context);
    }

    public Band7PhoneMapView(Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init(context);
    }

    private void init(Context context) {
        bgPaint.setColor(0xFF121820);
        gridPaint.setColor(0xFF1C2530);
        gridPaint.setStrokeWidth(1.5f);

        setupRoadPaint(roadLocalPaint, 0xFF283544, 3f);
        setupRoadPaint(roadSecPaint, 0xFF394B5E, 5f);
        setupRoadPaint(roadMajorPaint, 0xFF4F667D, 7.5f);

        setupRoadPaint(routeBorderPaint, 0xFF0D47A1, 16f);
        setupRoadPaint(routeFillPaint, 0xFF1A73E8, 10f);

        setupRoadPaint(trafficOrangePaint, 0xFFFF9100, 9f);
        setupRoadPaint(trafficRedPaint, 0xFFFF1744, 11f);

        userDotBgPaint.setColor(Color.WHITE);
        userDotBgPaint.setStyle(Paint.Style.FILL);
        userDotPaint.setColor(0xFF1A73E8);
        userDotPaint.setStyle(Paint.Style.FILL);

        destPinPaint.setColor(0xFFE53935);
        destPinPaint.setStyle(Paint.Style.FILL);
        destCorePaint.setColor(Color.WHITE);
        destCorePaint.setStyle(Paint.Style.FILL);

        scaleDetector = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector detector) {
                float factor = detector.getScaleFactor();
                if (factor > 0.1f) {
                    radiusMeters = Math.max(150.0, Math.min(25_000.0, radiusMeters / factor));
                    invalidate();
                }
                return true;
            }
        });
    }

    private static void setupRoadPaint(Paint p, int color, float width) {
        p.setColor(color);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeJoin(Paint.Join.ROUND);
        p.setStrokeWidth(width);
    }

    public void setUserLocation(double lat, double lon) {
        this.userLat = lat;
        this.userLon = lon;
        this.hasUserLoc = true;
        if (followUser) {
            this.centerLat = lat;
            this.centerLon = lon;
        }
        invalidate();
    }

    public void setDestination(double lat, double lon) {
        this.destLat = lat;
        this.destLon = lon;
        this.hasDestLoc = true;
        invalidate();
    }

    public void setOsmRoads(@Nullable List<OsmOverpassClient.OsmPolyline> roads) {
        this.osmRoads = roads != null ? roads : Collections.emptyList();
        invalidate();
    }

    public void setRouteAndTraffic(@Nullable List<OsmRouteMatcher.LatLonPoint> route,
                                   @Nullable List<Band7NavigationSession.TrafficSegment> traffic) {
        this.routePolyline = route != null ? route : Collections.emptyList();
        this.trafficSegments = traffic != null ? traffic : Collections.emptyList();
        invalidate();
    }

    public void fitOverview() {
        followUser = false;
        if (hasUserLoc && hasDestLoc) {
            centerLat = (userLat + destLat) / 2.0;
            centerLon = (userLon + destLon) / 2.0;
            double dist = distMeters(userLat, userLon, destLat, destLon);
            radiusMeters = Math.max(350.0, dist * 0.75);
        } else if (hasDestLoc) {
            centerLat = destLat;
            centerLon = destLon;
            radiusMeters = 800.0;
        }
        invalidate();
    }

    public void recenterOnUser() {
        followUser = true;
        if (hasUserLoc) {
            centerLat = userLat;
            centerLon = userLon;
        }
        radiusMeters = 450.0;
        invalidate();
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        scaleDetector.onTouchEvent(event);
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                lastTouchX = event.getX();
                lastTouchY = event.getY();
                dragging = true;
                return true;
            case MotionEvent.ACTION_MOVE:
                if (dragging && !scaleDetector.isInProgress() && getWidth() > 0) {
                    float dx = event.getX() - lastTouchX;
                    float dy = event.getY() - lastTouchY;
                    if (Math.hypot(dx, dy) > 2f) {
                        followUser = false;
                        double metersPerPx = (radiusMeters * 2.0) / Math.max(1, getWidth());
                        double cosLat = Math.max(0.1, Math.cos(Math.toRadians(centerLat)));
                        centerLon -= (dx * metersPerPx) / (METERS_PER_DEG_LAT * cosLat);
                        centerLat += (dy * metersPerPx) / METERS_PER_DEG_LAT;
                        lastTouchX = event.getX();
                        lastTouchY = event.getY();
                        invalidate();
                    }
                }
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                dragging = false;
                return true;
            default:
                return super.onTouchEvent(event);
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        canvas.drawRect(0, 0, w, h, bgPaint);

        float cx = w * 0.5f;
        float cy = h * 0.45f;
        double pxPerMeter = (w * 0.5) / Math.max(50.0, radiusMeters);
        double cosLat = Math.max(0.1, Math.cos(Math.toRadians(centerLat)));
        double metersPerDegLon = METERS_PER_DEG_LAT * cosLat;

        // Subtle background grid
        float step = Math.max(60f, w / 6f);
        for (float x = cx % step; x < w; x += step) {
            canvas.drawLine(x, 0, x, h, gridPaint);
        }
        for (float y = cy % step; y < h; y += step) {
            canvas.drawLine(0, y, w, y, gridPaint);
        }

        // OSM roads
        drawRoads(canvas, OsmOverpassClient.RoadClass.LOCAL, roadLocalPaint, cx, cy, pxPerMeter, metersPerDegLon);
        drawRoads(canvas, OsmOverpassClient.RoadClass.SECONDARY, roadSecPaint, cx, cy, pxPerMeter, metersPerDegLon);
        drawRoads(canvas, OsmOverpassClient.RoadClass.MAJOR, roadMajorPaint, cx, cy, pxPerMeter, metersPerDegLon);

        // Route polyline (Google Maps blue)
        if (routePolyline.size() >= 2) {
            Path p = new Path();
            for (int i = 0; i < routePolyline.size(); i++) {
                OsmRouteMatcher.LatLonPoint pt = routePolyline.get(i);
                float sx = (float) (cx + (pt.lon - centerLon) * metersPerDegLon * pxPerMeter);
                float sy = (float) (cy - (pt.lat - centerLat) * METERS_PER_DEG_LAT * pxPerMeter);
                if (i == 0) p.moveTo(sx, sy);
                else p.lineTo(sx, sy);
            }
            canvas.drawPath(p, routeBorderPaint);
            canvas.drawPath(p, routeFillPaint);
        }

        // Traffic congestion overlay (orange then red)
        drawTraffic(canvas, false, trafficOrangePaint, cx, cy, pxPerMeter, metersPerDegLon);
        drawTraffic(canvas, true, trafficRedPaint, cx, cy, pxPerMeter, metersPerDegLon);

        // Destination pin
        if (hasDestLoc) {
            float dx = (float) (cx + (destLon - centerLon) * metersPerDegLon * pxPerMeter);
            float dy = (float) (cy - (destLat - centerLat) * METERS_PER_DEG_LAT * pxPerMeter);
            canvas.drawCircle(dx, dy, 18f, destPinPaint);
            canvas.drawCircle(dx, dy, 7f, destCorePaint);
        }

        // User location dot
        if (hasUserLoc) {
            float ux = (float) (cx + (userLon - centerLon) * metersPerDegLon * pxPerMeter);
            float uy = (float) (cy - (userLat - centerLat) * METERS_PER_DEG_LAT * pxPerMeter);
            canvas.drawCircle(ux, uy, 18f, userDotBgPaint);
            canvas.drawCircle(ux, uy, 13f, userDotPaint);
        }
    }

    private void drawRoads(Canvas canvas,
                           OsmOverpassClient.RoadClass cls,
                           Paint paint,
                           float cx,
                           float cy,
                           double pxPerMeter,
                           double metersPerDegLon) {
        Path p = new Path();
        for (OsmOverpassClient.OsmPolyline road : osmRoads) {
            if (road.roadClass != cls || road.lats.length < 2) continue;
            p.reset();
            for (int i = 0; i < road.lats.length; i++) {
                float sx = (float) (cx + (road.lons[i] - centerLon) * metersPerDegLon * pxPerMeter);
                float sy = (float) (cy - (road.lats[i] - centerLat) * METERS_PER_DEG_LAT * pxPerMeter);
                if (i == 0) p.moveTo(sx, sy);
                else p.lineTo(sx, sy);
            }
            canvas.drawPath(p, paint);
        }
    }

    private void drawTraffic(Canvas canvas,
                             boolean redOnly,
                             Paint paint,
                             float cx,
                             float cy,
                             double pxPerMeter,
                             double metersPerDegLon) {
        Path p = new Path();
        for (Band7NavigationSession.TrafficSegment seg : trafficSegments) {
            boolean isRed = seg.speedRatio < 0.40f;
            if (isRed != redOnly || seg.lats.length < 2) continue;
            p.reset();
            for (int i = 0; i < seg.lats.length; i++) {
                float sx = (float) (cx + (seg.lons[i] - centerLon) * metersPerDegLon * pxPerMeter);
                float sy = (float) (cy - (seg.lats[i] - centerLat) * METERS_PER_DEG_LAT * pxPerMeter);
                if (i == 0) p.moveTo(sx, sy);
                else p.lineTo(sx, sy);
            }
            canvas.drawPath(p, paint);
        }
    }

    private static double distMeters(double lat1, double lon1, double lat2, double lon2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 2.0 * 6_371_000.0 * Math.atan2(Math.sqrt(a), Math.sqrt(1.0 - a));
    }
}
