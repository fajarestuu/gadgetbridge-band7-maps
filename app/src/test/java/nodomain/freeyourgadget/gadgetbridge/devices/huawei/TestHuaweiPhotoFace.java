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

import org.junit.Assert;
import org.junit.Test;

import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Collections;

import nodomain.freeyourgadget.gadgetbridge.devices.huawei.packets.Notifications;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.packets.PhotoFace;
import nodomain.freeyourgadget.gadgetbridge.util.StringUtils;

public class TestHuaweiPhotoFace {

    private final HuaweiPacket.ParamsProvider params = new HuaweiPacket.ParamsProvider() {
        @Override
        public byte getDeviceSupportType() {
            return 0;
        }

        @Override
        public byte[] getSecretKey() {
            return new byte[16];
        }

        @Override
        public byte[] getIv() {
            return new byte[16];
        }

        @Override
        public boolean areTransactionsCrypted() {
            return false;
        }

        @Override
        public int getMtu() {
            return 0;
        }

        @Override
        public int getSliceSize() {
            return 0xF4;
        }
    };

    private static String hex(byte[] data) {
        return StringUtils.bytesToHex(data).toLowerCase();
    }

    private static byte[] fromHex(String s) {
        int len = s.length();
        byte[] out = new byte[len / 2];
        for (int i = 0; i < len; i += 2) {
            out[i / 2] = (byte) Integer.parseInt(s.substring(i, i + 2), 16);
        }
        return out;
    }

