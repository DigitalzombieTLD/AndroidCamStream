package com.digitalzombie.camstream;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;

/** Encodes timelapse frames to an H.264 MP4 as they arrive (one cheap encode per interval). */
final class TimelapseVideoWriter {
    private final File file;
    private final File partFile;
    private final int width;
    private final int height;
    private final int fps;
    private MediaCodec codec;
    private MediaMuxer muxer;
    private int track = -1;
    private boolean muxerStarted;
    private long frameIndex;
    private boolean flexibleInput = true;
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

    TimelapseVideoWriter(File file, int width, int height, int fps) {
        this.file = file;
        this.partFile = new File(file.getParentFile(), file.getName() + ".part");
        this.width = width;
        this.height = height;
        this.fps = fps;
    }

    void start() throws IOException {
        MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        f.setInteger(MediaFormat.KEY_BIT_RATE, Math.max(2_000_000, width * height * 6));
        f.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        try {
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();
            muxer = new MediaMuxer(partFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        } catch (RuntimeException | IOException e) {
            release();
            throw e;
        }
    }

    void addFrame(byte[] nv21) {
        long deadline = System.currentTimeMillis() + 3000;
        int idx;
        while ((idx = codec.dequeueInputBuffer(0)) < 0) {
            drain(false);
            if (System.currentTimeMillis() > deadline) return; // encoder stuck: drop this frame
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        if (!H264Encoder.fillInput(codec, idx, nv21, width, height, flexibleInput)) flexibleInput = false;
        long ptsUs = frameIndex++ * 1_000_000L / fps;
        codec.queueInputBuffer(idx, 0, width * height * 3 / 2, ptsUs, 0);
        drain(false);
    }

    /** Flushes the encoder and finalises the MP4 file. */
    void finish() {
        try {
            if (codec != null && frameIndex > 0) {
                long deadline = System.currentTimeMillis() + 5000;
                int idx;
                while ((idx = codec.dequeueInputBuffer(10000)) < 0 && System.currentTimeMillis() < deadline) {
                    drain(false);
                }
                if (idx >= 0) {
                    codec.queueInputBuffer(idx, 0, 0, frameIndex * 1_000_000L / fps,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                    drain(true);
                }
            }
        } catch (RuntimeException e) {
            Log.w("TimelapseVideo", "flush failed", e);
        } finally {
            boolean ok = release();
            // an MP4 is only playable once the muxer wrote its index; until then it stays a ".part" file
            if (ok && frameIndex > 0) partFile.renameTo(file);
        }
    }

    private void drain(boolean untilEos) {
        long deadline = System.currentTimeMillis() + 5000;
        while (true) {
            int idx = codec.dequeueOutputBuffer(info, untilEos ? 20000 : 0);
            if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!untilEos || System.currentTimeMillis() > deadline) return;
            } else if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                track = muxer.addTrack(codec.getOutputFormat());
                muxer.start();
                muxerStarted = true;
            } else if (idx >= 0) {
                ByteBuffer out = codec.getOutputBuffer(idx);
                boolean config = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                if (out != null && info.size > 0 && !config && muxerStarted) {
                    out.position(info.offset);
                    out.limit(info.offset + info.size);
                    muxer.writeSampleData(track, out, info);
                }
                codec.releaseOutputBuffer(idx, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return;
            }
        }
    }

    /** @return true if the muxer was finalised cleanly */
    private boolean release() {
        boolean ok = true;
        try {
            if (codec != null) {
                codec.stop();
                codec.release();
            }
        } catch (RuntimeException ignored) {
        }
        codec = null;
        try {
            if (muxer != null) {
                if (muxerStarted) muxer.stop();
                muxer.release();
            }
        } catch (RuntimeException e) {
            Log.w("TimelapseVideo", "muxer finalise failed", e);
            ok = false;
        }
        muxer = null;
        return ok && muxerStarted;
    }
}
