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
package nodomain.freeyourgadget.gadgetbridge.devices.huawei;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;

import java.io.ByteArrayOutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Generates a high-contrast dark-mode synthetic navigation frame sized `194 x 368 px`
 * tailored for Huawei Band 7 AMOLED and optimized for RGB565 RLE (`45 23 65 F5`) compression.
 */
public final class HuaweiBand7TestMapRenderer {
    public static final int DEFAULT_WIDTH = 194;
    public static final int DEFAULT_HEIGHT = 368;

    public static final class RenderedMap {
        public final int width;
        public final int height;
        public final int[] argbPixels;
        public final byte[] pngBytes;
        public final byte[] binBytes;
        public final long encodeMs;

        public RenderedMap(int width, int height, int[] argbPixels, byte[] pngBytes, byte[] binBytes, long encodeMs) {
            this.width = width;
            this.height = height;
            this.argbPixels = argbPixels;
            this.pngBytes = pngBytes;
            this.binBytes = binBytes;
            this.encodeMs = encodeMs;
        }
    }

    private HuaweiBand7TestMapRenderer() {}

    public static RenderedMap renderTestFrame(int width, int height, HuaweiPhotoFaceCodec.Format format, int frameIndex) {
        int w = width > 0 ? width : DEFAULT_WIDTH;
        int h = height > 0 ? height : DEFAULT_HEIGHT;

        Bitmap bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);

        // Pure AMOLED black background maximizes horizontal RLE run lengths
        canvas.drawColor(Color.BLACK);

        Paint roadPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        roadPaint.setColor(0xFF28323B);
        roadPaint.setStyle(Paint.Style.STROKE);
        roadPaint.setStrokeWidth(Math.max(4f, w * 0.03f));

        // Orthogonal & diagonal road grid aligned to screen proportions
        float midX = w * 0.50f;
        float turnY = h * 0.34f;
        float posY = h * 0.56f;
        float safeTop = h * 0.70f;

        // Horizontal and vertical minor streets
        canvas.drawLine(0, h * 0.22f, w, h * 0.22f, roadPaint);
        canvas.drawLine(0, turnY, w, turnY, roadPaint);
        canvas.drawLine(0, h * 0.48f, w, h * 0.48f, roadPaint);
        canvas.drawLine(0, h * 0.62f, w, h * 0.62f, roadPaint);
        canvas.drawLine(w * 0.22f, h * 0.16f, w * 0.22f, safeTop - 8f, roadPaint);
        canvas.drawLine(midX, h * 0.16f, midX, safeTop - 8f, roadPaint);
        canvas.drawLine(w * 0.80f, h * 0.16f, w * 0.80f, safeTop - 8f, roadPaint);

        // Bright green active route polyline: straight up then right turn
        Paint routeOutline = new Paint(Paint.ANTI_ALIAS_FLAG);
        routeOutline.setColor(0xFF004D25);
        routeOutline.setStyle(Paint.Style.STROKE);
        routeOutline.setStrokeCap(Paint.Cap.ROUND);
        routeOutline.setStrokeJoin(Paint.Join.ROUND);
        routeOutline.setStrokeWidth(11f);

        Paint routePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        routePaint.setColor(0xFF00E676);
        routePaint.setStyle(Paint.Style.STROKE);
        routePaint.setStrokeCap(Paint.Cap.ROUND);
        routePaint.setStrokeJoin(Paint.Join.ROUND);
        routePaint.setStrokeWidth(7f);

        Path route = new Path();
        route.moveTo(midX, safeTop - 10f);
        route.lineTo(midX, turnY);
        route.lineTo(w - 14f, turnY);
        canvas.drawPath(route, routeOutline);
        canvas.drawPath(route, routePaint);

        // Route arrowhead at end of right turn
        Paint arrowFill = new Paint(Paint.ANTI_ALIAS_FLAG);
        arrowFill.setColor(0xFF00E676);
        arrowFill.setStyle(Paint.Style.FILL);
        Path arrowTip = new Path();
        arrowTip.moveTo(w - 6f, turnY);
        arrowTip.lineTo(w - 20f, turnY - 8f);
        arrowTip.lineTo(w - 20f, turnY + 8f);
        arrowTip.close();
        canvas.drawPath(arrowTip, arrowFill);

        // User position chevron (blue triangle with white ring)
        Paint chevronBorder = new Paint(Paint.ANTI_ALIAS_FLAG);
        chevronBorder.setColor(Color.WHITE);
        chevronBorder.setStyle(Paint.Style.FILL);
        Path chevronOuter = new Path();
        chevronOuter.moveTo(midX, posY - 13f);
        chevronOuter.lineTo(midX + 11f, posY + 10f);
        chevronOuter.lineTo(midX, posY + 4f);
        chevronOuter.lineTo(midX - 11f, posY + 10f);
        chevronOuter.close();
        canvas.drawPath(chevronOuter, chevronBorder);

        Paint chevronInner = new Paint(Paint.ANTI_ALIAS_FLAG);
        chevronInner.setColor(0xFF2979FF);
        chevronInner.setStyle(Paint.Style.FILL);
        Path chevronIn = new Path();
        chevronIn.moveTo(midX, posY - 9f);
        chevronIn.lineTo(midX + 8f, posY + 7f);
        chevronIn.lineTo(midX, posY + 2f);
        chevronIn.lineTo(midX - 8f, posY + 7f);
        chevronIn.close();
        canvas.drawPath(chevronIn, chevronInner);

        // Top HUD card for turn-by-turn cue (kept above road map)
        Paint hudBg = new Paint();
        hudBg.setColor(0xFF0D1B2A);
        canvas.drawRect(4f, 4f, w - 4f, 54f, hudBg);

        Paint hudBorder = new Paint();
        hudBorder.setColor(0xFF00E676);
        hudBorder.setStyle(Paint.Style.STROKE);
        hudBorder.setStrokeWidth(2f);
        canvas.drawRect(4f, 4f, w - 4f, 54f, hudBorder);

        Paint titlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        titlePaint.setColor(Color.WHITE);
        titlePaint.setTypeface(Typeface.DEFAULT_BOLD);
        titlePaint.setTextSize(17f);
        canvas.drawText("150 m  -> KANAN", 12f, 26f, titlePaint);

        Paint subPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        subPaint.setColor(0xFF80CBC4);
        subPaint.setTextSize(12f);
        String ts = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        canvas.drawText("Jl. Sudirman  #" + frameIndex + " " + ts, 12f, 45f, subPaint);

        // Safe zone divider for Band 7 bottom clock (positionIndex = 2)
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
}
