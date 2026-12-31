package com.digitalzombie.camstream;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;
import java.util.regex.Pattern;

/** Motion clips (MP4 files) on disk. */
final class MotionStore {
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_-]{1,80}\\.mp4");
    private final File dir;

    /** Where clips and the log live: app-specific external storage if available, else device-protected storage. */
    static File defaultDir(android.content.Context c) {
        File base = c.getExternalFilesDir("motion");
        if (base == null) base = new File(c.createDeviceProtectedStorageContext().getFilesDir(), "motion");
        base.mkdirs();
        return base;
    }

    MotionStore(File dir) {
        this.dir = dir;
    }

    File dir() {
        return dir;
    }

    static boolean validName(String name) {
        return name != null && NAME.matcher(name).matches();
    }

    File newClipFile(String cameraLabel, Date when) {
        dir.mkdirs();
        String label = cameraLabel.replaceAll("[^A-Za-z0-9_-]", "");
        String base = label + "_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(when);
        File f = new File(dir, base + ".mp4");
        for (int i = 1; f.exists() && i < 100; i++) f = new File(dir, base + "_" + i + ".mp4");
        return f;
    }

    File file(String name) {
        return validName(name) ? new File(dir, name) : null;
    }

    boolean delete(String name) {
        File f = file(name);
        return f != null && f.isFile() && f.delete();
    }

    /** Removes unfinished ".part" clips (left by a crash); call while no clip is being recorded. */
    void deletePartFiles() {
        File[] parts = dir.listFiles((d, n) -> n.endsWith(".mp4.part"));
        if (parts != null) for (File f : parts) f.delete();
    }

    long freeBytes() {
        dir.mkdirs();
        return dir.getUsableSpace();
    }

    /** Clips, newest first. */
    JSONArray list() throws JSONException {
        JSONArray out = new JSONArray();
        File[] files = dir.listFiles((d, n) -> validName(n));
        if (files == null) return out;
        Arrays.sort(files, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        for (File f : files) {
            out.put(new JSONObject().put("name", f.getName()).put("bytes", f.length()).put("modified", f.lastModified()));
        }
        return out;
    }

    /** Deletes the oldest clips beyond {@code keep} (0 = keep everything). */
    void enforceKeep(int keep) {
        if (keep <= 0) return;
        File[] files = dir.listFiles((d, n) -> validName(n));
        if (files == null || files.length <= keep) return;
        Arrays.sort(files, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        for (int i = keep; i < files.length; i++) files[i].delete();
    }
}
