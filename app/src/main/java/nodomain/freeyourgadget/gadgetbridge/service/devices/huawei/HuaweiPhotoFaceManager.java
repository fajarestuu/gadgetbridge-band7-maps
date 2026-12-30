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
package nodomain.freeyourgadget.gadgetbridge.service.devices.huawei;

import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.widget.Toast;

import androidx.annotation.Nullable;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import nodomain.freeyourgadget.gadgetbridge.GBApplication;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.HuaweiBand7TestMapRenderer;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.HuaweiBand7TestMapRenderer.RenderedMap;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.HuaweiConstants;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.HuaweiCoordinator;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.HuaweiPhotoFaceCodec;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.HuaweiTLV;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.packets.Notifications;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.packets.PhotoFace;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.packets.Watchface;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huawei.requests.GetWatchfacesList;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huawei.requests.Request;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huawei.requests.SendFileUploadInfo;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huawei.requests.SendWatchfaceOperation;
import nodomain.freeyourgadget.gadgetbridge.util.GB;

/**
 * Orchestrates Huawei Photo Watch Face (`27/08`, `27/09`, `28/01`..`28/07`, `27/05`, `27/03`)
 * uploads, previous non-Photo watchface restoration, and Band 7 PoC/live map operations.
 */
public class HuaweiPhotoFaceManager {
    private static final Logger LOG = LoggerFactory.getLogger(HuaweiPhotoFaceManager.class);
    private static final String MAP_FILE_PREFIX = "gbmap_";
    private static final String FALLBACK_BAND7_PHOTO_FACE = "103029751_2.1.9012";
    private static final long UPLOAD_TIMEOUT_MS = 35_000L;
    private static final long CONFIRM_FALLBACK_MS = 3_500L;
    private static final int WATCHFACE_LIST_TIMEOUT_MS = 6_000;
    private static final int PHOTO_INFO_TIMEOUT_MS = 6_000;
    private static final int PHOTO_SAVE_TIMEOUT_MS = 6_000;
    private static final int ACTIVATE_WATCHFACE_TIMEOUT_MS = 5_000;
    private static final long WAIT_FILE_REQ_TIMEOUT_MS = 8_000L;
    private static final long UPLOAD_STALL_TIMEOUT_MS = 12_000L;

    public interface FrameRenderer {
        RenderedMap render(int width, int height, HuaweiPhotoFaceCodec.Format format, int frameIndex);
    }

    public interface OperationCallback {
        void onComplete(boolean success, @Nullable String message);
    }

    private enum Mode {
        IDLE,
        UPLOAD_MAP,
        RESTORE_ORIGINALS
    }

    private enum Stage {
        IDLE("idle"),
        WATCHFACE_LIST_27_02("27/02 daftar watchface"),
        PHOTO_INFO_27_08("27/08 info PhotoFace"),
        RENDER_FRAME("render frame peta"),
        PHOTO_SAVE_27_09("27/09 simpan daftar foto"),
        WAIT_FILE_REQ_28_01("tunggu 28/01 permintaan file"),
        UPLOAD_HANDSHAKE_28_02("28/02..04 handshake upload"),
        UPLOAD_CHUNKS_28_05("28/05..07 kirim chunk file"),
        WAIT_CONFIRM_27_05("tunggu 27/05 konfirmasi band"),
        ACTIVATE_27_03("27/03 aktivasi watchface");

        final String label;

        Stage(String label) {
            this.label = label;
        }
    }

    private final HuaweiSupportProvider support;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private Mode mode = Mode.IDLE;
    private Stage stage = Stage.IDLE;
    private boolean mapSessionActive = false;
    private boolean currentUploadSilent = false;
    private int frameCounter = 0;

    private String targetPhotoFaceFullName = FALLBACK_BAND7_PHOTO_FACE;
    private String pendingMapFileName;
    private RenderedMap pendingRenderedMap;
    private FrameRenderer pendingRenderer;
    private OperationCallback pendingCallback;
    @Nullable
    private Request activeRequest;
    private HuaweiPhotoFaceCodec.Format pendingFormat = HuaweiPhotoFaceCodec.Format.RGB565;

    private long tStartMs;
    private long tInfoDoneMs;
    private long tSaveDoneMs;
    private long tUploadStartMs;
    private long tUploadDoneMs;
    private int lastTransferNum;

    private final Runnable confirmFallbackRunnable = () -> {
        if (mode == Mode.UPLOAD_MAP && pendingMapFileName != null) {
            LOG.warn("PhotoFace: no 27/05 report type=4 within {}ms; applying watchface directly", CONFIRM_FALLBACK_MS);
            activateTargetWatchface(targetPhotoFaceFullName);
        }
    };

    private final Runnable waitFileReqRunnable = () -> {
        if (mode == Mode.UPLOAD_MAP && stage == Stage.WAIT_FILE_REQ_28_01) {
            finishWithError("Band tidak meminta file peta (timeout 28/01, transferNum=" + lastTransferNum + ")");
        }
    };

    private final Runnable uploadStallRunnable = () -> {
        if (mode == Mode.UPLOAD_MAP
                && (stage == Stage.UPLOAD_HANDSHAKE_28_02 || stage == Stage.UPLOAD_CHUNKS_28_05)) {
            finishWithError("Upload file macet (timeout di tahap: " + stage.label + ")");
        }
    };

