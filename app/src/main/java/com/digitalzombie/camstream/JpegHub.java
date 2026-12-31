package com.digitalzombie.camstream;

/** Holds the latest JPEG frame and wakes up MJPEG / snapshot consumers. */
final class JpegHub {
    static final class Frame {
        final byte[] data;
        final long seq;
        final long timeMs;

        Frame(byte[] data, long seq, long timeMs) {
            this.data = data;
            this.seq = seq;
            this.timeMs = timeMs;
        }
    }

    private Frame latest;
    private long seqCounter; // never reset: connected clients track the last sequence number they saw
    private int clients;
    private volatile long snapshotUntil;

    synchronized void publish(byte[] jpeg) {
        latest = new Frame(jpeg, ++seqCounter, System.currentTimeMillis());
        notifyAll();
    }

    synchronized void clientConnected() {
        clients++;
    }

    synchronized void clientDisconnected() {
        clients--;
    }

    synchronized int clientCount() {
        return clients;
    }

    /** True if somebody needs JPEG frames right now (stream clients or a pending snapshot). */
    boolean wantsFrames() {
        return clientCount() > 0 || System.currentTimeMillis() < snapshotUntil;
    }

    /** Waits for a frame newer than {@code afterSeq}; returns null on timeout. */
    synchronized Frame awaitNext(long afterSeq, long timeoutMs) throws InterruptedException {
        long end = System.currentTimeMillis() + timeoutMs;
        while (latest == null || latest.seq <= afterSeq) {
            long left = end - System.currentTimeMillis();
            if (left <= 0) return null;
            wait(left);
        }
        return latest;
    }

    /** Returns a frame captured after this call (switching the JPEG path on if necessary). */
    Frame snapshot(long timeoutMs) throws InterruptedException {
        long start = System.currentTimeMillis();
        snapshotUntil = start + timeoutMs + 500;
        long end = start + timeoutMs;
        synchronized (this) {
            while (latest == null || latest.timeMs < start) {
                long left = end - System.currentTimeMillis();
                if (left <= 0) return null;
                wait(left);
            }
            return latest;
        }
    }

    synchronized void reset() {
        latest = null;
    }
}
