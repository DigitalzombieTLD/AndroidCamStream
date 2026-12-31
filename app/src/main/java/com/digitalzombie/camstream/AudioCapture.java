package com.digitalzombie.camstream;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;

/** Reads 16-bit mono PCM from the microphone on a dedicated thread. */
final class AudioCapture {
    interface Listener {
        /** @param ptsUs capture start of this chunk, System.nanoTime()/1000 domain */
        void onPcm(byte[] pcm, int len, long ptsUs);
    }

    static final int SAMPLE_RATE = 44100;
    static final int CHANNELS = 1;
    static final int CHUNK_SAMPLES = 1024; // one AAC frame

    private static final String TAG = "AudioCapture";

    private final Listener listener;
    private Thread thread;
    private volatile boolean running;
    private AudioRecord record;

    AudioCapture(Listener listener) {
        this.listener = listener;
    }

    void start() {
        int min = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT);
        int bufSize = Math.max(min * 4, CHUNK_SAMPLES * 2 * 16);
        record = new AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, bufSize);
        if (record.getState() != AudioRecord.STATE_INITIALIZED) {
            record.release();
            record = null;
            throw new IllegalStateException("Microphone could not be initialised");
        }
        record.startRecording();
        running = true;
        thread = new Thread(this::loop, "audio-capture");
        thread.setDaemon(true);
        thread.start();
    }

    private void loop() {
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
        } catch (Throwable ignored) {
        }
        byte[] buf = new byte[CHUNK_SAMPLES * 2 * CHANNELS];
        while (running) {
            int off = 0;
            while (off < buf.length && running) {
                int n = record.read(buf, off, buf.length - off);
                if (n < 0) {
                    Log.w(TAG, "read error " + n, null);
                    running = false;
                    return;
                }
                off += n;
            }
            if (off == buf.length) {
                long chunkUs = CHUNK_SAMPLES * 1000000L / SAMPLE_RATE;
                listener.onPcm(buf, off, System.nanoTime() / 1000 - chunkUs);
            }
        }
    }

    boolean isRunning() {
        return running;
    }

    void stop() {
        running = false;
        if (thread != null) {
            try {
                thread.join(1000);
            } catch (InterruptedException ignored) {
            }
        }
        if (record != null) {
            try {
                record.stop();
            } catch (IllegalStateException ignored) {
            }
            record.release();
            record = null;
        }
    }
}