    private final Runnable globalTimeoutRunnable = () -> {
        if (mode != Mode.IDLE) {
            LOG.error("PhotoFace: operation timed out in mode={} stage={}", mode, stage);
            finishWithError("PhotoFace upload timed out (tahap: " + stage.label + ")");
        }
    };

    public HuaweiPhotoFaceManager(HuaweiSupportProvider support) {
        this.support = support;
    }

    public synchronized boolean isBusy() {
        return mode != Mode.IDLE;
    }

    public synchronized void dispose() {
        cancelAllTimers();
        clearActiveRequest(null);
        if (support.huaweiUploadManager != null) {
            support.huaweiUploadManager.setFileUploadInfo(null);
            support.huaweiUploadManager.unsetDeviceBusy();
        }
        mode = Mode.IDLE;
        stage = Stage.IDLE;
        mapSessionActive = false;
        pendingRenderedMap = null;
        pendingRenderer = null;
        pendingCallback = null;
    }

    public synchronized void startTestMapUpload() {
        startMapUpload((w, h, fmt, idx) -> HuaweiBand7TestMapRenderer.renderTestFrame(w, h, fmt, idx), false, null);
    }

    public synchronized void startMapUpload(FrameRenderer renderer, boolean silentToast, @Nullable OperationCallback callback) {
        if (support.getDevice() == null || !support.getDevice().isConnected()) {
            if (!silentToast) {
                showToast("Band 7 belum terhubung di Gadgetbridge", GB.ERROR);
            }
            if (callback != null) callback.onComplete(false, "disconnected");
            return;
        }
        if (mode != Mode.IDLE) {
            if (!silentToast) {
                showToast("Upload PhotoFace sedang berjalan...", GB.INFO);
            }
            if (callback != null) callback.onComplete(false, "busy");
            return;
        }
        mode = Mode.UPLOAD_MAP;
        currentUploadSilent = silentToast;
        pendingRenderer = renderer;
        pendingCallback = callback;
        frameCounter++;
        tStartMs = SystemClock.elapsedRealtime();
        tInfoDoneMs = 0;
        tSaveDoneMs = 0;
        tUploadStartMs = 0;
        tUploadDoneMs = 0;
        lastTransferNum = 0;
        pendingMapFileName = null;
        pendingRenderedMap = null;
        armGlobalTimeout();

        if (!silentToast) {
            showToast("Memulai upload peta ke Photo Watch Face...", GB.INFO);
        }
        LOG.info("PhotoFace upload #{} start (sessionActive={})", frameCounter, mapSessionActive);
        ensurePhotoFaceAndQueryInfo(!mapSessionActive);
    }

    public synchronized void resetMapSession() {
        mapSessionActive = false;
    }

    public synchronized void restoreOriginalPhotos() {
        restoreOriginalPhotos(false, null);
    }

    public synchronized void restoreOriginalPhotos(boolean silentToast, @Nullable OperationCallback callback) {
        if (support.getDevice() == null || !support.getDevice().isConnected()) {
            if (!silentToast) {
                showToast("Band 7 belum terhubung di Gadgetbridge", GB.ERROR);
            }
            if (callback != null) callback.onComplete(false, "disconnected");
            return;
        }
        if (mode != Mode.IDLE) {
            if (!silentToast) {
                showToast("Operasi PhotoFace lain sedang berjalan", GB.INFO);
            }
            if (callback != null) callback.onComplete(false, "busy");
            return;
        }
        mode = Mode.RESTORE_ORIGINALS;
        currentUploadSilent = silentToast;
        pendingRenderer = null;
        pendingCallback = callback;
        tStartMs = SystemClock.elapsedRealtime();
        pendingMapFileName = null;
        pendingRenderedMap = null;
        armGlobalTimeout();

        if (!silentToast) {
            showToast("Menghapus frame peta & mengembalikan watchface sebelumnya...", GB.INFO);
        }
        ensurePhotoFaceAndQueryInfo(true);
    }

