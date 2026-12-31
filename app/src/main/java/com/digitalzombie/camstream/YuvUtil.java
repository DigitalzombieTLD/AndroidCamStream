package com.digitalzombie.camstream;

import android.media.Image;

import java.nio.ByteBuffer;

/** YUV_420_888 -> NV21 conversion and NV21 rotation/mirroring. */
final class YuvUtil {
    private byte[] uTmp = new byte[0];
    private byte[] vTmp = new byte[0];

    /** Converts a camera image into {@code out} (size width*height*3/2, NV21 layout). */
    void toNv21(Image image, byte[] out) {
        int w = image.getWidth();
        int h = image.getHeight();
        Image.Plane[] planes = image.getPlanes();

        ByteBuffer yBuf = planes[0].getBuffer();
        int yRow = planes[0].getRowStride();
        if (yRow == w) {
            yBuf.position(0);
            yBuf.get(out, 0, w * h);
        } else {
            for (int j = 0; j < h; j++) {
                yBuf.position(j * yRow);
                yBuf.get(out, j * w, w);
            }
        }

        ByteBuffer uBuf = planes[1].getBuffer();
        ByteBuffer vBuf = planes[2].getBuffer();
        int uRow = planes[1].getRowStride();
        int vRow = planes[2].getRowStride();
        int uPix = planes[1].getPixelStride();
        int vPix = planes[2].getPixelStride();
        int uLen = uBuf.remaining();
        int vLen = vBuf.remaining();
        if (uTmp.length < uLen) uTmp = new byte[uLen];
        if (vTmp.length < vLen) vTmp = new byte[vLen];
        uBuf.position(0);
        uBuf.get(uTmp, 0, uLen);
        vBuf.position(0);
        vBuf.get(vTmp, 0, vLen);

        int o = w * h;
        int cw = w / 2;
        int ch = h / 2;
        for (int j = 0; j < ch; j++) {
            int ui = j * uRow;
            int vi = j * vRow;
            for (int i = 0; i < cw; i++) {
                out[o++] = vTmp[vi];
                out[o++] = uTmp[ui];
                ui += uPix;
                vi += vPix;
            }
        }
    }

    /**
     * Rotates clockwise by {@code rotation} degrees (0/90/180/270) and optionally mirrors horizontally.
     * Output dimensions are width/height swapped for 90/270.
     */
    static void rotate(byte[] src, int w, int h, int rotation, boolean mirror, byte[] dst) {
        rotatePlane(src, 0, w, h, 1, rotation, mirror, dst, 0);
        rotatePlane(src, w * h, w / 2, h / 2, 2, rotation, mirror, dst, w * h);
    }

    static void rotatePlane(byte[] src, int srcOff, int w, int h, int e, int rotation, boolean mirror,
                            byte[] dst, int dstOff) {
        boolean swap = rotation == 90 || rotation == 270;
        int dw = swap ? h : w;
        int dh = swap ? w : h;
        int d = dstOff;
        for (int dy = 0; dy < dh; dy++) {
            int base;
            int step;
            switch (rotation) {
                case 90:
                    base = (h - 1) * w + dy;
                    step = -w;
                    break;
                case 180:
                    base = (h - 1 - dy) * w + (w - 1);
                    step = -1;
                    break;
                case 270:
                    base = (w - 1 - dy);
                    step = w;
                    break;
                default:
                    base = dy * w;
                    step = 1;
            }
            if (mirror) {
                base += (dw - 1) * step;
                step = -step;
            }
            int s = base;
            if (e == 1) {
                for (int dx = 0; dx < dw; dx++) {
                    dst[d++] = src[srcOff + s];
                    s += step;
                }
            } else {
                for (int dx = 0; dx < dw; dx++) {
                    int si = srcOff + s * 2;
                    dst[d++] = src[si];
                    dst[d++] = src[si + 1];
                    s += step;
                }
            }
        }
    }
}
