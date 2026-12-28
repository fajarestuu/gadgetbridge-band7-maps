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
package nodomain.freeyourgadget.gadgetbridge.devices.huawei.packets;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

import nodomain.freeyourgadget.gadgetbridge.devices.huawei.HuaweiPacket;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.HuaweiTLV;

/**
 * Huawei Photo / Album Watch Face protocol packets:
 * - 0x27/0x08 (read settings & photo list)
 * - 0x27/0x09 (write photo list & layout options)
 * - 0x28/0x01 (watch-initiated request for a missing background image file + ack)
 * - 0x28/0x08 (watch-initiated file upload error report)
 */
public class PhotoFace {
    public static final byte watchfaceId = Watchface.id; // 0x27
    public static final byte fileUploadId = FileUpload.id; // 0x28

    public static final int STATUS_OK = 100000; // 0x000186A0
    public static final int STATUS_FILE_MISSING = 140006;
    public static final byte FILE_TYPE_BACKGROUND = FileUpload.Filetype.backgroundImage; // 3
    public static final byte REPORT_PHOTOS_RECEIVED = 4;

    public static class PhotoSlot {
        public final int index;
        public final String name;
        public final Integer portPosition;
        public final Integer portraitMode;
        public final Integer timeStyle;
        public final String timeColour;
        public final String backgroundColour;
        public final Integer timeSize;
        public final Integer smartTime;
        public final Integer smartFont;
        public final Integer smartPosition;

        public PhotoSlot(
                int index,
                String name,
                Integer portPosition,
                Integer portraitMode,
                Integer timeStyle,
                String timeColour,
                String backgroundColour,
                Integer timeSize,
                Integer smartTime,
                Integer smartFont,
                Integer smartPosition
        ) {
            this.index = index;
            this.name = name;
            this.portPosition = portPosition;
            this.portraitMode = portraitMode;
            this.timeStyle = timeStyle;
            this.timeColour = timeColour;
            this.backgroundColour = backgroundColour;
            this.timeSize = timeSize;
            this.smartTime = smartTime;
            this.smartFont = smartFont;
            this.smartPosition = smartPosition;
        }
    }

    public static class DataSlot {
        public final int container;
        public final int option;

        public DataSlot(int container, int option) {
            this.container = container;
            this.option = option;
        }
    }

    public static class PhotoFaceInfo {
        public final int maxPhotos;
        public final boolean intellectColour;
        public final int backgroundType;
        public final Integer positionIndex;
        public final Integer styleIndex;
        public final Integer dataIndex;
        public final int imageOption;
        public final Integer portraitMode;
        public final List<PhotoSlot> photos;
        public final Integer wristSwitch;
        public final Integer styleApplyAll;
        public final List<DataSlot> dataSlots;
        public final List<Integer> selectedOptions;
        public final Integer carouselMode;

        public PhotoFaceInfo(
                int maxPhotos,
                boolean intellectColour,
                int backgroundType,
                Integer positionIndex,
                Integer styleIndex,
                Integer dataIndex,
                int imageOption,
                Integer portraitMode,
                List<PhotoSlot> photos,
                Integer wristSwitch,
                Integer styleApplyAll,
                List<DataSlot> dataSlots,
                List<Integer> selectedOptions,
                Integer carouselMode
        ) {
            this.maxPhotos = maxPhotos;
            this.intellectColour = intellectColour;
            this.backgroundType = backgroundType;
            this.positionIndex = positionIndex;
            this.styleIndex = styleIndex;
            this.dataIndex = dataIndex;
            this.imageOption = imageOption;
            this.portraitMode = portraitMode;
            this.photos = photos;
            this.wristSwitch = wristSwitch;
            this.styleApplyAll = styleApplyAll;
            this.dataSlots = dataSlots;
            this.selectedOptions = selectedOptions;
            this.carouselMode = carouselMode;
        }
    }

    private static Integer optInt(HuaweiTLV tlv, int tag) throws HuaweiPacket.MissingTagException {
        return tlv.contains(tag) ? tlv.getAsInteger(tag) : null;
    }

