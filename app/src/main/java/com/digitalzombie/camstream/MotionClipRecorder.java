package com.digitalzombie.camstream;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.List;

/**
 * Writes motion clips (H.264 + optional AAC) into an MP4 using the already encoded samples, including a few
 * seconds from BEFORE the trigger. No extra encoding work: it only remuxes what the encoders produce.
 */
final class MotionClipRecorder {
    interface Source {
        byte[] sps();

        byte[] pps();

        int width();

        int height();

        boolean hasAudio();

        int audioSampleRate();

        int audioChannels();
    }

    interface Listener {
        void onClipFinished(File file, boolean ok);
    }

    private static final String TAG = "MotionClip";

    private final Source source;
    private final EncodedRing ring = new EncodedRing(5_000_000L);
    private final Object lock = new Object();
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

    private MediaMuxer muxer;
    private int videoTrack = -1;
    private int audioTrack = -1;
    private boolean muxerStarted;
    private boolean recording;
    private File file;
    private File partFile;
    private Listener listener;
    private long lastVideoNs;
    private long pendingSinceNs;
    private long startPts;
    private long endPts;
    private long hardEndPts;
    private long extendUs;

    // a clip that was requested before the first key frame arrived
    private boolean pending;
    private File pendingFile;
    private long pendingEnd;
    private long pendingHardEnd;
    private Listener pendingListener;

    MotionClipRecorder(Source source) {
        this.source = source;
    }

    void setPreRollUs(long preRollUs) {
        ring.setRetainUs(preRollUs + 2_000_000L); // a key frame is at most ~1 s older than the window
    }

    boolean isRecording() {
        synchronized (lock) {
            return recording || pending;
        }
    }

    void clearBuffer() {
        ring.clear();
    }

    // ------------------------------------------------------------------ encoder callbacks

    void onVideo(byte[] d, int off, int len, long ptsUs, boolean key) {
        synchronized (lock) {
            lastVideoNs = System.nanoTime();
            if (recording) {
                try {
                    writeSample(videoTrack, d, off, len, ptsUs, key);
                } catch (RuntimeException | IOException e) {
                    Log.w(TAG, "write failed", e);
                    finishLocked(false);
                    return;
                }
                if (ptsUs >= endPts) finishLocked(true);
                return;
            }
            if (pending && key) {
                pending = false;
                try {
                    begin(pendingFile, pendingEnd, pendingHardEnd, pendingListener, ptsUs,
                            java.util.Collections.singletonList(new EncodedRing.Sample(true, true, ptsUs,
                                    java.util.Arrays.copyOfRange(d, off, off + len))));
                } catch (IOException | RuntimeException e) {
                    Log.w(TAG, "clip start failed", e);
                    if (pendingListener != null) pendingListener.onClipFinished(pendingFile, false);
                }
                return;
            }
            // inside the lock: a clip that starts right now must still see this sample
            ring.addVideo(d, off, len, ptsUs, key);
        }
    }

    void onAudio(byte[] d, int off, int len, long ptsUs) {
        synchronized (lock) {
            if (recording && audioTrack >= 0 && ptsUs >= startPts) {
                try {
                    writeSample(audioTrack, d, off, len, ptsUs, false);
                } catch (RuntimeException | IOException e) {
                    Log.w(TAG, "audio write failed", e);
                    finishLocked(false);
                }
                return;
            }
            if (pending) return;
            ring.addAudio(d, off, len, ptsUs);
        }
    }

    /** Finalises a clip whose video feed stopped (config change, encoder stopped), or gives up a pending start. */
    void finishIfStale(long gapNs) {
        synchronized (lock) {
            long now = System.nanoTime();
            if (recording && now - lastVideoNs > gapNs) finishLocked(true);
            if (pending && now - pendingSinceNs > 10_000_000_000L) {
                pending = false;
                if (pendingListener != null) pendingListener.onClipFinished(pendingFile, false);
            }
        }
    }

    // ------------------------------------------------------------------ control

