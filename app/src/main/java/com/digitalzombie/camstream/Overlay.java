package com.digitalzombie.camstream;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;

/**
 * Burns a text label into NV21 frames. The text is rendered once into a small bitmap and converted
 * to per-pixel alpha/Y/U/V; each frame only blends that little rectangle.
 */
final class Overlay {
    /** Look of an overlay: where it goes and how the text is drawn. */
    static final class Style {
        String pos = "tl";
        String font = "sans-serif";
        boolean bold = true;
        boolean italic = false;
        String color = "#FFFFFF";
        int size = 4; // percent of frame height

        String key() {
            return pos + '|' + font + '|' + bold + '|' + italic + '|' + color + '|' + size;
        }
    }

    private String signature = "";
    private boolean active;
    private int bw;
    private int bh;
    private int x;
    private int y;
    private byte[] alpha;
    private byte[] luma;
    private byte[] cb; // chroma planes at half resolution
    private byte[] cr;

    /** Draws {@code text} (may contain newlines) into an NV21 frame of the given (already rotated) size. */
    void apply(byte[] nv21, int w, int h, String text, Style s) {
        text = text == null ? "" : text.trim();
        if (text.isEmpty()) return;
        String sig = text + '|' + s.key() + '|' + w + 'x' + h;
        if (!sig.equals(signature)) {
            signature = sig;
            build(text, w, h, s);
        }
        if (!active) return;

        int cw = bw / 2;
        int chromaBase = w * h;
        for (int j = 0; j < bh; j++) {
            int row = (y + j) * w + x;
            int ar = j * bw;
            for (int i = 0; i < bw; i++) {
                int a = alpha[ar + i] & 0xFF;
                if (a == 0) continue;
                int dst = row + i;
                int yd = nv21[dst] & 0xFF;
                int yt = luma[ar + i] & 0xFF;
                nv21[dst] = (byte) (yd + ((yt - yd) * a) / 255);
            }
        }
        for (int j = 0; j < bh / 2; j++) {
            int row = chromaBase + ((y / 2) + j) * w + x; // x is even, so the V/U pair starts here
            for (int i = 0; i < cw; i++) {
                int a = alphaAt(i * 2, j * 2);
                if (a == 0) continue;
                int dst = row + i * 2;
                int vd = nv21[dst] & 0xFF;
                int ud = nv21[dst + 1] & 0xFF;
                int vt = cr[j * cw + i] & 0xFF;
                int ut = cb[j * cw + i] & 0xFF;
                nv21[dst] = (byte) (vd + ((vt - vd) * a) / 255);
                nv21[dst + 1] = (byte) (ud + ((ut - ud) * a) / 255);
            }
        }
    }

    private int alphaAt(int px, int py) {
        int a0 = alpha[py * bw + px] & 0xFF;
        int a1 = alpha[py * bw + px + 1] & 0xFF;
        int a2 = alpha[(py + 1) * bw + px] & 0xFF;
        int a3 = alpha[(py + 1) * bw + px + 1] & 0xFF;
        return (a0 + a1 + a2 + a3) / 4;
    }

    private void build(String text, int w, int h, Style s) {
        active = false;
        int style = (s.bold ? Typeface.BOLD : 0) | (s.italic ? Typeface.ITALIC : 0);
        Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        fill.setTypeface(Typeface.create(s.font, style));
        int color = Color.parseColor(s.color);
        fill.setColor(color);
        Paint stroke = new Paint(fill);
        stroke.setStyle(Paint.Style.STROKE);
        // outline in the opposite shade keeps the label readable on any background
        boolean light = (0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color)) > 140;
        stroke.setColor(light ? Color.BLACK : Color.WHITE);
        fill.setStyle(Paint.Style.FILL);

        int margin = Math.max(8, h / 50) & ~1;
        String[] lines = text.split("\n", -1);
        float size = Math.max(8f, h * s.size / 100f);
        float widest = 0;
        for (int pass = 0; pass < 2; pass++) {
            fill.setTextSize(size);
            widest = 0;
            for (String l : lines) widest = Math.max(widest, fill.measureText(l));
            float maxW = w - 2f * margin;
            if (widest + size / 4 <= maxW || size <= 8f) break;
            size = Math.max(8f, size * (maxW - size / 4) / widest); // shrink to fit the frame width
        }
        fill.setTextSize(size);
        float strokeW = Math.max(2f, size / 7f);
        stroke.setTextSize(size);
        stroke.setStrokeWidth(strokeW);
        stroke.setStrokeJoin(Paint.Join.ROUND);

        Paint.FontMetrics fm = fill.getFontMetrics();
        float lineH = fm.descent - fm.ascent;
        int pad = (int) Math.ceil(strokeW) + 1;
        int bitmapW = Math.min(w - 2 * margin, (int) Math.ceil(widest) + 2 * pad);
        int bitmapH = (int) Math.ceil(lineH * lines.length) + 2 * pad;
        bitmapW = (bitmapW + 1) & ~1;
        bitmapH = (bitmapH + 1) & ~1;
        if (bitmapW < 2 || bitmapH < 2 || bitmapH > h - 2 * margin) return;

        Bitmap bmp = Bitmap.createBitmap(bitmapW, bitmapH, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        for (int i = 0; i < lines.length; i++) {
            float baseline = pad + i * lineH - fm.ascent;
            canvas.drawText(lines[i], pad, baseline, stroke);
            canvas.drawText(lines[i], pad, baseline, fill);
        }
        int[] px = new int[bitmapW * bitmapH];
        bmp.getPixels(px, 0, bitmapW, 0, 0, bitmapW, bitmapH);
        bmp.recycle();

        bw = bitmapW;
        bh = bitmapH;
        alpha = new byte[bw * bh];
        luma = new byte[bw * bh];
        cb = new byte[(bw / 2) * (bh / 2)];
        cr = new byte[(bw / 2) * (bh / 2)];
        for (int j = 0; j < bh; j++) {
            for (int i = 0; i < bw; i++) {
                int p = px[j * bw + i];
                int r = Color.red(p);
                int g = Color.green(p);
                int b = Color.blue(p);
                alpha[j * bw + i] = (byte) Color.alpha(p);
                luma[j * bw + i] = (byte) clamp(((66 * r + 129 * g + 25 * b + 128) >> 8) + 16);
                if ((i & 1) == 0 && (j & 1) == 0) {
                    int k = (j / 2) * (bw / 2) + i / 2;
                    cb[k] = (byte) clamp(((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128);
                    cr[k] = (byte) clamp(((112 * r - 94 * g - 18 * b + 128) >> 8) + 128);
                }
            }
        }

        String pos = s.pos;
        if (pos.endsWith("l")) x = margin;
        else if (pos.endsWith("r")) x = w - bw - margin;
        else x = (w - bw) / 2;
        if (pos.startsWith("t")) y = margin;
        else if (pos.startsWith("b")) y = h - bh - margin;
        else y = (h - bh) / 2;
        x = Math.max(0, x) & ~1;
        y = Math.max(0, y) & ~1;
        active = true;
    }

    private static int clamp(int v) {
        return v < 0 ? 0 : Math.min(v, 255);
    }
}
