package com.digitalzombie.camstream;

import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Bundle;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.List;

/** Hardware H.264 encoder fed with NV21 frames; emits Annex-B access units. */
final class H264Encoder {
    interface Output {
        void onAccessUnit(byte[] data, int off, int len, long ptsUs, boolean keyFrame);
    }

    private static final String TAG = "H264Encoder";

    private final int width;
    private final int height;
    private final int fps;
    private final int bitrateKbps;
    private final Output output;
    private MediaCodec codec;
    private Thread drainThread;
    private volatile boolean running;
    private volatile byte[] sps;
    private volatile byte[] pps;
    private final Object configLock = new Object();
    private long lastPts = -1;
    private byte[] outBuf = new byte[256 * 1024];
    private boolean flexibleInput = true;
    private volatile long framesOut;

    H264Encoder(int width, int height, int fps, int bitrateKbps, Output output) {
        this.width = width;
        this.height = height;
        this.fps = fps;
        this.output = output;
        this.bitrateKbps = bitrateKbps;
    }

    boolean matches(int w, int h) {
        return w == width && h == height;
    }

    long framesOut() {
        return framesOut;
    }

    void start() throws IOException {
        MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        f.setInteger(MediaFormat.KEY_BIT_RATE, bitrateKbps * 1000);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        f.setInteger(MediaFormat.KEY_PRIORITY, 0); // real-time
        f.setInteger(MediaFormat.KEY_OPERATING_RATE, fps);

        MediaCodec c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        try {
            try {
                f.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
                c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            } catch (RuntimeException e) {
                c.reset(); // CBR (or one of the optional keys) rejected: retry with the plain format
                MediaFormat plain = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
                plain.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
                plain.setInteger(MediaFormat.KEY_BIT_RATE, bitrateKbps * 1000);
                plain.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
                plain.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
                c.configure(plain, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            }
            c.start();
        } catch (RuntimeException e) {
            c.release(); // don't leak a hardware codec instance
            throw e;
        }
        codec = c;
        running = true;
        drainThread = new Thread(this::drainLoop, "h264-drain");
        drainThread.setDaemon(true);
        drainThread.start();
    }

    boolean hasConfig() {
        return sps != null && pps != null;
    }

    byte[] sps() {
        return sps;
    }

    byte[] pps() {
        return pps;
    }

    void awaitConfig(long timeoutMs) {
        long end = System.currentTimeMillis() + timeoutMs;
        synchronized (configLock) {
            while (!hasConfig() && running) {
                long left = end - System.currentTimeMillis();
                if (left <= 0) return;
                try {
                    configLock.wait(left);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }
    }

    void requestKeyFrame() {
        MediaCodec c = codec;
        if (c == null) return;
        try {
            Bundle b = new Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            c.setParameters(b);
        } catch (RuntimeException e) {
            Log.w(TAG, "key frame request failed", e);
        }
    }

    void setBitrate(int kbps) {
        MediaCodec c = codec;
        if (c == null) return;
        try {
            Bundle b = new Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, kbps * 1000);
            c.setParameters(b);
        } catch (RuntimeException e) {
            Log.w(TAG, "bitrate change failed", e);
        }
    }

    /** Queues one NV21 frame; the frame is dropped if the encoder has no free input buffer. */
    void encode(byte[] nv21, long ptsUs) {
        MediaCodec c = codec;
        if (c == null || !running) return;
        try {
            int idx = c.dequeueInputBuffer(0);
            if (idx < 0) return;
            if (ptsUs <= lastPts) ptsUs = lastPts + 1;
            lastPts = ptsUs;
            int size = width * height * 3 / 2;
            if (!fillInput(c, idx, nv21, width, height, flexibleInput)) flexibleInput = false;
            c.queueInputBuffer(idx, 0, size, ptsUs, 0);
        } catch (RuntimeException e) {
            Log.w(TAG, "encode failed", e);
        }
    }

    /**
     * Copies an NV21 frame into codec input buffer {@code idx}.
     *
     * @return false if the codec gives no Image access (the semi-planar fallback was used instead)
     */
    static boolean fillInput(MediaCodec c, int idx, byte[] nv21, int w, int h, boolean tryImage) {
        Image img = tryImage ? c.getInputImage(idx) : null;
        if (img != null) {
            fillImage(img, nv21, w, h);
            img.close();
            return true;
        }
        fillSemiPlanar(c.getInputBuffer(idx), nv21, w, h);
        return false;
    }

    private static void fillImage(Image img, byte[] nv21, int w, int h) {
        Image.Plane[] p = img.getPlanes();

        ByteBuffer y = p[0].getBuffer();
        int yRow = p[0].getRowStride();
        if (yRow == w) {
            y.position(0);
            y.put(nv21, 0, w * h);
        } else {
            for (int j = 0; j < h; j++) {
                y.position(j * yRow);
                y.put(nv21, j * w, w);
            }
        }

        ByteBuffer u = p[1].getBuffer();
        ByteBuffer v = p[2].getBuffer();
        int uRow = p[1].getRowStride();
        int vRow = p[2].getRowStride();
        int uPix = p[1].getPixelStride();
        int vPix = p[2].getPixelStride();
        int o = w * h;
        for (int j = 0; j < h / 2; j++) {
            int ui = j * uRow;
            int vi = j * vRow;
            for (int i = 0; i < w / 2; i++) {
                v.put(vi, nv21[o++]);
                u.put(ui, nv21[o++]);
                ui += uPix;
                vi += vPix;
            }
        }
    }

    /** Fallback for codecs without Image access: assume tightly packed NV12. */
    private static void fillSemiPlanar(ByteBuffer buf, byte[] nv21, int w, int h) {
        int ySize = w * h;
        buf.clear();
        buf.put(nv21, 0, ySize);
        for (int i = ySize; i + 1 < ySize * 3 / 2; i += 2) {
            buf.put(nv21[i + 1]);
            buf.put(nv21[i]);
        }
    }

    private void drainLoop() {
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_VIDEO);
        } catch (Throwable ignored) {
        }
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (running) {
            try {
                int idx = codec.dequeueOutputBuffer(info, 50000);
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat fmt = codec.getOutputFormat();
                    if (fmt.containsKey("csd-0")) parseParameterSets(fmt.getByteBuffer("csd-0"));
                    if (fmt.containsKey("csd-1")) parseParameterSets(fmt.getByteBuffer("csd-1"));
                } else if (idx >= 0) {
                    ByteBuffer b = codec.getOutputBuffer(idx);
                    if (b != null && info.size > 0) {
                        if (outBuf.length < info.size) outBuf = new byte[info.size * 2];
                        b.position(info.offset);
                        b.limit(info.offset + info.size);
                        b.get(outBuf, 0, info.size);
                        boolean configOnly = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                        if (configOnly || (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0) {
                            parseParameterSets(ByteBuffer.wrap(outBuf, 0, info.size));
                        }
                        if (!configOnly) {
                            framesOut++;
                            output.onAccessUnit(outBuf, 0, info.size, info.presentationTimeUs,
                                    (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0);
                        }
                    }
                    codec.releaseOutputBuffer(idx, false);
                }
            } catch (IllegalStateException e) {
                if (running) Log.w(TAG, "drain failed", e);
                return;
            } catch (RuntimeException e) {
                Log.w(TAG, "drain error", e);
            }
        }
    }

    private void parseParameterSets(ByteBuffer bb) {
        if (bb == null) return;
        ByteBuffer dup = bb.duplicate();
        byte[] data = new byte[dup.remaining()];
        dup.get(data);
        List<int[]> nals = H264Util.findNals(data, 0, data.length);
        boolean changed = false;
        for (int[] n : nals) {
            int type = data[n[0]] & 0x1F;
            byte[] copy = new byte[n[1]];
            System.arraycopy(data, n[0], copy, 0, n[1]);
            if (type == 7) {
                sps = copy;
                changed = true;
            } else if (type == 8) {
                pps = copy;
                changed = true;
            }
        }
        if (changed && hasConfig()) {
            synchronized (configLock) {
                configLock.notifyAll();
            }
        }
    }

    void stop() {
        running = false;
        synchronized (configLock) {
            configLock.notifyAll();
        }
        MediaCodec c = codec;
        codec = null;
        if (drainThread != null) {
            try {
                drainThread.join(500);
            } catch (InterruptedException ignored) {
            }
        }
        if (c != null) {
            try {
                c.stop();
            } catch (RuntimeException ignored) {
            }
            c.release();
        }
    }
}
