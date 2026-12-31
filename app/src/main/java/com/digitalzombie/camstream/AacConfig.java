package com.digitalzombie.camstream;

import java.util.Locale;

/** AAC-LC AudioSpecificConfig helper. */
final class AacConfig {
    private static final int[] RATES = {
            96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350
    };

    private AacConfig() {}

    static int sampleRateIndex(int rate) {
        for (int i = 0; i < RATES.length; i++) if (RATES[i] == rate) return i;
        throw new IllegalArgumentException("Unsupported AAC sample rate " + rate);
    }

    /** Two-byte AudioSpecificConfig as lowercase hex, as used in the SDP "config=" attribute. */
    static String hex(int sampleRate, int channels) {
        int v = (2 << 11) | (sampleRateIndex(sampleRate) << 7) | (channels << 3);
        return String.format(Locale.US, "%04x", v);
    }
}
