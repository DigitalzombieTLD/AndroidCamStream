package com.digitalzombie.camstream;

import java.nio.ByteBuffer;

/**
 * Frame-vs-background motion detection on a coarse brightness grid. The background is a slowly adapting
 * average, so lighting drift and objects that stay put are absorbed, while movement stands out.
 */
final class MotionDetector {
    static final int GRID_W = 64;
    static final int GRID_H = 36;
    private static final float ADAPT = 0.1f;
    private static final double LIGHTING_CHANGE = 0.6; // this much changed at once = lights / exposure, not motion

    static final class Result {
        final boolean motion;
        final double changedFraction;
        final boolean lightingChange;

        Result(boolean motion, double changedFraction, boolean lightingChange) {
            this.motion = motion;
            this.changedFraction = changedFraction;
            this.lightingChange = lightingChange;
        }
    }

    private final float[] background = new float[GRID_W * GRID_H];
    private final float[] current = new float[GRID_W * GRID_H];
    private boolean initialised;

    void reset() {
        initialised = false;
    }

    /**
     * @param y         luma plane
     * @param rowStride bytes per luma row
     * @param threshold brightness difference (0-255) a cell must exceed to count as changed
     * @param minArea   share of changed cells (0-1) that counts as motion
     */
    Result analyze(ByteBuffer y, int rowStride, int w, int h, int threshold, double minArea) {
        int cw = Math.max(1, w / GRID_W);
        int ch = Math.max(1, h / GRID_H);
        int sx = Math.max(1, cw / 4);
        int sy = Math.max(1, ch / 4);
        for (int gy = 0; gy < GRID_H; gy++) {
            int y0 = gy * ch;
            for (int gx = 0; gx < GRID_W; gx++) {
                int x0 = gx * cw;
                int sum = 0;
                int n = 0;
                for (int py = y0; py < y0 + ch && py < h; py += sy) {
                    int row = py * rowStride;
                    for (int px = x0; px < x0 + cw && px < w; px += sx) {
                        sum += y.get(row + px) & 0xFF;
                        n++;
                    }
                }
                current[gy * GRID_W + gx] = n == 0 ? 0 : (float) sum / n;
            }
        }

        if (!initialised) {
            System.arraycopy(current, 0, background, 0, current.length);
            initialised = true;
            return new Result(false, 0, false);
        }
        int changed = 0;
        for (int i = 0; i < current.length; i++) {
            if (Math.abs(current[i] - background[i]) > threshold) changed++;
        }
        double fraction = changed / (double) current.length;
        if (fraction > LIGHTING_CHANGE) {
            System.arraycopy(current, 0, background, 0, current.length);
            return new Result(false, fraction, true);
        }
        for (int i = 0; i < current.length; i++) background[i] += (current[i] - background[i]) * ADAPT;
        return new Result(fraction >= minArea, fraction, false);
    }
}
