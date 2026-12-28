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

import java.io.ByteArrayOutputStream;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import nodomain.freeyourgadget.gadgetbridge.devices.huawei.packets.PhotoFace;

/**
 * Encodes ARGB8888 pixel buffers into Huawei's `.bin` RLE photo format (`45 23`)
 * and constructs `27/09` Photo Save TLVs compatible with Band 7 / Watch Fit series.
 */
public final class HuaweiPhotoFaceCodec {
    public static final String NO_COLOUR = "#00000000";

    private static final int HEADER = 0x4523;
    private static final int MARKER_32 = 0x23456789; // 591751049
    private static final int MARKER_24 = 0x456789;   // 4548489

    public enum Format {
        ARGB32(0, 0x8888),
        RGB24(1, 0x8808),
        RGB565(2, 0x65F5);

        public final int option;
        public final int code;

        Format(int option, int code) {
            this.option = option;
            this.code = code;
        }

        public static Format fromOption(int option) {
            for (Format f : values()) {
                if (f.option == option) {
                    return f;
                }
            }
            return ARGB32;
        }
    }

    private HuaweiPhotoFaceCodec() {}

    /**
     * Encode an ARGB pixel buffer (`0xAARRGGBB`, row-major) into Huawei Photo `.bin` RLE bytes.
     */
    public static byte[] encodeBin(int[] argb, int width, int height, Format format) {
        if (argb == null || argb.length != width * height) {
            throw new IllegalArgumentException("Pixel count mismatch for " + width + "x" + height);
        }
        if (width < 1 || width > 0xFFFF || height < 1 || height > 0xFFFF) {
            throw new IllegalArgumentException("Dimensions out of bounds: " + width + "x" + height);
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream(argb.length / 2 + 16);
        out.write((HEADER >> 8) & 0xFF);
        out.write(HEADER & 0xFF);
        out.write((format.code >> 8) & 0xFF);
        out.write(format.code & 0xFF);
        writeLe16(out, width);
        writeLe16(out, height);

        switch (format) {
            case ARGB32:
                encode32(out, argb);
                break;
            case RGB24:
                encode24(out, argb);
                break;
            case RGB565:
                encode565(out, argb);
                break;
        }
        return out.toByteArray();
    }

    private static void writeLe16(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >> 8) & 0xFF);
    }

    private static void writeLe24(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >> 8) & 0xFF);
        out.write((v >> 16) & 0xFF);
    }

    private static void writeLe32(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >> 8) & 0xFF);
        out.write((v >> 16) & 0xFF);
        out.write((v >> 24) & 0xFF);
    }

    private static void encode32(ByteArrayOutputStream out, int[] px) {
        int run = 1;
        for (int i = 0; i < px.length; i++) {
            if (i == px.length - 1 || px[i] != px[i + 1]) {
                if (run >= 4) {
                    writeLe32(out, MARKER_32);
                    writeLe32(out, px[i]);
                    writeLe32(out, run);
                } else {
                    for (int r = 0; r < run; r++) {
                        writeLe32(out, px[i]);
                    }
                }
                run = 1;
            } else {
                run++;
            }
        }
    }

    private static void encode24(ByteArrayOutputStream out, int[] px) {
        int run = 1;
        for (int i = 0; i < px.length; i++) {
            if (i == px.length - 1 || px[i] != px[i + 1]) {
                if (run >= 4 || (px[i] & 0xFFFFFF) == MARKER_24) {
                    writeLe24(out, MARKER_24);
                    writeLe24(out, px[i]);
                    writeLe24(out, run);
                } else {
                    for (int r = 0; r < run; r++) {
                        writeLe24(out, px[i]);
                    }
                }
                run = 1;
            } else {
                run++;
            }
        }
    }

    public static int toRgb565(int argb) {
        return (((argb >> 19) & 31) << 11) | (((argb >> 10) & 63) << 5) | ((argb >> 3) & 31);
    }

    private static void emit565(ByteArrayOutputStream out, int[] px, int count, int at) {
        if (count == 1) {
            writeLe16(out, toRgb565(px[at]));
            writeLe16(out, (at < px.length - 1) ? toRgb565(px[at + 1]) : 0);
        } else if (count < 8) {
            int c = toRgb565(px[at]);
            for (int r = 0; r < count; r++) {
                writeLe16(out, c);
            }
        } else {
            int c = toRgb565(px[at]);
            writeLe32(out, MARKER_32);
            writeLe16(out, c);
            writeLe16(out, c);
            writeLe32(out, count / 2);
        }
    }

    private static void encode565(ByteArrayOutputStream out, int[] px) {
        int i = 0;
        int run = 1;
        while (i < px.length) {
            if (i == px.length - 1 || px[i] != px[i + 1]) {
                if (run == 1) {
                    emit565(out, px, run, i);
                    i++;
                } else if (run % 2 != 0) {
                    emit565(out, px, run - 1, i);
                    i--;
                } else {
                    emit565(out, px, run, i);
                }
                run = 1;
            } else {
                run++;
            }
            i++;
        }
    }

    private static int positiveOr(Integer val, int fallback) {
        return (val != null && val > 0) ? val : fallback;
    }

    /**
     * Build the `27/09` SaveRequest TLV preserving existing photo settings reported by `27/08`.
     */
    public static HuaweiTLV buildSaveTlv(
            PhotoFace.PhotoFaceInfo info,
            List<String> names,
            int defaultTimePosition,
            int defaultTimeStyle,
            int defaultPositionIndex,
            int defaultStyleIndex,
            int gaussSwitch
    ) {
        Map<String, PhotoFace.PhotoSlot> known = new HashMap<>();
        for (PhotoFace.PhotoSlot slot : info.photos) {
            known.put(slot.name, slot);
        }

        HuaweiTLV tlv = new HuaweiTLV().put(0x01, (byte) names.size());
        if (!names.isEmpty()) {
            HuaweiTLV list = new HuaweiTLV();
            for (int i = 0; i < names.size(); i++) {
                String name = names.get(i);
                PhotoFace.PhotoSlot slot = known.get(name);
                int timePosition = positiveOr(slot != null ? slot.portPosition : null, defaultTimePosition);
                int timeStyle = positiveOr(slot != null ? slot.timeStyle : null, defaultTimeStyle);
                String timeColour = (slot != null && slot.timeColour != null && !slot.timeColour.isEmpty())
                        ? slot.timeColour : NO_COLOUR;
                String bgColour = (slot != null && slot.backgroundColour != null && !slot.backgroundColour.isEmpty())
                        ? slot.backgroundColour : NO_COLOUR;
                int timeSize = (slot != null && slot.timeSize != null) ? slot.timeSize : 0;

                HuaweiTLV entry = new HuaweiTLV()
                        .put(0x04, (byte) i)
                        .put(0x05, name)
                        .put(0x0a, (byte) timePosition)
                        .put(0x0b, (byte) 0)
                        .put(0x0c, (byte) timeStyle)
                        .put(0x0d, timeColour)
                        .put(0x0e, bgColour)
                        .put(0x29, (byte) timeSize);

                if (gaussSwitch != -1) {
                    int smartTime = positiveOr(slot != null ? slot.smartTime : null, timeStyle);
                    int smartFont = positiveOr(slot != null ? slot.smartFont : null, 1);
                    int smartPos = positiveOr(slot != null ? slot.smartPosition : null, timePosition);
                    entry
                            .put(0x15, (byte) smartTime)
                            .put(0x16, (byte) smartFont)
                            .put(0x17, (byte) smartPos)
                            .put(0x1c, (byte) gaussSwitch);
                }
                list.put(0x83, entry);
            }
            tlv.put(0x82, list);
        }

        int topPos = positiveOr(info.positionIndex, defaultPositionIndex);
        int topStyle = positiveOr(info.styleIndex, defaultStyleIndex);
        int dataIdx = info.dataIndex != null ? info.dataIndex : 0;
        int wristSwitch = info.wristSwitch != null ? info.wristSwitch : 0;
        int styleApplyAll = info.styleApplyAll != null ? info.styleApplyAll : 0;

        tlv
                .put(0x06, (byte) topPos)
                .put(0x07, (byte) topStyle)
                .put(0x09, (byte) dataIdx)
                .put(0x0f, (byte) wristSwitch)
                .put(0x10, (byte) styleApplyAll);

        if (!info.dataSlots.isEmpty()) {
            HuaweiTLV slots = new HuaweiTLV();
            for (PhotoFace.DataSlot slot : info.dataSlots) {
                slots.put(0x92, new HuaweiTLV()
                        .put(0x13, (byte) slot.container)
                        .put(0x14, (byte) slot.option));
            }
            tlv.put(0x91, slots);
        }

        tlv.put(0x1c, (byte) gaussSwitch);

        HuaweiTLV options = new HuaweiTLV();
        if (!info.selectedOptions.isEmpty()) {
            for (int opt : info.selectedOptions) {
                options.put(0x9e, new HuaweiTLV().put(0x1f, (byte) opt));
            }
        } else {
            options.put(0x9e, new HuaweiTLV().put(0x1f, (byte) 0));
            options.put(0x9e, new HuaweiTLV().put(0x1f, (byte) 0));
        }
        tlv.put(0x9d, options);
        return tlv;
    }
}
