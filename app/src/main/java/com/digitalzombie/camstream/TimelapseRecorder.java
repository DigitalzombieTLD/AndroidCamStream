package com.digitalzombie.camstream;

import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Date;
import java.util.Locale;

/**
 * Takes one frame every N seconds and stores it as JPEG and/or in an MP4. Every start creates a new session
 * folder. Runs independently of viewers; frames come from the camera pipeline while the service is running.
 */
final class TimelapseRecorder {
    private static final long MIN_FREE_BYTES = 300L * 1024 * 1024;

    private final StoreProvider storeProvider;
    private final Object lock = new Object(); // guards session state between worker thread and control calls

    interface StoreProvider {
        TimelapseStore get();
    }

    private volatile boolean active;
    private volatile long nextDueNs;
    private volatile String lastError = "";
    private volatile String sessionName = "";
    private volatile long frames;
    private volatile long startedMs;
    private TimelapseConfig config = new TimelapseConfig();
    private FrameWorker worker;
    private volatile long pendingWallMs;
    private volatile long bytes;
    private String prefix = "";

    // session state (worker thread, under lock)
    private File sessionDir;
    private int sessionW;
    private int sessionH;
    private boolean sessionImages;
    private boolean sessionVideo;
    private int sessionFps;
    private TimelapseVideoWriter video;
    private final Overlay textOverlay = new Overlay();
    private final Overlay timeOverlay = new Overlay(); // separate instance: each caches its own rendered mask
    private final ByteArrayOutputStream jpegOut = new ByteArrayOutputStream(512 * 1024);

    TimelapseRecorder(StoreProvider storeProvider) {
        this.storeProvider = storeProvider;
    }

    /** Applies changed settings to a running session (interval, overlay, JPEG options take effect immediately). */
    void updateConfig(TimelapseConfig cfg) {
        synchronized (lock) {
            config = cfg.copy();
        }
    }

    boolean isActive() {
        return active;
    }

    void start(TimelapseConfig cfg) {
        start(cfg, "");
    }

    /** @param sessionPrefix prepended to the session folder name (e.g. "motion_back_") */
    void start(TimelapseConfig cfg, String sessionPrefix) {
        synchronized (lock) {
            if (active) return;
            if (worker != null) { // left over from a session that stopped itself
                worker.stop();
                worker = null;
            }
            finishSession();
            prefix = sessionPrefix == null ? "" : sessionPrefix;
            bytes = 0;
            config = cfg.copy();
            lastError = "";
            frames = 0;
            sessionName = "";
            startedMs = System.currentTimeMillis();
            nextDueNs = 0;
            worker = new FrameWorker("timelapse", android.os.Process.THREAD_PRIORITY_BACKGROUND, this::writeFrame);
            active = true;
        }
    }

    void stop() {
        FrameWorker w;
        synchronized (lock) {
            active = false;
            w = worker;
            worker = null;
        }
        if (w != null) w.stop();
        synchronized (lock) { // waits for a frame that is still being written
            finishSession();
        }
    }

    /** True if the pipeline should hand over a frame now. */
    boolean due() {
        return active && System.nanoTime() >= nextDueNs;
    }

    /** Called on the camera thread with a frame that has no stream overlay. */
    void offer(byte[] nv21, int w, int h) {
        FrameWorker fw = worker;
        if (!active || fw == null) return;
        long now = System.nanoTime();
        pendingWallMs = System.currentTimeMillis();
        if (fw.offer(nv21, w, h, now / 1000)) {
            long interval = config.intervalSec * 1_000_000_000L;
            nextDueNs = nextDueNs == 0 ? now + interval : nextDueNs + interval;
            if (nextDueNs < now) nextDueNs = now + interval; // we fell behind: do not burst
        }
    }

    private void writeFrame(byte[] nv21, int w, int h, long ptsUs) {
        synchronized (lock) {
            if (!active) return;
            TimelapseConfig cfg = config;
            try {
                TimelapseStore store = storeProvider.get();
                if (store.freeBytes() < MIN_FREE_BYTES) {
                    lastError = "Storage almost full - timelapse stopped";
                    abortSession();
                    return;
                }
                boolean changed = sessionDir != null && (w != sessionW || h != sessionH || cfg.images != sessionImages
                        || cfg.video != sessionVideo || (cfg.video && cfg.videoFps != sessionFps));
                if (sessionDir == null || changed) {
                    // a changed resolution or output type starts a new session (a video needs fixed dimensions)
                    finishSession();
                    sessionImages = cfg.images;
                    sessionVideo = cfg.video;
                    sessionFps = cfg.videoFps;
                    sessionDir = store.createSession(new Date(), prefix);
                    sessionName = sessionDir.getName();
                    sessionW = w;
                    sessionH = h;
                    frames = 0;
                    bytes = 0;
                    if (cfg.video) {
                        video = new TimelapseVideoWriter(new File(sessionDir, TimelapseStore.VIDEO_FILE), w, h,
                                cfg.videoFps);
                        try {
                            video.start();
                        } catch (IOException | RuntimeException e) {
                            Log.w("Timelapse", "video disabled", e);
                            lastError = "Video encoding unavailable: " + e.getMessage();
                            video = null;
                            if (!cfg.images) {
                                abortSession();
                                return;
                            }
                        }
                    }
                }

                textOverlay.apply(nv21, w, h, cfg.customText(), cfg.overlayStyle());
                timeOverlay.apply(nv21, w, h, cfg.timeTextFor(new Date(pendingWallMs)), cfg.timeStyle());

                long index = frames + 1;
                if (cfg.images) {
                    jpegOut.reset();
                    new YuvImage(nv21, ImageFormat.NV21, w, h, null)
                            .compressToJpeg(new Rect(0, 0, w, h), cfg.jpegQuality, jpegOut);
                    File f = new File(new File(sessionDir, TimelapseStore.FRAMES_DIR),
                            String.format(Locale.US, "IMG_%06d.jpg", index));
                    try (FileOutputStream o = new FileOutputStream(f)) {
                        jpegOut.writeTo(o);
                    }
                    bytes += jpegOut.size();
                }
                if (video != null) video.addFrame(nv21);
                frames = index;
            } catch (IOException | RuntimeException e) {
                Log.w("Timelapse", "frame failed", e);
                lastError = String.valueOf(e.getMessage());
            }
        }
    }

    /** Stops the recorder from inside its own worker thread (storage full, encoder failure). */
    private void abortSession() {
        active = false;
        FrameWorker w = worker;
        worker = null;
        if (w != null) w.stop();
        finishSession();
    }

    private void finishSession() {
        if (video != null) {
            video.finish();
            video = null;
        }
        sessionDir = null;
    }

    JSONObject statusJson() {
        try {
            long nextIn = 0;
            if (active && nextDueNs != 0) nextIn = Math.max(0, (nextDueNs - System.nanoTime()) / 1_000_000_000L);
            return new JSONObject()
                    .put("active", active)
                    .put("session", sessionName)
                    .put("frames", frames)
                    .put("startedMs", active ? startedMs : 0)
                    .put("nextInSec", nextIn)
                    .put("error", lastError)
                    .put("config", config.toJson());
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    long frameCount() {
        return frames;
    }

    long imageBytes() {
        return bytes;
    }

    String errorMessage() {
        return lastError;
    }

    String activeSessionName() {
        return active ? sessionName : "";
    }
}