    public void startTestTbtNotification() {
        if (support.getDevice() == null || !support.getDevice().isConnected()) {
            showToast("Band 7 belum terhubung di Gadgetbridge", GB.ERROR);
            return;
        }
        final int notifId = 7701;
        final String appPkg = "com.google.android.apps.maps";
        final String key1 = "0|" + appPkg + "|" + notifId + "||0";
        final String channel = "navigation";
        final int encoding = Math.max(2, support.getHuaweiCoordinator().getContentFormat());

        try {
            Notifications.NotificationActionRequest.AdditionalParams add1 = new Notifications.NotificationActionRequest.AdditionalParams();
            add1.supportsRemoveSingle = true;
            add1.notificationKey = key1;
            add1.notificationId = notifId;
            add1.channelId = channel;
            add1.category = "navigation";

            Notifications.NotificationActionRequest firstNotif = new Notifications.NotificationActionRequest(
                    support.getParamsProvider(),
                    support.getNotificationId(),
                    Notifications.NotificationType.generic,
                    encoding,
                    "200 m -> Belok Kanan",
                    "Google Maps",
                    "Jl. Jend. Sudirman • 4 mnt (1.8 km)",
                    appPkg,
                    add1
            );
            sendPacketDirect(firstNotif);
            showToast("TBT #1 dikirim (200 m). Akan diganti via 02/06 dalam 3 dtk...", GB.INFO);
            LOG.info("TBT PoC: sent initial 02/01 notifId={}", notifId);

            mainHandler.postDelayed(() -> {
                if (support.getDevice() == null || !support.getDevice().isConnected()) return;
                try {
                    Notifications.NotificationRemoveAction removeReq = new Notifications.NotificationRemoveAction(
                            support.getParamsProvider(),
                            Notifications.NotificationType.generic,
                            appPkg,
                            key1,
                            notifId,
                            channel,
                            "navigation"
                    );
                    sendPacketDirect(removeReq);

                    final int notifId2 = 7702;
                    Notifications.NotificationActionRequest.AdditionalParams add2 = new Notifications.NotificationActionRequest.AdditionalParams();
                    add2.supportsRemoveSingle = true;
                    add2.notificationKey = "0|" + appPkg + "|" + notifId2 + "||0";
                    add2.notificationId = notifId2;
                    add2.channelId = channel;
                    add2.category = "navigation";

                    Notifications.NotificationActionRequest secondNotif = new Notifications.NotificationActionRequest(
                            support.getParamsProvider(),
                            support.getNotificationId(),
                            Notifications.NotificationType.generic,
                            encoding,
                            "50 m -> Belok Kanan SEKARANG",
                            "Google Maps",
                            "Masuk ke Jl. MH Thamrin",
                            appPkg,
                            add2
                    );
                    sendPacketDirect(secondNotif);
                    showToast("TBT #1 dihapus (02/06) & TBT #2 (50 m) dikirim!", GB.INFO);
                    LOG.info("TBT PoC: sent 02/06 remove + replacement 02/01 notifId={}", notifId2);
                } catch (Exception e) {
                    LOG.error("TBT PoC step 2 failed", e);
                    showToast("Gagal ganti notifikasi TBT: " + e.getMessage(), GB.ERROR);
                }
            }, 3000L);
        } catch (Exception e) {
            LOG.error("TBT PoC failed", e);
            showToast("Gagal kirim notifikasi TBT: " + e.getMessage(), GB.ERROR);
        }
    }

    /** Selects the active non-photo watchface to restore later, preferring an explicit isCurrent() non-photo watchface. */
    @Nullable
    public static String selectPreviousNonPhotoWatchface(List<Watchface.InstalledWatchfaceInfo> list) {
        if (list == null) return null;
        for (Watchface.InstalledWatchfaceInfo item : list) {
            if (item.isCurrent() && !item.isPhoto()) {
                return item.fileName + "_" + item.version;
            }
        }
        return null;
    }

    private synchronized void ensurePhotoFaceAndQueryInfo(boolean forceRefreshList) {
        if (mode == Mode.IDLE) return;
        List<Watchface.InstalledWatchfaceInfo> cached = support.getHuaweiWatchfaceManager().getInstalledWatchfaceInfoList();
        if (!forceRefreshList && cached != null) {
            applyWatchfaceListMetadata(cached);
            sendPhotoInfoQuery();
            return;
        }

        stage = Stage.WATCHFACE_LIST_27_02;
        try {
            GetWatchfacesList listReq = new GetWatchfacesList(support);
            listReq.setupTimeoutUntilNext(WATCHFACE_LIST_TIMEOUT_MS);
            setActiveRequest(listReq);
            listReq.setFinalizeReq(new Request.RequestCallback() {
                @Override
                public void call(Request request) {
                    synchronized (HuaweiPhotoFaceManager.this) {
                        if (!claimActiveRequest(request)) return;
                        try {
                            List<Watchface.InstalledWatchfaceInfo> fetched = support.getHuaweiWatchfaceManager().getInstalledWatchfaceInfoList();
                            if (fetched != null) {
                                applyWatchfaceListMetadata(fetched);
                            }
                            LOG.info("PhotoFace: resolved targetPhotoWatchface={} previousWatchface={}",
                                    targetPhotoFaceFullName, getSavedPreviousWatchface());
                        } catch (Throwable t) {
                            LOG.warn("PhotoFace: error applying watchface list metadata", t);
                        }
                        sendPhotoInfoQuery();
                    }
                }

                @Override
                public void handleException(Request.ResponseParseException e) {
                    synchronized (HuaweiPhotoFaceManager.this) {
                        if (!claimActiveRequest(listReq)) return;
                        LOG.warn("PhotoFace: GetWatchfacesList failed, continuing with fallback {}", targetPhotoFaceFullName, e);
                        sendPhotoInfoQuery();
                    }
                }

                @Override
                public void timeout(Request request) {
                    synchronized (HuaweiPhotoFaceManager.this) {
                        if (!claimActiveRequest(request)) return;
                        LOG.warn("PhotoFace: GetWatchfacesList timed out ({}ms), continuing with fallback {}",
                                WATCHFACE_LIST_TIMEOUT_MS, targetPhotoFaceFullName);
                        sendPhotoInfoQuery();
                    }
                }
            });
            listReq.doPerform();
        } catch (Throwable t) {
            clearActiveRequest(null);
            LOG.error("PhotoFace: failed to send GetWatchfacesList", t);
            sendPhotoInfoQuery();
        }
    }

    private void applyWatchfaceListMetadata(List<Watchface.InstalledWatchfaceInfo> list) {
        Watchface.InstalledWatchfaceInfo photo = findPhotoFace(list);
        if (photo != null) {
            targetPhotoFaceFullName = photo.fileName + "_" + photo.version;
        }
        if (mode == Mode.UPLOAD_MAP) {
            String currentNonPhoto = selectPreviousNonPhotoWatchface(list);
            if (currentNonPhoto != null) {
                savePreviousWatchface(currentNonPhoto);
            }
        }
    }