    private static int optInt(HuaweiTLV tlv, int tag, int fallback) {
        if (!tlv.contains(tag)) return fallback;
        try {
            return tlv.getAsInteger(tag);
        } catch (HuaweiPacket.MissingTagException e) {
            return fallback;
        }
    }

    private static String optStr(HuaweiTLV tlv, int tag) {
        if (!tlv.contains(tag)) return null;
        try {
            return tlv.getString(tag);
        } catch (HuaweiPacket.MissingTagException e) {
            return null;
        }
    }

    /** 0x27/0x08: query photo watch face parameters and installed photo slots. */
    public static class InfoRequest extends HuaweiPacket {
        public static final byte id = 0x08;

        public InfoRequest(ParamsProvider paramsProvider, boolean askPosition, boolean askStyle, boolean askData) {
            super(paramsProvider);
            this.serviceId = watchfaceId;
            this.commandId = id;
            this.tlv = new HuaweiTLV()
                    .put(0x01)
                    .put(0x02)
                    .put(0x03)
                    .put(0x04)
                    .put(0x0c)
                    .put(0x0d);
            if (askPosition) this.tlv.put(0x08);
            if (askStyle) this.tlv.put(0x09);
            if (askData) this.tlv.put(0x0a);
            this.complete = true;
        }
    }

    public static class InfoResponse extends HuaweiPacket {
        public static final byte id = 0x08;
        public PhotoFaceInfo info;

        public InfoResponse(ParamsProvider paramsProvider) {
            super(paramsProvider);
            this.serviceId = watchfaceId;
            this.commandId = id;
        }

        @Override
        public void parseTlv() throws ParseException {
            this.info = parseInfoTlv(this.tlv);
        }

        public static PhotoFaceInfo parseInfoTlv(HuaweiTLV tlv) throws ParseException {
            List<PhotoSlot> photos = new ArrayList<>();
            for (HuaweiTLV container : tlv.getObjects(0x84)) {
                for (HuaweiTLV entry : container.getObjects(0x85)) {
                    String name = optStr(entry, 0x07);
                    if (name == null || name.isEmpty()) continue;
                    photos.add(new PhotoSlot(
                            optInt(entry, 0x06, photos.size()),
                            name,
                            optInt(entry, 0x0c),
                            optInt(entry, 0x0d),
                            optInt(entry, 0x0e),
                            optStr(entry, 0x0f),
                            optStr(entry, 0x10),
                            optInt(entry, 0x29),
                            optInt(entry, 0x18),
                            optInt(entry, 0x19),
                            optInt(entry, 0x1a)
                    ));
                }
            }
            if (photos.isEmpty()) {
                for (HuaweiTLV container : tlv.getObjects(0x82)) {
                    for (HuaweiTLV entry : container.getObjects(0x83)) {
                        String name = optStr(entry, 0x05);
                        if (name == null || name.isEmpty()) name = optStr(entry, 0x07);
                        if (name == null || name.isEmpty()) continue;
                        photos.add(new PhotoSlot(
                                optInt(entry, 0x04, optInt(entry, 0x06, photos.size())),
                                name,
                                optInt(entry, 0x0a),
                                optInt(entry, 0x0b),
                                optInt(entry, 0x0c),
                                optStr(entry, 0x0d),
                                optStr(entry, 0x0e),
                                optInt(entry, 0x29),
                                optInt(entry, 0x15),
                                optInt(entry, 0x16),
                                optInt(entry, 0x17)
                        ));
                    }
                }
            }
            Collections.sort(photos, Comparator.comparingInt(o -> o.index));

            List<DataSlot> dataSlots = new ArrayList<>();
            for (HuaweiTLV outer : tlv.getObjects(0x93)) {
                for (HuaweiTLV slot : outer.getObjects(0x94)) {
                    Integer container = optInt(slot, 0x15);
                    Integer option = optInt(slot, 0x16);
                    if (container != null && option != null) {
                        dataSlots.add(new DataSlot(container, option));
                    }
                }
            }

            List<Integer> selected = new ArrayList<>();
            for (HuaweiTLV outer : tlv.getObjects(0x9f)) {
                for (HuaweiTLV opt : outer.getObjects(0xa0)) {
                    Integer val = optInt(opt, 0x21);
                    if (val != null) selected.add(val);
                }
            }
            if (selected.size() != 2) {
                selected = Collections.emptyList();
            }

            return new PhotoFaceInfo(
                    optInt(tlv, 0x01, 0),
                    optInt(tlv, 0x02, 0) == 1,
                    optInt(tlv, 0x03, 0),
                    optInt(tlv, 0x08),
                    optInt(tlv, 0x09),
                    optInt(tlv, 0x0a),
                    optInt(tlv, 0x0b, 0),
                    optInt(tlv, 0x0d),
                    photos,
                    optInt(tlv, 0x11),
                    optInt(tlv, 0x12),
                    dataSlots,
                    selected,
                    optInt(tlv, 0x17)
            );
        }
    }

