package com.digitalzombie.camstream;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;

import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Owns the Camera2 device and YUV capture session. Everything runs on one handler thread; the camera is
 * reopened automatically (with back-off) if it disconnects, errors out, or stops delivering frames.
 */
final class CameraController {
    interface Listener {
        /** Called on the camera thread; the image is closed afterwards. */
        void onImage(Image image);
    }

    private static final String TAG = "CameraController";

    private final Context context;
    private final CameraManager manager;
    private final Listener listener;
    private final HandlerThread thread;
    private final Handler handler;

    // accessed on the handler thread only
    private CameraCaps caps;
    private StreamSettings settings;
    private CameraDevice device;
    private CameraCaptureSession session;
    private ImageReader reader;
    private boolean wanted;
    private int retry;
    private long openedAtMs;

    private volatile long lastFrameMs;
    private volatile boolean streaming;
    private volatile String lastError = "";
    private volatile int failCount;

    CameraController(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.manager = (CameraManager) this.context.getSystemService(Context.CAMERA_SERVICE);
        this.listener = listener;
        this.thread = new HandlerThread("camera", android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);
        this.thread.start();
        this.handler = new Handler(thread.getLooper());
        handler.postDelayed(this::watchdog, 5000);
    }

    boolean isStreaming() {
        return streaming;
    }

    long lastFrameAgeMs() {
        return lastFrameMs == 0 ? -1 : System.currentTimeMillis() - lastFrameMs;
    }

    String lastError() {
        return lastError;
    }

    /** How many times the camera had to be reopened because of an error or disconnect. */
    int failCount() {
        return failCount;
    }

    /** (Re)opens the camera with the given settings. */
    void open(CameraCaps caps, StreamSettings settings) {
        handler.post(() -> {
            closeInternal();
            this.caps = caps;
            this.settings = settings.copy();
            this.wanted = true;
            this.retry = 0;
            openInternal();
        });
    }

    /** Applies live camera controls (zoom, exposure, focus, ...) without reopening. */
    void update(StreamSettings s) {
        handler.post(() -> {
            if (!wanted) return;
            settings = s.copy();
            applyRepeating();
        });
    }

    void close() {
        final CountDownLatch done = new CountDownLatch(1);
        handler.post(() -> {
            wanted = false;
            closeInternal();
            done.countDown();
        });
        try {
            done.await(3, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }
    }

    void release() {
        close();
        thread.quitSafely();
    }

    // ------------------------------------------------------------------ handler thread

    @SuppressLint("MissingPermission")
    private void openInternal() {
        if (!wanted || caps == null) return;
        try {
            reader = ImageReader.newInstance(settings.width, settings.height, ImageFormat.YUV_420_888, 4);
            reader.setOnImageAvailableListener(r -> {
                Image img = null;
                try {
                    img = r.acquireLatestImage();
                    if (img != null) {
                        lastFrameMs = System.currentTimeMillis();
                        listener.onImage(img);
                    }
                } catch (RuntimeException e) {
                    Log.w(TAG, "frame handling failed", e);
                } finally {
                    if (img != null) img.close();
                }
            }, handler);
            openedAtMs = System.currentTimeMillis();
            lastFrameMs = 0;
            manager.openCamera(caps.id, stateCallback, handler);
        } catch (CameraAccessException | RuntimeException e) {
            fail("openCamera: " + e);
        }
    }

    private final CameraDevice.StateCallback stateCallback = new CameraDevice.StateCallback() {
        @Override
        public void onOpened(CameraDevice camera) {
            if (!wanted) {
                camera.close();
                return;
            }
            device = camera;
            try {
                camera.createCaptureSession(Collections.singletonList(reader.getSurface()), sessionCallback, handler);
            } catch (CameraAccessException | RuntimeException e) {
                fail("createCaptureSession: " + e);
            }
        }

        @Override
        public void onDisconnected(CameraDevice camera) {
            fail("camera disconnected");
        }

        @Override
        public void onError(CameraDevice camera, int error) {
            fail("camera error " + error);
        }

        @Override
        public void onClosed(CameraDevice camera) {
            // nothing to do; closeInternal() handles the rest
        }
    };

    private final CameraCaptureSession.StateCallback sessionCallback = new CameraCaptureSession.StateCallback() {
        @Override
        public void onConfigured(CameraCaptureSession s) {
            if (!wanted || device == null) {
                s.close();
                return;
            }
            session = s;
            applyRepeating();
        }

        @Override
        public void onConfigureFailed(CameraCaptureSession s) {
            fail("session configuration failed");
        }
    };

    private void applyRepeating() {
        if (session == null || device == null || reader == null) return;
        try {
            CaptureRequest.Builder b;
            try {
                b = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
            } catch (CameraAccessException | IllegalArgumentException e) {
                b = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            }
            b.addTarget(reader.getSurface());
            applyControls(b);
            session.setRepeatingRequest(b.build(), null, handler);
            streaming = true;
            retry = 0;
            lastError = "";
        } catch (CameraAccessException | RuntimeException e) {
            fail("setRepeatingRequest: " + e);
        }
    }

    private void applyControls(CaptureRequest.Builder b) {
        CameraCaps c = caps;
        StreamSettings s = settings;
        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
        b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);

        int[] range = c.fpsRangeFor(s.fps);
        b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, new android.util.Range<>(range[0], range[1]));