    private Watchface.InstalledWatchfaceInfo findPhotoFace(List<Watchface.InstalledWatchfaceInfo> list) {
        for (Watchface.InstalledWatchfaceInfo item : list) {
            if (item.isPhoto()) {
                return item;
            }
        }
        return null;
    }

    @Nullable
    private String getSavedPreviousWatchface() {
        if (support.getDeviceMac() == null) return null;
        SharedPreferences prefs = GBApplication.getDeviceSpecificSharedPrefs(support.getDeviceMac());
        if (prefs == null) return null;
        String val = prefs.getString(HuaweiConstants.PREF_HUAWEI_PREVIOUS_WATCHFACE, null);
        return (val != null && !val.trim().isEmpty()) ? val.trim() : null;
    }

    private void savePreviousWatchface(@Nullable String fullName) {
        if (support.getDeviceMac() == null || fullName == null || fullName.isEmpty()) return;
        SharedPreferences prefs = GBApplication.getDeviceSpecificSharedPrefs(support.getDeviceMac());
        if (prefs != null) {
            prefs.edit().putString(HuaweiConstants.PREF_HUAWEI_PREVIOUS_WATCHFACE, fullName).apply();
        }
    }

    private void clearSavedPreviousWatchface() {
        if (support.getDeviceMac() == null) return;
        SharedPreferences prefs = GBApplication.getDeviceSpecificSharedPrefs(support.getDeviceMac());
        if (prefs != null) {
            prefs.edit().remove(HuaweiConstants.PREF_HUAWEI_PREVIOUS_WATCHFACE).apply();
        }
    }

    private String resolveRestoreWatchfaceTarget() {
        String prev = getSavedPreviousWatchface();
        List<Watchface.InstalledWatchfaceInfo> list = support.getHuaweiWatchfaceManager().getInstalledWatchfaceInfoList();
        if (prev != null && !prev.equals(targetPhotoFaceFullName)) {
            if (list != null) {
                for (Watchface.InstalledWatchfaceInfo item : list) {
                    if ((item.fileName + "_" + item.version).equals(prev)) {
                        return prev;
                    }
                }
            }
            return prev;
        }
        if (list != null) {
            for (Watchface.InstalledWatchfaceInfo item : list) {
                if (!item.isPhoto()) {
                    return item.fileName + "_" + item.version;
                }
            }
        }
        return targetPhotoFaceFullName;
    }

    private synchronized void sendPhotoInfoQuery() {
        if (mode == Mode.IDLE) return;
        stage = Stage.PHOTO_INFO_27_08;
        try {
            GetPhotoInfoRequest req = new GetPhotoInfoRequest(support);
            req.setupTimeoutUntilNext(PHOTO_INFO_TIMEOUT_MS);
            setActiveRequest(req);
            req.setFinalizeReq(new Request.RequestCallback() {
                @Override
                public void call(Request request) {
                    synchronized (HuaweiPhotoFaceManager.this) {
                        if (!claimActiveRequest(request)) return;
                        PhotoFace.InfoResponse resp = ((GetPhotoInfoRequest) request).response;
                        if (resp == null || resp.info == null) {
                            finishWithError("Respon 27/08 kosong");
                            return;
                        }
                        try {
                            onPhotoInfoReceived(resp.info);
                        } catch (Throwable t) {
                            LOG.error("PhotoFace: unhandled error in onPhotoInfoReceived", t);
                            finishWithError("Error 27/08 (" + t.getClass().getSimpleName() + "): " + t.getMessage());
                        }
                    }
                }

                @Override
                public void handleException(Request.ResponseParseException e) {
                    synchronized (HuaweiPhotoFaceManager.this) {
                        if (!claimActiveRequest(req)) return;
                        finishWithError("Gagal parse 27/08: " + e.getMessage());
                    }
                }

                @Override
                public void timeout(Request request) {
                    synchronized (HuaweiPhotoFaceManager.this) {
                        if (!claimActiveRequest(request)) return;
                        finishWithError("Timeout 27/08 (info PhotoFace)");
                    }
                }
            });
            req.doPerform();
        } catch (Throwable t) {
            finishWithError("Gagal kirim 27/08: " + t.getMessage());
        }
    }