    /** 0x27/0x09: save the complete photo list and layout settings to the watch. */
    public static class SaveRequest extends HuaweiPacket {
        public static final byte id = 0x09;

        public SaveRequest(ParamsProvider paramsProvider, HuaweiTLV tlv) {
            super(paramsProvider);
            this.serviceId = watchfaceId;
            this.commandId = id;
            this.tlv = tlv;
            this.complete = true;
        }
    }

    public static class SaveResponse extends HuaweiPacket {
        public static final byte id = 0x09;
        public int resultCode = -1;
        public int transferNum = 0;

        public SaveResponse(ParamsProvider paramsProvider) {
            super(paramsProvider);
            this.serviceId = watchfaceId;
            this.commandId = id;
        }

        @Override
        public void parseTlv() throws ParseException {
            this.resultCode = optInt(this.tlv, 0x7f, -1);
            this.transferNum = optInt(this.tlv, 0x08, 0);
        }
    }

    /** 0x28/0x01 watch -> phone: watch requests one missing background image by filename. */
    public static class FileRequestIncoming extends HuaweiPacket {
        public static final byte id = 0x01;
        public String fileName = "";
        public int fileType = FILE_TYPE_BACKGROUND;
        public int resourceType = -1;

        public FileRequestIncoming(ParamsProvider paramsProvider) {
            super(paramsProvider);
            this.serviceId = fileUploadId;
            this.commandId = id;
        }

        @Override
        public void parseTlv() throws ParseException {
            if (this.tlv.contains(0x01)) {
                this.fileName = this.tlv.getString(0x01);
            }
            this.fileType = optInt(this.tlv, 0x02, FILE_TYPE_BACKGROUND);
            this.resourceType = optInt(this.tlv, 0x05, -1);
        }
    }

    /** 0x28/0x01 phone -> watch: acknowledges whether the requested photo file can be sent. */
    public static class FileRequestAnswer extends HuaweiPacket {
        public static final byte id = 0x01;

        public FileRequestAnswer(ParamsProvider paramsProvider, String fileName, int fileType, int resourceType, int status) {
            super(paramsProvider);
            this.serviceId = fileUploadId;
            this.commandId = id;
            this.tlv = new HuaweiTLV()
                    .put(0x01, fileName)
                    .put(0x02, (byte) fileType);
            if (resourceType != -1) {
                this.tlv.put(0x05, (byte) resourceType);
            }
            this.tlv.put(0x7f, status);
            this.complete = true;
        }
    }

    /** 0x28/0x08 watch -> phone: upload error report pushed by the watch. */
    public static class FileErrorReport extends HuaweiPacket {
        public static final byte id = 0x08;
        public byte fileId = 0;
        public int errorCode = -1;

        public FileErrorReport(ParamsProvider paramsProvider) {
            super(paramsProvider);
            this.serviceId = fileUploadId;
            this.commandId = id;
        }

        @Override
        public void parseTlv() throws ParseException {
            if (this.tlv.contains(0x01)) {
                this.fileId = this.tlv.getByte(0x01);
            }
            this.errorCode = optInt(this.tlv, 0x7f, -1);
        }
    }
}
