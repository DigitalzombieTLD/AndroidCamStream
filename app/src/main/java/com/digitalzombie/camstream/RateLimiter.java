package com.digitalzombie.camstream;

import java.util.ArrayDeque;

/** Sliding-window limit: at most {@code maxCount} events per {@code windowMs} (maxCount 0 = unlimited). */
final class RateLimiter {
    private final ArrayDeque<Long> times = new ArrayDeque<>();
    private int maxCount;
    private long windowMs;

    RateLimiter(int maxCount, long windowMs) {
        configure(maxCount, windowMs);
    }

    synchronized void configure(int maxCount, long windowMs) {
        this.maxCount = maxCount;
        this.windowMs = windowMs;
    }

    /** Records an event and returns true if it is allowed. */
    synchronized boolean tryAcquire(long nowMs) {
        if (maxCount <= 0) return true;
        while (!times.isEmpty() && nowMs - times.peekFirst() >= windowMs) times.pollFirst();
        if (times.size() >= maxCount) return false;
        times.addLast(nowMs);
        return true;
    }

    /** Events used in the current window (for status display). */
    synchronized int used(long nowMs) {
        while (!times.isEmpty() && nowMs - times.peekFirst() >= windowMs) times.pollFirst();
        return times.size();
    }
}
