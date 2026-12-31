package com.digitalzombie.camstream;

import java.util.ArrayList;
import java.util.List;

/**
 * Keeps the most recent encoded video/audio samples so a motion clip can start a few seconds BEFORE the
 * trigger. Video can only start on a key frame, so trimming never drops the key frame that covers the window.
 */
final class EncodedRing {
    static final class Sample {
        final boolean video;
        final boolean key;
        final long ptsUs;
        final byte[] data;

        Sample(boolean video, boolean key, long ptsUs, byte[] data) {
            this.video = video;
            this.key = key;
            this.ptsUs = ptsUs;
            this.data = data;
        }
    }

    private final ArrayList<Sample> samples = new ArrayList<>();
    private volatile long retainUs;
    private int audioAdds;

    EncodedRing(long retainUs) {
        this.retainUs = retainUs;
    }

    synchronized void setRetainUs(long retainUs) {
        this.retainUs = retainUs;
    }

    synchronized void addVideo(byte[] d, int off, int len, long ptsUs, boolean key) {
        samples.add(new Sample(true, key, ptsUs, java.util.Arrays.copyOfRange(d, off, off + len)));
        trim(ptsUs - retainUs);
    }

    synchronized void addAudio(byte[] d, int off, int len, long ptsUs) {
        samples.add(new Sample(false, false, ptsUs, java.util.Arrays.copyOfRange(d, off, off + len)));
        // audio keeps flowing even if video stops, so bound it by time on its own (every 64th sample, O(n))
        if (++audioAdds % 64 == 0) {
            final long cutoff = ptsUs - retainUs - 3_000_000L;
            samples.removeIf(x -> !x.video && x.ptsUs < cutoff);
        }
    }

    synchronized void clear() {
        samples.clear();
    }

    /** Drops everything before the newest key frame that is not newer than {@code cutoffUs}. */
    private void trim(long cutoffUs) {
        int keep = -1;
        for (int i = 0; i < samples.size(); i++) {
            Sample s = samples.get(i);
            if (s.video && s.key && s.ptsUs <= cutoffUs) keep = i;
        }
        if (keep > 0) samples.subList(0, keep).clear();
        // audio older than the first video sample is useless
        long firstVideo = Long.MAX_VALUE;
        for (Sample s : samples) if (s.video) { firstVideo = s.ptsUs; break; }
        int drop = 0;
        while (drop < samples.size() && !samples.get(drop).video && samples.get(drop).ptsUs < firstVideo) drop++;
        if (drop > 0) samples.subList(0, drop).clear();
    }

    /**
     * Samples for a clip that should include {@code preRollUs} before {@code triggerPtsUs}: from the newest key
     * frame at or before the start of the window (or the oldest key frame we have). Empty if no key frame yet.
     */
    synchronized List<Sample> snapshotFrom(long triggerPtsUs, long preRollUs) {
        long want = triggerPtsUs - preRollUs;
        int start = -1;
        for (int i = 0; i < samples.size(); i++) {
            Sample s = samples.get(i);
            if (!s.video || !s.key) continue;
            if (start < 0 || s.ptsUs <= want) start = i; // first key frame, then the latest one not after the window
        }
        List<Sample> out = new ArrayList<>();
        if (start < 0) return out;
        long firstVideoPts = samples.get(start).ptsUs;
        for (int i = start; i < samples.size(); i++) {
            Sample s = samples.get(i);
            if (s.video || s.ptsUs >= firstVideoPts) out.add(s);
        }
        return out;
    }
}
