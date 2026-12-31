package com.digitalzombie.camstream;

import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.media.Image;

import java.io.ByteArrayOutputStream;

/**
 * Camera frame -> NV21 -> (rotate / mirror / overlay) -> JPEG and H.264 consumers.
 * Conversion happens once on the camera thread; JPEG compression and H.264 encoding run on their
 * own threads so they overlap on multi-core phones.
 */
final class FramePipeline {
    private final JpegHub jpegHub;
    private final H264Encoder encoder; // null if H.264 is unavailable
    private final RtspServer rtsp;
    private final TimelapseRecorder timelapse; // may be null
    private final MotionEngine motion; // may be null
    private final YuvUtil yuv = new YuvUtil();
    private final Overlay overlay = new Overlay();
    private final FrameWorker jpegWorker;
    private final FrameWorker videoWorker;
    private final ByteArrayOutputStream jpegOut = new ByteArrayOutputStream(256 * 1024);

    private byte[] bufA = new byte[0];
    private byte[] bufB = new byte[0];
    private volatile StreamSettings settings;
    private volatile int outWidth;
    private volatile int outHeight;
    private volatile long framesIn;

    // fps measurement
    private long fpsWindowStart = System.currentTimeMillis();
    private int fpsWindowCount;
    private volatile float measuredFps;

    FramePipeline(JpegHub jpegHub, H264Encoder encoder, RtspServer rtsp, TimelapseRecorder timelapse,
                  MotionEngine motion, StreamSettings settings) {
        this.jpegHub = jpegHub;
        this.encoder = encoder;
        this.rtsp = rtsp;
        this.timelapse = timelapse;
        this.motion = motion;
        this.settings = settings;
        this.jpegWorker = new FrameWorker("jpeg-worker", android.os.Process.THREAD_PRIORITY_VIDEO, this::compressJpeg);
        this.videoWorker = new FrameWorker("video-worker", android.os.Process.THREAD_PRIORITY_VIDEO,
                (nv21, w, h, pts) -> {
                    // a settings change can leave a frame of the old size in flight
                    if (encoder.matches(w, h)) encoder.encode(nv21, pts);
                });
    }

    void updateSettings(StreamSettings s) {
        settings = s;
    }

    float measuredFps() {
        return measuredFps;
    }

    int outWidth() {
        return outWidth;
    }

    int outHeight() {
        return outHeight;
    }

    long droppedJpeg() {
        return jpegWorker.dropped();
    }

    long droppedVideo() {
        return videoWorker.dropped();
    }

    void stop() {
        jpegWorker.stop();
        videoWorker.stop();
    }

    /** Called on the camera thread for each frame. */
    void onImage(Image image) {
        framesIn++;
        updateFps();
        if (motion != null) motion.analyze(image); // cheap: looks at the luma plane only, at most 5 times a second
        boolean streaming = settings.streaming;
        boolean needJpeg = streaming && jpegHub.wantsFrames();
        boolean needVideo = encoder != null
                && ((streaming && (rtsp.wantsVideo() || !encoder.hasConfig())) || (motion != null && motion.needsEncoder()));
        boolean needTimelapse = timelapse != null && timelapse.due();
        boolean needMotionTimelapse = motion != null && motion.timelapse().due();
        if (!needJpeg && !needVideo && !needTimelapse && !needMotionTimelapse) return;

        StreamSettings s = settings;
        int w = image.getWidth();
        int h = image.getHeight();
        int size = w * h * 3 / 2;
        if (bufA.length < size) {
            bufA = new byte[size];
            bufB = new byte[size];
        }
        yuv.toNv21(image, bufA);
        long ptsUs = System.nanoTime() / 1000;

        byte[] frame = bufA;
        int ow = w;
        int oh = h;
        if (s.rotation != 0 || s.mirror) {
            YuvUtil.rotate(bufA, w, h, s.rotation, s.mirror, bufB);
            frame = bufB;
            if (s.rotation == 90 || s.rotation == 270) {
                ow = h;
                oh = w;
            }
        }
        outWidth = ow;
        outHeight = oh;
        // the timelapse copies the frame first: it has its own overlay, not the stream's
        if (needTimelapse) timelapse.offer(frame, ow, oh);
        if (needMotionTimelapse) motion.timelapse().offer(frame, ow, oh);
        overlay.apply(frame, ow, oh, s.overlayText, s.overlayStyle());

        if (needJpeg) jpegWorker.offer(frame, ow, oh, ptsUs);
        if (needVideo) videoWorker.offer(frame, ow, oh, ptsUs);
    }

    private void compressJpeg(byte[] nv21, int w, int h, long ptsUs) {
        jpegOut.reset();
        new YuvImage(nv21, ImageFormat.NV21, w, h, null)
                .compressToJpeg(new Rect(0, 0, w, h), settings.jpegQuality, jpegOut);
        jpegHub.publish(jpegOut.toByteArray());
    }

    private void updateFps() {
        fpsWindowCount++;
        long now = System.currentTimeMillis();
        if (now - fpsWindowStart >= 2000) {
            measuredFps = fpsWindowCount * 1000f / (now - fpsWindowStart);
            fpsWindowStart = now;
            fpsWindowCount = 0;
        }
    }
}
