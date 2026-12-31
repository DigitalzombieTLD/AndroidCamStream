package com.digitalzombie.camstream;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Plain text log of motion events, kept in a file (so it survives restarts) with a size cap. */
final class MotionLog {
    private final File file;
    private final int maxBytes;

    MotionLog(File file, int maxBytes) {
        this.file = file;
        this.maxBytes = maxBytes;
    }

    synchronized void add(String message) {
        String line = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()) + "  "
                + message.replace('\n', ' ') + "\n";
        try {
            file.getParentFile().mkdirs();
            if (file.length() > maxBytes) trimToHalf();
            try (FileOutputStream o = new FileOutputStream(file, true)) {
                o.write(line.getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            Log.w("MotionLog", "cannot write log", e);
        }
    }

    /** The last {@code maxChars} characters (whole lines). */
    synchronized String read(int maxChars) {
        if (!file.isFile()) return "";
        try (RandomAccessFile f = new RandomAccessFile(file, "r")) {
            long len = f.length();
            long start = Math.max(0, len - maxChars * 3L); // up to 3 bytes per char
            f.seek(start);
            byte[] b = new byte[(int) (len - start)];
            f.readFully(b);
            String s = new String(b, StandardCharsets.UTF_8);
            if (start > 0) {
                int nl = s.indexOf('\n');
                s = nl >= 0 ? s.substring(nl + 1) : s;
            }
            if (s.length() > maxChars) {
                s = s.substring(s.length() - maxChars);
                int nl = s.indexOf('\n');
                if (nl >= 0) s = s.substring(nl + 1);
            }
            return s;
        } catch (IOException e) {
            return "";
        }
    }

    synchronized void clear() {
        file.delete();
    }

    private void trimToHalf() throws IOException {
        String all = read(maxBytes);
        String tail = all.substring(all.length() / 2);
        int nl = tail.indexOf('\n');
        if (nl >= 0) tail = tail.substring(nl + 1);
        try (FileOutputStream o = new FileOutputStream(file, false)) {
            o.write(tail.getBytes(StandardCharsets.UTF_8));
        }
    }
}