    private static int[] pattern(int w, int h) {
        int[] p = new int[w * h];
        long s = 12345L;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int v;
                if (y < 8) {
                    v = 0xFF102030;
                } else if (y < 16) {
                    v = 0xFF000000 | ((x * 4) << 16) | ((y * 5) << 8) | (x ^ y);
                } else if (y < 24) {
                    v = ((x / 5) % 2 == 0) ? 0xFFFFFFFF : 0xFF00FF00;
                } else if (y < 30) {
                    v = ((x / 6) % 2 == 0) ? 0xFFFF0000 : 0xFF0000FF;
                } else {
                    s = s * 6364136223846793005L + 1442695040888963407L;
                    int r = (int) (s >>> 60);
                    if (r < 10) {
                        v = 0xFF456789;
                    } else {
                        v = (int) (0xFF000000L | ((s >>> 20) & 0xFFFFFFL));
                    }
                }
                p[y * w + x] = v;
            }
        }
        return p;
    }

    @Test
    public void rgb565VectorsMatchOfficialEncoder() {
        Assert.assertEquals("452365f50100010000f80000",
                hex(HuaweiPhotoFaceCodec.encodeBin(new int[]{0xFFFF0000}, 1, 1, HuaweiPhotoFaceCodec.Format.RGB565)));
        Assert.assertEquals("452365f50a0001008967452300f800f804000000e0071f00",
                hex(HuaweiPhotoFaceCodec.encodeBin(
                        new int[]{0xFFFF0000, 0xFFFF0000, 0xFFFF0000, 0xFFFF0000, 0xFFFF0000, 0xFFFF0000, 0xFFFF0000, 0xFFFF0000, 0xFF00FF00, 0xFF0000FF},
                        10, 1, HuaweiPhotoFaceCodec.Format.RGB565)));
        Assert.assertEquals("452365f50f00010000f800f8e007e007e0071f00896745231f001f000400000000000000",
                hex(HuaweiPhotoFaceCodec.encodeBin(
                        new int[]{0xFFFF0000, 0xFFFF0000, 0xFF00FF00, 0xFF00FF00, 0xFF00FF00, 0xFF0000FF, 0xFF0000FF, 0xFF0000FF, 0xFF0000FF, 0xFF0000FF, 0xFF0000FF, 0xFF0000FF, 0xFF0000FF, 0xFF0000FF, 0xFF000000},
                        15, 1, HuaweiPhotoFaceCodec.Format.RGB565)));
        Assert.assertEquals("452365f507000100061106118c428c428c428c42aa110000",
                hex(HuaweiPhotoFaceCodec.encodeBin(
                        new int[]{0xFF102030, 0xFF102030, 0xFF405060, 0xFF405060, 0xFF405060, 0xFF405060, 0xFF123456},
                        7, 1, HuaweiPhotoFaceCodec.Format.RGB565)));
    }

    @Test
    public void largePatternSha256MatchesHuaweiHealth() throws Exception {
        int[] px = pattern(64, 40);
        byte[] bin32 = HuaweiPhotoFaceCodec.encodeBin(px, 64, 40, HuaweiPhotoFaceCodec.Format.ARGB32);
        byte[] bin24 = HuaweiPhotoFaceCodec.encodeBin(px, 64, 40, HuaweiPhotoFaceCodec.Format.RGB24);
        byte[] bin565 = HuaweiPhotoFaceCodec.encodeBin(px, 64, 40, HuaweiPhotoFaceCodec.Format.RGB565);

        Assert.assertEquals(6052, bin32.length);
        Assert.assertEquals("243f09e390d867ffe5fa74847b6cd9c58d6a5bd9b73eb36799ff84baff564355",
                hex(MessageDigest.getInstance("SHA-256").digest(bin32)));

        Assert.assertEquals(4964, bin24.length);
        Assert.assertEquals("cfafdf4d3ea082a90dcc7b4a798255959be5c155430d6cd6e998908e5e25d9da",
                hex(MessageDigest.getInstance("SHA-256").digest(bin24)));

        Assert.assertEquals(3988, bin565.length);
        Assert.assertEquals("3dcf296e043da4cbea8ac3da604bb9ca1ad71511bf64a9770d4c1a83f8f0c4c8",
                hex(MessageDigest.getInstance("SHA-256").digest(bin565)));
    }

    @Test
    public void parsesActualBand7PhotoInfoResponse() throws Exception {
        byte[] rawTlv = fromHex("010105020100030102841c851a060100071532303234303832363131323433383538392e706e670801020901010a01000b0102");
        PhotoFace.PhotoFaceInfo info = PhotoFace.InfoResponse.parseInfoTlv(new HuaweiTLV().parse(rawTlv));

        Assert.assertEquals(5, info.maxPhotos);
        Assert.assertFalse(info.intellectColour);
        Assert.assertEquals(2, info.backgroundType);
        Assert.assertEquals(Integer.valueOf(2), info.positionIndex);
        Assert.assertEquals(Integer.valueOf(1), info.styleIndex);
        Assert.assertEquals(Integer.valueOf(0), info.dataIndex);
        Assert.assertEquals(2, info.imageOption);
        Assert.assertEquals(1, info.photos.size());
        Assert.assertEquals(0, info.photos.get(0).index);
        Assert.assertEquals("20240826112438589.png", info.photos.get(0).name);

        HuaweiTLV save = HuaweiPhotoFaceCodec.buildSaveTlv(
                info,
                Arrays.asList("gbmap_1.png", "20240826112438589.png"),
                2, 1, 2, 1, -1
        );
        Assert.assertEquals(2, (int) save.getByte(0x01));
        Assert.assertEquals(2, (int) save.getByte(0x06));
        Assert.assertEquals(1, (int) save.getByte(0x07));
        Assert.assertEquals(2, save.getObject(0x82).getObjects(0x83).size());
        Assert.assertEquals("gbmap_1.png", save.getObject(0x82).getObjects(0x83).get(0).getString(0x05));
    }

    @Test
    public void notificationRemoveActionSerializes0206() throws Exception {
        Notifications.NotificationRemoveAction rm = new Notifications.NotificationRemoveAction(
                params,
                Notifications.NotificationType.generic,
                "com.google.android.apps.maps",
                "0|com.google.android.apps.maps|7701||0",
                7701,
                "navigation",
                "navigation"
        );
        Assert.assertEquals(0x02, rm.serviceId);
        Assert.assertEquals(0x06, rm.commandId);
        Assert.assertEquals("com.google.android.apps.maps", rm.getTlv().getString(0x02));
        Assert.assertEquals(7701, (int) rm.getTlv().getInteger(0x04, -1));
    }

    @Test
    public void fileRequestAnswerMatchesExpectedFormat() throws Exception {
        PhotoFace.FileRequestAnswer ans = new PhotoFace.FileRequestAnswer(params, "gbmap_1.png", 3, -1, PhotoFace.STATUS_OK);
        Assert.assertEquals(0x28, ans.serviceId);
        Assert.assertEquals(0x01, ans.commandId);
        Assert.assertEquals("gbmap_1.png", ans.getTlv().getString(0x01));
        Assert.assertEquals(3, (int) ans.getTlv().getByte(0x02));
        Assert.assertFalse(ans.getTlv().contains(0x05));
        Assert.assertEquals(PhotoFace.STATUS_OK, (int) ans.getTlv().getInteger(0x7f));
    }
}
