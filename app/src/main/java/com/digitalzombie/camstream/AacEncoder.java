package com.digitalzombie.camstream;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;

import java.io.IOException;
import java.nio.ByteBuffer;

/** AAC-LC encoder for the RTSP audio track. */
final class AacEncoder {
    interface Output {
        void onFrame(byte[] data, int off, int len, long ptsUs);
    }

    private static final String TAG = "AacEncoder";

    private final int sampleRate;
    private final int channels;
    private final int bitrate;
    private final Output output;
    private MediaCodec codec;
    private Thread drainThread;
    private volatile boolean running;
    private byte[] outBuf = new byte[8192];

    AacEncoder(int sampleRate, int channels, int bitrate, Output output) {
        this.sampleRate = sampleRate;
        this.channels = channels;
        this.bitrate = bitrate;
        this.output = output;
    }

    void start() throws IOException {
        MediaFormat f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels);
        f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);
        MediaCodec c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        try {
            c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            c.start();
        } catch (RuntimeException e) {
            c.release();
            throw e;
        }
        codec = c;
        running = true;
        drainThread = new Thread(this::drainLoop, "aac-drain");
        drainThread.setDaemon(true);
        drainThread.start();
    }

    void encode(byte[] pcm, int len, long ptsUs) {
        MediaCodec c = codec;
        if (c == null || !running) return;
        try {
            int off = 0;
            while (off < len && running) {
                int idx = c.dequeueInputBuffer(20000);
                if (idx < 0) return;
                ByteBuffer b = c.getInputBuffer(idx);
                b.clear();
                int n = Math.min(b.remaining(), len - off);
                b.put(pcm, off, n);
                long t = ptsUs + (long) (off / (2 * channels)) * 1000000L / sampleRate;
                c.queueInputBuffer(idx, 0, n, t, 0);
                off += n;
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "encode failed", e);
        }
    }

    private void drainLoop() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (running) {
            try {
                int idx = codec.dequeueOutputBuffer(info, 50000);
                if (idx >= 0) {
                    ByteBuffer b = codec.getOutputBuffer(idx);
                    if (b != null && info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        if (outBuf.length < info.size) outBuf = new byte[info.size * 2];
                        b.position(info.offset);
                        b.limit(info.offset + info.size);
                        b.get(outBuf, 0, info.size);
                        output.onFrame(outBuf, 0, info.size, info.presentationTimeUs);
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

    void stop() {
        running = false;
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