    private synchronized void onPhotoInfoReceived(PhotoFace.PhotoFaceInfo info) {
        if (mode == Mode.IDLE) return;
        stage = Stage.RENDER_FRAME;
        tInfoDoneMs = SystemClock.elapsedRealtime();

        HuaweiCoordinator coordinator = support.getHuaweiCoordinator();
        int width = coordinator != null ? coordinator.getWidth() : 0;
        int height = coordinator != null ? coordinator.getHeight() : 0;
        if (width <= 0) width = HuaweiBand7TestMapRenderer.DEFAULT_WIDTH;
        if (height <= 0) height = HuaweiBand7TestMapRenderer.DEFAULT_HEIGHT;

        pendingFormat = HuaweiPhotoFaceCodec.Format.fromOption(info.imageOption);
        LOG.info("PhotoFace 27/08: screen={}x{} maxPhotos={} bgType={} imgOpt={} ({}) pos={} style={} data={} existing={}",
                width, height, info.maxPhotos, info.backgroundType, info.imageOption, pendingFormat,
                info.positionIndex, info.styleIndex, info.dataIndex, info.photos.size());

        List<String> preservedOriginals = new ArrayList<>();
        boolean hadMapFrames = false;
        for (PhotoFace.PhotoSlot slot : info.photos) {
            if (slot.name.startsWith(MAP_FILE_PREFIX)) {
                hadMapFrames = true;
            } else {
                preservedOriginals.add(slot.name);
            }
        }

        if (mode == Mode.RESTORE_ORIGINALS) {
            if (!hadMapFrames) {
                LOG.info("PhotoFace restore: no gbmap_* slots present, switching watchface directly");
                activateTargetWatchface(resolveRestoreWatchfaceTarget());
                return;
            }
            if (preservedOriginals.isEmpty()) {
                LOG.warn("PhotoFace restore: no non-map original photos left; activating previous watchface directly");
                activateTargetWatchface(resolveRestoreWatchfaceTarget());
                return;
            }
            sendPhotoSave(info, preservedOriginals);
            return;
        }

        FrameRenderer renderer = pendingRenderer != null
                ? pendingRenderer
                : (w, h, fmt, idx) -> HuaweiBand7TestMapRenderer.renderTestFrame(w, h, fmt, idx);

        pendingMapFileName = MAP_FILE_PREFIX + System.currentTimeMillis() + ".png";
        pendingRenderedMap = renderer.render(width, height, pendingFormat, frameCounter);
        LOG.info("PhotoFace rendered {}x{}: png={} bytes, {} bin={} bytes in {}ms",
                pendingRenderedMap.width, pendingRenderedMap.height,
                pendingRenderedMap.pngBytes.length, pendingFormat,
                pendingRenderedMap.binBytes.length, pendingRenderedMap.encodeMs);

        int maxSlots = info.maxPhotos > 0 ? info.maxPhotos : 5;
        List<String> nextNames = new ArrayList<>();
        nextNames.add(pendingMapFileName);
        for (String orig : preservedOriginals) {
            if (nextNames.size() >= maxSlots) break;
            nextNames.add(orig);
        }

        sendPhotoSave(info, nextNames);
    }

    private synchronized void sendPhotoSave(PhotoFace.PhotoFaceInfo info, List<String> names) {
        if (mode == Mode.IDLE) return;
        stage = Stage.PHOTO_SAVE_27_09;
        int defPos = (info.positionIndex != null && info.positionIndex > 0) ? info.positionIndex : 2;
        int defStyle = (info.styleIndex != null && info.styleIndex > 0) ? info.styleIndex : 1;
        HuaweiTLV saveTlv = HuaweiPhotoFaceCodec.buildSaveTlv(
                info,
                names,
                defPos,
                defStyle,
                defPos,
                defStyle,
                -1
        );

        try {
            SendPhotoSaveRequest req = new SendPhotoSaveRequest(support, saveTlv);
            req.setupTimeoutUntilNext(PHOTO_SAVE_TIMEOUT_MS);
            setActiveRequest(req);
            req.setFinalizeReq(new Request.RequestCallback() {
                @Override
                public void call(Request request) {
                    synchronized (HuaweiPhotoFaceManager.this) {
                        if (!claimActiveRequest(request)) return;
                        PhotoFace.SaveResponse resp = ((SendPhotoSaveRequest) request).response;
                        if (resp == null) {
                            finishWithError("Respon 27/09 kosong");
                            return;
                        }
                        try {
                            onPhotoSaveResponse(resp);
                        } catch (Throwable t) {
                            LOG.error("PhotoFace: unhandled error in onPhotoSaveResponse", t);
                            finishWithError("Error 27/09 (" + t.getClass().getSimpleName() + "): " + t.getMessage());
                        }
                    }
                }

                @Override
                public void handleException(Request.ResponseParseException e) {
                    synchronized (HuaweiPhotoFaceManager.this) {
                        if (!claimActiveRequest(req)) return;
                        finishWithError("Gagal parse 27/09: " + e.getMessage());
                    }
                }

                @Override
                public void timeout(Request request) {
                    synchronized (HuaweiPhotoFaceManager.this) {
                        if (!claimActiveRequest(request)) return;
                        finishWithError("Timeout 27/09 (simpan daftar foto)");
                    }
                }
            });
            req.doPerform();
        } catch (Throwable t) {
            finishWithError("Gagal kirim 27/09: " + t.getMessage());
        }
    }

    private synchronized void onPhotoSaveResponse(PhotoFace.SaveResponse resp) {
        if (mode == Mode.IDLE) return;
        tSaveDoneMs = SystemClock.elapsedRealtime();
        lastTransferNum = resp.transferNum;
        LOG.info("PhotoFace 27/09 response: code={} transferNum={}", resp.resultCode, resp.transferNum);

        if (mode == Mode.RESTORE_ORIGINALS) {
            // Even if 27/09 returned non-zero (e.g., watch refused empty list), still switch back to previous watchface.
            activateTargetWatchface(resolveRestoreWatchfaceTarget());
            return;
        }

        if (resp.resultCode != 0 && resp.resultCode != PhotoFace.STATUS_OK) {
            finishWithError("Band menolak daftar foto (27/09 code=" + resp.resultCode + ")");
            return;
        }

        if (resp.transferNum == 0) {
            LOG.info("PhotoFace: transferNum=0, activating directly");
            activateTargetWatchface(targetPhotoFaceFullName);
            return;
        }

        // Wait for 28/01 FileRequestIncoming pushed by the watch
        stage = Stage.WAIT_FILE_REQ_28_01;
        mainHandler.removeCallbacks(waitFileReqRunnable);
        mainHandler.postDelayed(waitFileReqRunnable, WAIT_FILE_REQ_TIMEOUT_MS);
    }

