package com.digitalzombie.camstream;

import java.util.ArrayList;
import java.util.List;

/** Helpers for H.264 Annex-B byte streams. */
final class H264Util {
    private H264Util() {}

    /**
     * Splits an Annex-B buffer into NAL units.
     *
     * @return list of {offset, length} pairs; offsets point at the NAL header byte (after the start code)
     */
    static List<int[]> findNals(byte[] d, int off, int len) {
        List<int[]> out = new ArrayList<>();
        int end = off + len;
        int start = -1;
        int i = off;
        while (i + 2 < end) {
            if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1) {
                if (start >= 0) addNal(out, d, start, i);
                start = i + 3;
                i += 3;
            } else {
                i++;
            }
        }
        if (start >= 0) {
            addNal(out, d, start, end);
        } else if (len > 0) {
            addNal(out, d, off, end); // no start code: treat the whole buffer as a single NAL
        }
        return out;
    }

    private static void addNal(List<int[]> out, byte[] d, int start, int end) {
        while (end > start && d[end - 1] == 0) end--; // trailing zeros belong to the next start code
        if (end > start) out.add(new int[]{start, end - start});
    }
}
