package com.digitalzombie.camstream;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Timelapse sessions on disk: one folder per session with frames/ (JPEGs) and timelapse.mp4. */
final class TimelapseStore {
    static final String VIDEO_FILE = "timelapse.mp4";
    static final String FRAMES_DIR = "frames";
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    private final File root;
    // per-session {framesDirMtime, frameCount, imageBytes}: listing must not stat thousands of files on every poll
    private final java.util.Map<String, long[]> cache = new java.util.HashMap<>();

    TimelapseStore(File root) {
        this.root = root;
    }

    File root() {
        return root;
    }

    static boolean validName(String name) {
        return name != null && NAME.matcher(name).matches();
    }

    File createSession(Date now) throws IOException {
        return createSession(now, "");
    }

    /** Creates a fresh session folder named {@code prefix} + the current time. */
    File createSession(Date now, String prefix) throws IOException {
        if (prefix == null || !prefix.matches("[A-Za-z0-9_-]{0,40}")) prefix = "";
        String base = prefix + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(now);
        for (int i = 0; i < 100; i++) {
            File dir = new File(root, i == 0 ? base : base + "_" + i);
            if (dir.mkdirs()) {
                new File(dir, FRAMES_DIR).mkdirs();
                return dir;
            }
        }
        throw new IOException("Cannot create a timelapse folder in " + root);
    }

    File sessionDir(String name) {
        return validName(name) ? new File(root, name) : null;
    }

    long freeBytes() {
        root.mkdirs();
        return root.getUsableSpace();
    }

    JSONArray list(String activeSession) throws JSONException {
        return list(activeSession, -1, -1);
    }

    /**
     * Session list, newest first.
     *
     * @param activeFrames frame count and image bytes of the session being recorded (the recorder knows them, so the
     *                     directory is not scanned again for it); pass -1 to scan
     */
    synchronized JSONArray list(String activeSession, long activeFrames, long activeImageBytes) throws JSONException {
        JSONArray out = new JSONArray();
        File[] dirs = root.listFiles(File::isDirectory);
        if (dirs == null) return out;
        Arrays.sort(dirs, (a, b) -> {
            int c = Long.compare(b.lastModified(), a.lastModified()); // newest first
            return c != 0 ? c : b.getName().compareTo(a.getName());
        });
        for (File d : dirs) {
            if (!validName(d.getName())) continue;
            long frameCount;
            long frameBytes;
            if (d.getName().equals(activeSession) && activeFrames >= 0) {
                frameCount = activeFrames;
                frameBytes = activeImageBytes;
            } else {
                File framesDir = new File(d, FRAMES_DIR);
                long mtime = framesDir.lastModified();
                long[] c = cache.get(d.getName());
                if (c == null || c[0] != mtime) {
                    File[] frames = framesDir.listFiles((dir, n) -> n.endsWith(".jpg"));
                    long bytes = 0;
                    if (frames != null) for (File f : frames) bytes += f.length();
                    c = new long[]{mtime, frames == null ? 0 : frames.length, bytes};
                    cache.put(d.getName(), c);
                }
                frameCount = c[1];
                frameBytes = c[2];
            }
            File video = new File(d, VIDEO_FILE);
            out.put(new JSONObject()
                    .put("name", d.getName())
                    .put("modified", d.lastModified())
                    .put("frames", frameCount)
                    .put("imageBytes", frameBytes)
                    .put("videoBytes", video.isFile() ? video.length() : 0)
                    .put("active", d.getName().equals(activeSession)));
        }
        return out;
    }

    /** Streams the session's JPEG frames as an (uncompressed) ZIP archive. */
    void writeZip(String name, OutputStream out) throws IOException {
        File dir = sessionDir(name);
        File[] frames = dir == null ? null : new File(dir, FRAMES_DIR).listFiles((d, n) -> n.endsWith(".jpg"));
        if (frames == null) throw new IOException("no such session");
        Arrays.sort(frames);
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.setLevel(0); // JPEGs do not compress further
            byte[] buf = new byte[64 * 1024];
            for (File f : frames) {
                zip.putNextEntry(new ZipEntry(name + "/" + f.getName()));
                try (InputStream in = new FileInputStream(f)) {
                    int n;
                    while ((n = in.read(buf)) > 0) zip.write(buf, 0, n);
                }
                zip.closeEntry();
            }
        }
    }

    /**
     * Renames a session folder. Spaces become underscores and other characters outside [A-Za-z0-9_-] are dropped.
     *
     * @return the name actually used
     */
    String rename(String oldName, String requested) throws IOException {
        File src = sessionDir(oldName);
        if (src == null || !src.isDirectory()) throw new IOException("No such session");
        String n = requested == null ? "" : requested.trim().replaceAll("\\s+", "_").replaceAll("[^A-Za-z0-9_-]", "");
        if (n.length() > 64) n = n.substring(0, 64);
        if (n.isEmpty()) throw new IllegalArgumentException("Use letters, digits, '-' or '_' in the name");
        if (n.equals(oldName)) return n;
        File dst = new File(root, n);
        if (dst.exists() && !n.equalsIgnoreCase(oldName)) throw new IOException("A session named '" + n + "' already exists");
        if (!src.renameTo(dst)) throw new IOException("Renaming failed");
        synchronized (this) {
            cache.remove(oldName);
        }
        return n;
    }

    /** The newest JPEG of a session (frames are numbered sequentially, so this avoids sorting a huge listing). */
    File latestFrame(String name, long knownCount) {
        File dir = sessionDir(name);
        if (dir == null) return null;
        File framesDir = new File(dir, FRAMES_DIR);
        if (knownCount > 0) {
            File f = new File(framesDir, String.format(Locale.US, "IMG_%06d.jpg", knownCount));
            if (f.isFile()) return f;
        }
        File[] frames = framesDir.listFiles((d, n) -> n.endsWith(".jpg"));
        if (frames == null || frames.length == 0) return null;
        Arrays.sort(frames);
        return frames[frames.length - 1];
    }

    synchronized boolean delete(String name) {
        cache.remove(name);
        File dir = sessionDir(name);
        if (dir == null || !dir.isDirectory()) return false;
        deleteRecursive(dir);
        return !dir.exists();
    }

    private static void deleteRecursive(File f) {
        File[] children = f.listFiles();
        if (children != null) for (File c : children) deleteRecursive(c);
        f.delete();
    }

    static List<String> names(JSONArray list) throws JSONException {
        List<String> n = new ArrayList<>();
        for (int i = 0; i < list.length(); i++) n.add(list.getJSONObject(i).getString("name"));
        return n;
    }
}