    /** Called by AsynchronousResponse when Band 7 sends 0x28/0x01 requesting a missing photo file. */
    public synchronized void onFileRequest(PhotoFace.FileRequestIncoming req) {
        LOG.info("PhotoFace 28/01 incoming: fileName={} fileType={} resourceType={}",
                req.fileName, req.fileType, req.resourceType);

        if (mode != Mode.UPLOAD_MAP || pendingRenderedMap == null || pendingMapFileName == null
                || !pendingMapFileName.equals(req.fileName)
                || req.fileType != PhotoFace.FILE_TYPE_BACKGROUND) {
            LOG.warn("PhotoFace 28/01: unexpected/missing file '{}', replying {}", req.fileName, PhotoFace.STATUS_FILE_MISSING);
            try {
                sendPacketDirect(new PhotoFace.FileRequestAnswer(
                        support.getParamsProvider(),
                        req.fileName,
                        req.fileType,
                        req.resourceType,
                        PhotoFace.STATUS_FILE_MISSING
                ));
            } catch (Exception e) {
                LOG.error("PhotoFace: failed sending 140006 answer", e);
            }
            return;
        }

        mainHandler.removeCallbacks(waitFileReqRunnable);
        stage = Stage.UPLOAD_HANDSHAKE_28_02;

        try {
            sendPacketDirect(new PhotoFace.FileRequestAnswer(
                    support.getParamsProvider(),
                    req.fileName,
                    req.fileType,
                    req.resourceType,
                    PhotoFace.STATUS_OK
            ));

            byte[] payload = (req.resourceType == 1) ? pendingRenderedMap.pngBytes : pendingRenderedMap.binBytes;
            String kind = (req.resourceType == 1) ? "PNG" : pendingFormat.name() + " BIN";
            LOG.info("PhotoFace: starting 28/02 upload '{}' as {} ({} bytes)", req.fileName, kind, payload.length);

            tUploadStartMs = SystemClock.elapsedRealtime();
            resetUploadWatchdog();

            HuaweiUploadManager.FileUploadInfo fileInfo = new HuaweiUploadManager.FileUploadInfo();
            fileInfo.setFileType(PhotoFace.FILE_TYPE_BACKGROUND);
            fileInfo.setFileName(req.fileName);
            fileInfo.setBytes(payload);
            fileInfo.setFileUploadCallback(new HuaweiUploadManager.FileUploadCallback() {
                @Override
                public void onUploadStart() {
                    synchronized (HuaweiPhotoFaceManager.this) {
                        if (mode == Mode.UPLOAD_MAP) {
                            stage = Stage.UPLOAD_CHUNKS_28_05;
                            resetUploadWatchdog();
                        }
                    }
                    if (!currentUploadSilent) {
                        support.huaweiUploadManager.setDeviceBusy();
                    }
                    LOG.info("PhotoFace 28/04 upload started");
                }

                @Override
                public void onUploadProgress(int progress) {
                    synchronized (HuaweiPhotoFaceManager.this) {
                        if (mode == Mode.UPLOAD_MAP) {
                            resetUploadWatchdog();
                        }
                    }
                    if (!currentUploadSilent) {
                        support.onUploadProgress(nodomain.freeyourgadget.gadgetbridge.R.string.updatefirmwareoperation_update_in_progress, progress, true);
                    }
                }

                @Override
                public void onUploadComplete() {
                    synchronized (HuaweiPhotoFaceManager.this) {
                        mainHandler.removeCallbacks(uploadStallRunnable);
                        if (mode == Mode.UPLOAD_MAP) {
                            stage = Stage.WAIT_CONFIRM_27_05;
                        }
                    }
                    tUploadDoneMs = SystemClock.elapsedRealtime();
                    if (!currentUploadSilent) {
                        support.huaweiUploadManager.unsetDeviceBusy();
                        support.onUploadProgress(nodomain.freeyourgadget.gadgetbridge.R.string.updatefirmwareoperation_update_complete, 100, false);
                    }
                    LOG.info("PhotoFace 28/07 upload complete in {}ms; waiting for 27/05 report=4",
                            (tUploadDoneMs - tUploadStartMs));
                    mainHandler.removeCallbacks(confirmFallbackRunnable);
                    mainHandler.postDelayed(confirmFallbackRunnable, CONFIRM_FALLBACK_MS);
                }

                @Override
                public void onError(int code) {
                    finishWithError("Error 28/xx upload code=" + code);
                }
            });

            support.huaweiUploadManager.setFileUploadInfo(fileInfo);
            SendFileUploadInfo infoReq = new SendFileUploadInfo(support, support.huaweiUploadManager);
            infoReq.doPerform();
        } catch (Throwable t) {
            finishWithError("Gagal mulai upload 28/xx: " + t.getMessage());
        }
    }

    public synchronized void onFileError(PhotoFace.FileErrorReport report) {
        if (mode == Mode.UPLOAD_MAP) {
            LOG.error("PhotoFace 28/08 file error report: fileId={} code={}", report.fileId, report.errorCode);
            finishWithError("Watch menolak file (28/08 code=" + report.errorCode + ")");
        }
    }

