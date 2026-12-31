package com.digitalzombie.camstream;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;

/** Fans raw PCM16 chunks out to the HTTP audio (WAV) clients. */
final class AudioHub {
    final int sampleRate;
    final int channels;
    private final CopyOnWriteArrayList<BlockingQueue<byte[]>> subscribers = new CopyOnWriteArrayList<>();

    AudioHub(int sampleRate, int channels) {
        this.sampleRate = sampleRate;
        this.channels = channels;
    }

    BlockingQueue<byte[]> subscribe() {
        BlockingQueue<byte[]> q = new LinkedBlockingQueue<>(64);
        subscribers.add(q);
        return q;
    }

    void unsubscribe(BlockingQueue<byte[]> q) {
        subscribers.remove(q);
    }

    boolean hasSubscribers() {
        return !subscribers.isEmpty();
    }

    int subscriberCount() {
        return subscribers.size();
    }

    void publish(byte[] buf, int len) {
        if (subscribers.isEmpty()) return;
        byte[] copy = new byte[len];
        System.arraycopy(buf, 0, copy, 0, len);
        for (BlockingQueue<byte[]> q : subscribers) {
            if (!q.offer(copy)) {
                q.poll(); // slow client: drop the oldest chunk
                q.offer(copy);
            }
        }
    }
}