        if (c.evMin != 0 || c.evMax != 0) b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, s.exposure);
        if (c.afModes.length > 0) b.set(CaptureRequest.CONTROL_AF_MODE, s.afMode);
        if (c.awbModes.length > 0) b.set(CaptureRequest.CONTROL_AWB_MODE, s.awbMode);
        if (c.effectModes.length > 1) b.set(CaptureRequest.CONTROL_EFFECT_MODE, s.effect);
        if (c.antibandingModes.length > 0) b.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, s.antibanding);
        if (c.aeLockAvailable) b.set(CaptureRequest.CONTROL_AE_LOCK, s.aeLock);
        if (c.awbLockAvailable) b.set(CaptureRequest.CONTROL_AWB_LOCK, s.awbLock);
        if (c.flash) b.set(CaptureRequest.FLASH_MODE, s.torch ? CaptureRequest.FLASH_MODE_TORCH
                : CaptureRequest.FLASH_MODE_OFF);
        if (c.supportsStabilization) {
            b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, s.stabilization
                    ? CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
                    : CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
        }
        if (s.afMode == CaptureRequest.CONTROL_AF_MODE_OFF && c.minFocusDistance > 0) {
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, s.focusDistance);
        }
        if (s.zoom > 1.01f) {
            Rect a = c.activeArray;
            int cw = (int) (a.width() / s.zoom) & ~1;
            int ch = (int) (a.height() / s.zoom) & ~1;
            int left = a.left + (a.width() - cw) / 2;
            int top = a.top + (a.height() - ch) / 2;
            b.set(CaptureRequest.SCALER_CROP_REGION, new Rect(left, top, left + cw, top + ch));
        }
    }

    private void fail(String why) {
        failCount++;
        Log.w(TAG, why, null);
        lastError = why;
        closeInternal();
        if (!wanted) return;
        long delay = Math.min(10000, 1000L << Math.min(retry, 4));
        retry++;
        handler.postDelayed(() -> {
            if (wanted && device == null) openInternal();
        }, delay);
    }

    private void closeInternal() {
        streaming = false;
        try {
            if (session != null) session.close();
        } catch (RuntimeException ignored) {
        }
        session = null;
        try {
            if (device != null) device.close();
        } catch (RuntimeException ignored) {
        }
        device = null;
        if (reader != null) {
            try {
                reader.setOnImageAvailableListener(null, null);
                reader.close();
            } catch (RuntimeException ignored) {
            }
            reader = null;
        }
    }

    /** Reopens the camera if it silently stopped delivering frames. */
    private void watchdog() {
        try {
            if (wanted && device != null && streaming) {
                long now = System.currentTimeMillis();
                long ref = lastFrameMs != 0 ? lastFrameMs : openedAtMs;
                if (now - ref > 10000) fail("no frames for 10 s");
            }
        } finally {
            handler.postDelayed(this::watchdog, 5000);
        }
    }
}