    public synchronized void onPhotosReceivedReport(String watchfaceFileName) {
        if (mode == Mode.UPLOAD_MAP) {
            mainHandler.removeCallbacks(confirmFallbackRunnable);
            LOG.info("PhotoFace 27/05 reportType=4 received for {}; activating {}", watchfaceFileName, targetPhotoFaceFullName);
            activateTargetWatchface(targetPhotoFaceFullName);
        }
    }

    private synchronized void activateTargetWatchface(String watchfaceFullName) {
        if (mode == Mode.IDLE) return;
        mainHandler.removeCallbacks(confirmFallbackRunnable);
        mainHandler.removeCallbacks(waitFileReqRunnable);
        mainHandler.removeCallbacks(uploadStallRunnable);
        stage = Stage.ACTIVATE_27_03;
        final long applyStartMs = SystemClock.elapsedRealtime();
        try {
            SendWatchfaceOperation op = new SendWatchfaceOperation(
                    support,
                    watchfaceFullName,
                    Watchface.WatchfaceOperation.operationActive
            );
            op.setupTimeoutUntilNext(ACTIVATE_WATCHFACE_TIMEOUT_MS);
            setActiveRequest(op);
            op.setFinalizeReq(new Request.RequestCallback() {
                @Override
                public void call(Request request) {
                    synchronized (HuaweiPhotoFaceManager.this) {
                        if (!claimActiveRequest(request)) return;
                        completeOperation(applyStartMs, watchfaceFullName);
                    }
                }

                @Override
                public void handleException(Request.ResponseParseException e) {
                    synchronized (HuaweiPhotoFaceManager.this) {
                        if (!claimActiveRequest(op)) return;
                        LOG.warn("PhotoFace 27/03 activate {} exception", watchfaceFullName, e);
                        completeOperation(applyStartMs, watchfaceFullName);
                    }
                }

                @Override
                public void timeout(Request request) {
                    synchronized (HuaweiPhotoFaceManager.this) {
                        if (!claimActiveRequest(request)) return;
                        LOG.warn("PhotoFace 27/03 activate {} timed out ({}ms); assuming applied",
                                watchfaceFullName, ACTIVATE_WATCHFACE_TIMEOUT_MS);
                        completeOperation(applyStartMs, watchfaceFullName);
                    }
                }
            });
            op.doPerform();
        } catch (Throwable t) {
            finishWithError("Gagal aktivasi watchface (" + watchfaceFullName + "): " + t.getMessage());
        }
    }

    private synchronized void completeOperation(long applyStartMs, String activatedWatchface) {
        if (mode == Mode.IDLE) return;
        cancelAllTimers();
        clearActiveRequest(null);
        long now = SystemClock.elapsedRealtime();
        long totalMs = now - tStartMs;
        long applyMs = now - applyStartMs;
        OperationCallback cb = pendingCallback;
        pendingCallback = null;
        pendingRenderer = null;

        if (mode == Mode.RESTORE_ORIGINALS) {
            boolean restoredToPrevious = !targetPhotoFaceFullName.equals(activatedWatchface);
            if (restoredToPrevious) {
                clearSavedPreviousWatchface();
            }
            mapSessionActive = false;
            mode = Mode.IDLE;
            stage = Stage.IDLE;
            String msg = restoredToPrevious
                    ? String.format(Locale.US, "Peta dihapus & kembali ke watchface sebelumnya dalam %d ms", totalMs)
                    : String.format(Locale.US, "Peta uji dihapus dalam %d ms", totalMs);
            if (!currentUploadSilent) {
                showToast(msg, GB.INFO);
            }
            if (cb != null) cb.onComplete(true, msg);
            return;
        }

        mapSessionActive = true;
        long infoMs = (tInfoDoneMs > 0) ? (tInfoDoneMs - tStartMs) : 0;
        long saveMs = (tSaveDoneMs > 0 && tInfoDoneMs > 0) ? (tSaveDoneMs - tInfoDoneMs) : 0;
        long uploadMs = (tUploadDoneMs > 0 && tUploadStartMs > 0) ? (tUploadDoneMs - tUploadStartMs) : 0;
        int binBytes = pendingRenderedMap != null ? pendingRenderedMap.binBytes.length : 0;
        long encMs = pendingRenderedMap != null ? pendingRenderedMap.encodeMs : 0;

        String summary = String.format(
                Locale.US,
                "Band 7 Map OK! %.1f KB (%s) total %d ms (upload %d ms)",
                binBytes / 1024.0,
                pendingFormat.name(),
                totalMs,
                uploadMs
        );
        LOG.info("PhotoFace BENCHMARK: {} | encode={}ms info={}ms save={}ms upload={}ms apply={}ms transferNum={}",
                summary, encMs, infoMs, saveMs, uploadMs, applyMs, lastTransferNum);

        mode = Mode.IDLE;
        stage = Stage.IDLE;
        pendingRenderedMap = null;
        if (!currentUploadSilent) {
            showToast(summary, GB.INFO);
        }
        if (cb != null) cb.onComplete(true, summary);
    }