    /**
     * Starts a clip that covers [trigger - preRoll, endPts]. If no key frame is buffered yet it starts at the next
     * one. Returns false if the encoder has no parameter sets yet.
     */
    boolean start(File f, long triggerPtsUs, long preRollUs, long endPtsUs, long hardEndPtsUs, Listener l)
            throws IOException {
        synchronized (lock) {
            if (recording || pending) return false;
            if (source.sps() == null || source.pps() == null) return false;
            List<EncodedRing.Sample> initial = ring.snapshotFrom(triggerPtsUs, preRollUs);
            if (initial.isEmpty()) {
                pending = true;
                pendingSinceNs = System.nanoTime();
                pendingFile = f;
                pendingEnd = endPtsUs;
                pendingHardEnd = hardEndPtsUs;
                pendingListener = l;
                return true;
            }
            begin(f, endPtsUs, hardEndPtsUs, l, initial.get(0).ptsUs, initial);
            return true;
        }
    }

    /** Moves the end of the running clip (motion continues), never beyond the hard limit. */
    void extendTo(long newEndPtsUs) {
        synchronized (lock) {
            if (recording) endPts = Math.min(Math.max(endPts, newEndPtsUs), hardEndPts);
            if (pending) pendingEnd = Math.min(Math.max(pendingEnd, newEndPtsUs), pendingHardEnd);
        }
    }

    void stop() {
        synchronized (lock) {
            pending = false;
            if (recording) finishLocked(true);
        }
    }

    // ------------------------------------------------------------------ internals (lock held)

    private void begin(File f, long end, long hardEnd, Listener l, long firstPts, List<EncodedRing.Sample> initial)
            throws IOException {
        byte[] sps = source.sps();
        byte[] pps = source.pps();
        MediaFormat vf = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, source.width(), source.height());
        vf.setByteBuffer("csd-0", ByteBuffer.wrap(withStartCode(sps)));
        vf.setByteBuffer("csd-1", ByteBuffer.wrap(withStartCode(pps)));
        File part = new File(f.getPath() + ".part"); // only a finished clip gets its real name
        MediaMuxer m = new MediaMuxer(part.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        try {
            videoTrack = m.addTrack(vf);
            audioTrack = -1;
            if (source.hasAudio()) {
                MediaFormat af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC,
                        source.audioSampleRate(), source.audioChannels());
                int asc = Integer.parseInt(AacConfig.hex(source.audioSampleRate(), source.audioChannels()), 16);
                af.setByteBuffer("csd-0", ByteBuffer.wrap(new byte[]{(byte) (asc >> 8), (byte) asc}));
                audioTrack = m.addTrack(af);
            }
            m.start();
        } catch (RuntimeException e) {
            m.release();
            throw e;
        }
        muxer = m;
        muxerStarted = true;
        file = f;
        partFile = part;
        lastVideoNs = System.nanoTime();
        listener = l;
        startPts = firstPts;
        endPts = end;
        hardEndPts = hardEnd;
        recording = true;
        try {
            for (EncodedRing.Sample s : initial) {
                if (s.video) writeSample(videoTrack, s.data, 0, s.data.length, s.ptsUs, s.key);
                else if (audioTrack >= 0) writeSample(audioTrack, s.data, 0, s.data.length, s.ptsUs, false);
            }
        } catch (RuntimeException | IOException e) {
            Log.w(TAG, "pre-roll write failed", e);
            finishLocked(false);
        }
    }

    private void writeSample(int track, byte[] d, int off, int len, long ptsUs, boolean key) throws IOException {
        long t = Math.max(0, ptsUs - startPts);
        info.set(0, len, t, key ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
        muxer.writeSampleData(track, ByteBuffer.wrap(d, off, len), info);
    }

    private void finishLocked(boolean ok) {
        ring.clear(); // the buffered samples are stale now; the next clip starts from fresh ones
        recording = false;
        pending = false;
        boolean good = ok;
        try {
            if (muxer != null) {
                if (muxerStarted) muxer.stop();
                muxer.release();
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "muxer finalise failed", e);
            good = false;
        }
        muxer = null;
        muxerStarted = false;
        File f = file;
        File part = partFile;
        Listener l = listener;
        file = null;
        partFile = null;
        listener = null;
        if (part != null) {
            if (good && !part.renameTo(f)) good = false;
            if (!good) part.delete();
        }
        if (l != null) l.onClipFinished(f, good);
    }

    private static byte[] withStartCode(byte[] nal) {
        byte[] out = new byte[nal.length + 4];
        out[3] = 1;
        System.arraycopy(nal, 0, out, 4, nal.length);
        return out;
    }
}
