package com.digitalzombie.camstream;

import android.content.Context;
import android.media.Image;

import java.util.Collections;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Runs a second camera next to the streamed one, only for motion detection and recordings (no stream,
 * no viewers). Uses a modest resolution to keep the load low.
 */
final class SecondaryCapture implements CameraController.Listener {
    private static final String TAG = "SecondaryCapture";

    private final Context context;
    private final CameraCaps cam;
    private final BooleanSupplier hasAudio;
    private final MotionEngine engine;
    private final YuvUtil yuv = new YuvUtil();
    private CameraController camera;
    private volatile H264Encoder encoder;
    private byte[] buf = new byte[0];
    private int width;
    private int height;
    private int fps;

    SecondaryCapture(Context context, CameraCaps cam, MotionLog log, MotionStore store,
                     TimelapseRecorder.StoreProvider timelapseStore, Supplier<TimelapseConfig> timelapseDefaults,
                     Supplier<String> title, BooleanSupplier hasAudio) {
        this.context = context.getApplicationContext();
        this.cam = cam;
        this.hasAudio = hasAudio;
        int[] size = cam.defaultSize();
        width = size[0];
        height = size[1];
        fps = cam.nearestFps(width, height, 15);
        String label = cam.facingName() + "_" + cam.id;
        this.engine = new MotionEngine(context, cam.id, label, log, store, new MotionClipRecorder.Source() {
            @Override
            public byte[] sps() {
                H264Encoder e = encoder;
                return e == null ? null : e.sps();
            }

            @Override
            public byte[] pps() {
                H264Encoder e = encoder;
                return e == null ? null : e.pps();
            }

            @Override
            public int width() {
                return width;
            }

            @Override
            public int height() {
                return height;
            }

            @Override
            public boolean hasAudio() {
                return SecondaryCapture.this.hasAudio.getAsBoolean();
            }

            @Override
            public int audioSampleRate() {
                return AudioCapture.SAMPLE_RATE;
            }

            @Override
            public int audioChannels() {
                return AudioCapture.CHANNELS;
            }
        }, timelapseStore, timelapseDefaults, title);
    }

    MotionEngine engine() {
        return engine;
    }

    void start() {
        StreamSettings s = new StreamSettings();
        s.cameraId = cam.id;
        s.width = width;
        s.height = height;
        s.fps = fps;
        s.sanitize(Collections.singletonList(cam));
        camera = new CameraController(context, this);
        camera.open(cam, s);
    }

    boolean isStreaming() {
        return camera != null && camera.isStreaming();
    }

    String lastError() {
        return camera == null ? "" : camera.lastError();
    }

    int failCount() {
        return camera == null ? 0 : camera.failCount();
    }

    void stop() {
        if (camera != null) camera.release();
        camera = null;
        H264Encoder e = encoder;
        encoder = null;
        if (e != null) e.stop();
        engine.shutdown();
    }

    @Override
    public void onImage(Image image) {
        engine.analyze(image);
        boolean needVideo = engine.needsEncoder();
        boolean needTimelapse = engine.timelapse().due();
        if (!needVideo && encoder != null && !engine.isClipRecording()) {
            H264Encoder idle = encoder; // clips are off: give the hardware encoder back
            encoder = null;
            idle.stop();
        }
        if (!needVideo && !needTimelapse) return;

        int w = image.getWidth();
        int h = image.getHeight();
        int size = w * h * 3 / 2;
        if (buf.length < size) buf = new byte[size];
        yuv.toNv21(image, buf);
        long ptsUs = System.nanoTime() / 1000;
        if (needTimelapse) engine.timelapse().offer(buf, w, h);
        if (needVideo) {
            H264Encoder e = encoder;
            if (e == null) {
                width = w;
                height = h;
                try {
                    e = new H264Encoder(w, h, fps, 2500, (d, o, l, pts, key) -> engine.onVideo(d, o, l, pts, key));
                    e.start();
                    encoder = e;
                } catch (Exception ex) {
                    Log.w(TAG, "clip encoder unavailable", ex);
                    return;
                }
            }
            e.encode(buf, ptsUs);
        }
    }
}
