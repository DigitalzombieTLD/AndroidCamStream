package com.digitalzombie.camstream;

/**
 * Runs a job on its own thread with a single-slot mailbox: a new frame is only accepted while the
 * previous one has finished, otherwise it is dropped (the stream keeps up in real time instead of lagging).
 */
final class FrameWorker {
    interface Job {
        void run(byte[] nv21, int width, int height, long ptsUs) throws Exception;
    }

    private final Job job;
    private final int priority;
    private final Thread thread;
    private final Object lock = new Object();
    private byte[] buf = new byte[0];
    private int w;
    private int h;
    private long ptsUs;
    private boolean busy;
    private boolean pending;
    private volatile boolean stopped;
    private volatile long dropped;
    private volatile long processed;

    FrameWorker(String name, int priority, Job job) {
        this.job = job;
        this.priority = priority;
        this.thread = new Thread(this::loop, name);
        this.thread.setDaemon(true);
        this.thread.start();
    }

    long dropped() {
        return dropped;
    }

    long processed() {
        return processed;
    }

    /** Copies the frame into the mailbox. Returns false if the worker is still busy (frame dropped). */
    boolean offer(byte[] src, int width, int height, long pts) {
        synchronized (lock) {
            if (busy || stopped) {
                dropped++;
                return false;
            }
            busy = true;
        }
        int size = width * height * 3 / 2;
        if (buf.length < size) buf = new byte[size];
        System.arraycopy(src, 0, buf, 0, size);
        synchronized (lock) {
            w = width;
            h = height;
            ptsUs = pts;
            pending = true;
            lock.notifyAll();
        }
        return true;
    }

    void stop() {
        stopped = true;
        synchronized (lock) {
            lock.notifyAll();
        }
        thread.interrupt();
    }

    private void loop() {
        try {
            android.os.Process.setThreadPriority(priority);
        } catch (Throwable ignored) {
        }
        while (!stopped) {
            try {
                synchronized (lock) {
                    while (!pending && !stopped) lock.wait();
                    if (stopped) return;
                }
                job.run(buf, w, h, ptsUs);
                processed++;
            } catch (InterruptedException e) {
                return;
            } catch (Throwable t) {
                Log.w("FrameWorker", "job failed", t);
            } finally {
                synchronized (lock) {
                    pending = false;
                    busy = false;
                }
            }
        }
    }
}