    private synchronized void finishWithError(String reason) {
        cancelAllTimers();
        clearActiveRequest(null);
        if (support.huaweiUploadManager != null) {
            support.huaweiUploadManager.setFileUploadInfo(null);
            support.huaweiUploadManager.unsetDeviceBusy();
        }
        if (mode == Mode.RESTORE_ORIGINALS) {
            mapSessionActive = false;
        }
        mode = Mode.IDLE;
        stage = Stage.IDLE;
        pendingRenderedMap = null;
        pendingRenderer = null;
        OperationCallback cb = pendingCallback;
        pendingCallback = null;
        LOG.error("PhotoFace ERROR: {}", reason);
        if (!currentUploadSilent) {
            showToast("Gagal: " + reason, GB.ERROR);
        }
        if (cb != null) cb.onComplete(false, reason);
    }

    private void armGlobalTimeout() {
        mainHandler.removeCallbacks(globalTimeoutRunnable);
        mainHandler.postDelayed(globalTimeoutRunnable, UPLOAD_TIMEOUT_MS);
    }

    private void resetUploadWatchdog() {
        mainHandler.removeCallbacks(uploadStallRunnable);
        mainHandler.postDelayed(uploadStallRunnable, UPLOAD_STALL_TIMEOUT_MS);
    }

    private void cancelAllTimers() {
        mainHandler.removeCallbacks(confirmFallbackRunnable);
        mainHandler.removeCallbacks(waitFileReqRunnable);
        mainHandler.removeCallbacks(uploadStallRunnable);
        mainHandler.removeCallbacks(globalTimeoutRunnable);
    }

    private void setActiveRequest(Request req) {
        clearActiveRequest(null);
        activeRequest = req;
    }

    private boolean claimActiveRequest(@Nullable Request req) {
        if (mode == Mode.IDLE || activeRequest == null || (req != null && req != activeRequest)) {
            if (req != null) {
                support.removeInProgressRequests(req);
            }
            return false;
        }
        support.removeInProgressRequests(activeRequest);
        activeRequest = null;
        return true;
    }

    private void clearActiveRequest(@Nullable Request req) {
        Request target = (req != null) ? req : activeRequest;
        if (target != null) {
            support.removeInProgressRequests(target);
            if (target == activeRequest) {
                activeRequest = null;
            }
        }
    }

    private void sendPacketDirect(nodomain.freeyourgadget.gadgetbridge.devices.huawei.HuaweiPacket packet) throws IOException {
        DirectPacketRequest req = new DirectPacketRequest(support, packet);
        req.doPerform();
    }

    private void showToast(String message, int severity) {
        mainHandler.post(() -> {
            if (support.getContext() != null) {
                GB.toast(support.getContext(), message, Toast.LENGTH_LONG, severity);
            }
        });
    }

    private static final class DirectPacketRequest extends Request {
        private final nodomain.freeyourgadget.gadgetbridge.devices.huawei.HuaweiPacket packet;

        DirectPacketRequest(HuaweiSupportProvider support, nodomain.freeyourgadget.gadgetbridge.devices.huawei.HuaweiPacket packet) {
            super(support);
            this.packet = packet;
            this.serviceId = packet.serviceId;
            this.commandId = packet.commandId;
            this.addToResponse = false;
        }

        @Override
        protected List<byte[]> createRequest() throws RequestCreationException {
            try {
                return packet.serialize();
            } catch (nodomain.freeyourgadget.gadgetbridge.devices.huawei.HuaweiPacket.CryptoException e) {
                throw new RequestCreationException(e);
            }
        }
    }

    private static final class GetPhotoInfoRequest extends Request {
        PhotoFace.InfoResponse response;

        GetPhotoInfoRequest(HuaweiSupportProvider support) {
            super(support);
            this.serviceId = PhotoFace.watchfaceId;
            this.commandId = PhotoFace.InfoRequest.id;
        }

        @Override
        protected List<byte[]> createRequest() throws RequestCreationException {
            try {
                return new PhotoFace.InfoRequest(paramsProvider, true, true, true).serialize();
            } catch (nodomain.freeyourgadget.gadgetbridge.devices.huawei.HuaweiPacket.CryptoException e) {
                throw new RequestCreationException(e);
            }
        }

        @Override
        protected void processResponse() throws ResponseParseException {
            if (!(receivedPacket instanceof PhotoFace.InfoResponse)) {
                throw new ResponseTypeMismatchException(receivedPacket, PhotoFace.InfoResponse.class);
            }
            this.response = (PhotoFace.InfoResponse) receivedPacket;
        }
    }

    private static final class SendPhotoSaveRequest extends Request {
        private final HuaweiTLV tlv;
        PhotoFace.SaveResponse response;

        SendPhotoSaveRequest(HuaweiSupportProvider support, HuaweiTLV tlv) {
            super(support);
            this.tlv = tlv;
            this.serviceId = PhotoFace.watchfaceId;
            this.commandId = PhotoFace.SaveRequest.id;
        }

        @Override
        protected List<byte[]> createRequest() throws RequestCreationException {
            try {
                return new PhotoFace.SaveRequest(paramsProvider, tlv).serialize();
            } catch (nodomain.freeyourgadget.gadgetbridge.devices.huawei.HuaweiPacket.CryptoException e) {
                throw new RequestCreationException(e);
            }
        }

        @Override
        protected void processResponse() throws ResponseParseException {
            if (!(receivedPacket instanceof PhotoFace.SaveResponse)) {
                throw new ResponseTypeMismatchException(receivedPacket, PhotoFace.SaveResponse.class);
            }
            this.response = (PhotoFace.SaveResponse) receivedPacket;
        }
    }
}
