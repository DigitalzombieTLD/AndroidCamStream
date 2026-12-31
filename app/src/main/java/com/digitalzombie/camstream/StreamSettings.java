package com.digitalzombie.camstream;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** All user-adjustable stream settings; persisted as JSON and edited via the web UI or the app. */
final class StreamSettings {
    static final List<String> OVERLAY_POSITIONS =
            Arrays.asList("tl", "tc", "tr", "ml", "c", "mr", "bl", "bc", "br");
    static final List<String> OVERLAY_FONTS = Arrays.asList(
            "sans-serif", "sans-serif-condensed", "sans-serif-light", "sans-serif-medium",
            "serif", "monospace", "serif-monospace", "casual", "cursive");
    private static final Pattern COLOR = Pattern.compile("#[0-9a-fA-F]{6}");

    /** Changing one of these requires reopening camera / encoders. */
    static final Set<String> RESTART_KEYS = new HashSet<>(Arrays.asList(
            "cameraId", "width", "height", "fps", "rotation", "audio", "streaming"));

    // Video/audio streaming (MJPEG, RTSP, audio). Off = the camera is released unless a timelapse or motion
    // detection needs it; the web interface keeps running either way.
    boolean streaming = true;

    // capture
    String cameraId = "";
    int width = 1280;
    int height = 720;
    int fps = 30;
    int rotation = 0;
    boolean mirror = false;
    boolean audio = true;
    int jpegQuality = 80;
    int bitrateKbps = 5000;

    // camera controls
    float zoom = 1f;
    int exposure = 0;
    int afMode = -1;
    int awbMode = 1;
    int effect = 0;
    int antibanding = 3;
    boolean torch = false;
    boolean aeLock = false;
    boolean awbLock = false;
    boolean stabilization = false;
    float focusDistance = 0f;

    // identification
    String title = "CamStream";

    // overlay
    String overlayText = "";
    String overlayPos = "tl";
    String overlayFont = "sans-serif";
    boolean overlayBold = true;
    boolean overlayItalic = false;
    String overlayColor = "#FFFFFF";
    int overlaySize = 4; // percent of frame height

    Overlay.Style overlayStyle() {
        Overlay.Style st = new Overlay.Style();
        st.pos = overlayPos;
        st.font = overlayFont;
        st.bold = overlayBold;
        st.italic = overlayItalic;
        st.color = overlayColor;
        st.size = overlaySize;
        return st;
    }

    StreamSettings copy() {
        try {
            StreamSettings s = new StreamSettings();
            s.merge(toJson());
            return s;
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    JSONObject toJson() {
        try {
            JSONObject o = new JSONObject();
            o.put("streaming", streaming);
            o.put("cameraId", cameraId);
            o.put("width", width);
            o.put("height", height);
            o.put("fps", fps);
            o.put("rotation", rotation);
            o.put("mirror", mirror);
            o.put("audio", audio);
            o.put("jpegQuality", jpegQuality);
            o.put("bitrateKbps", bitrateKbps);
            o.put("zoom", zoom);
            o.put("exposure", exposure);
            o.put("afMode", afMode);
            o.put("awbMode", awbMode);
            o.put("effect", effect);
            o.put("antibanding", antibanding);
            o.put("torch", torch);
            o.put("aeLock", aeLock);
            o.put("awbLock", awbLock);
            o.put("stabilization", stabilization);
            o.put("focusDistance", focusDistance);
            o.put("title", title);
            o.put("overlayText", overlayText);
            o.put("overlayPos", overlayPos);
            o.put("overlayFont", overlayFont);
            o.put("overlayBold", overlayBold);
            o.put("overlayItalic", overlayItalic);
            o.put("overlayColor", overlayColor);
            o.put("overlaySize", overlaySize);
            return o;
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Applies every key present in {@code p}.
     *
     * @return the set of keys whose value actually changed
     * @throws IllegalArgumentException on invalid values
     */
    Set<String> merge(JSONObject p) throws JSONException {
        JSONObject before = toJson();
        if (p.has("streaming")) streaming = p.getBoolean("streaming");
        if (p.has("cameraId")) cameraId = p.getString("cameraId");
        if (p.has("width")) width = p.getInt("width");
        if (p.has("height")) height = p.getInt("height");
        if (p.has("fps")) fps = p.getInt("fps");
        if (p.has("rotation")) rotation = p.getInt("rotation");
        if (p.has("mirror")) mirror = p.getBoolean("mirror");
        if (p.has("audio")) audio = p.getBoolean("audio");
        if (p.has("jpegQuality")) jpegQuality = p.getInt("jpegQuality");
        if (p.has("bitrateKbps")) bitrateKbps = p.getInt("bitrateKbps");
        if (p.has("zoom")) zoom = (float) p.getDouble("zoom");
        if (p.has("exposure")) exposure = p.getInt("exposure");
        if (p.has("afMode")) afMode = p.getInt("afMode");
        if (p.has("awbMode")) awbMode = p.getInt("awbMode");
        if (p.has("effect")) effect = p.getInt("effect");
        if (p.has("antibanding")) antibanding = p.getInt("antibanding");
        if (p.has("torch")) torch = p.getBoolean("torch");
        if (p.has("aeLock")) aeLock = p.getBoolean("aeLock");
        if (p.has("awbLock")) awbLock = p.getBoolean("awbLock");
        if (p.has("stabilization")) stabilization = p.getBoolean("stabilization");
        if (p.has("focusDistance")) focusDistance = (float) p.getDouble("focusDistance");
        if (p.has("title")) title = p.getString("title");
        if (p.has("overlayText")) overlayText = p.getString("overlayText");
        if (p.has("overlayPos")) overlayPos = p.getString("overlayPos");
        if (p.has("overlayFont")) overlayFont = p.getString("overlayFont");
        if (p.has("overlayBold")) overlayBold = p.getBoolean("overlayBold");
        if (p.has("overlayItalic")) overlayItalic = p.getBoolean("overlayItalic");
        if (p.has("overlayColor")) overlayColor = p.getString("overlayColor");
        if (p.has("overlaySize")) overlaySize = p.getInt("overlaySize");
        validateGeneric();

        Set<String> changed = new HashSet<>();
        JSONObject after = toJson();
        java.util.Iterator<String> it = after.keys();
        while (it.hasNext()) {
            String k = it.next();
            if (!String.valueOf(after.opt(k)).equals(String.valueOf(before.opt(k)))) changed.add(k);
        }
        return changed;
    }

    /** Keys whose values differ between two settings JSON objects. */
    static Set<String> diff(JSONObject a, JSONObject b) {
        Set<String> changed = new HashSet<>();
        java.util.Iterator<String> it = b.keys();
        while (it.hasNext()) {
            String k = it.next();
            if (!String.valueOf(b.opt(k)).equals(String.valueOf(a.opt(k)))) changed.add(k);
        }
        return changed;
    }

    /** Range/format checks that do not depend on the camera. Clamps instead of failing where harmless. */
    private void validateGeneric() {
        if (rotation != 0 && rotation != 90 && rotation != 180 && rotation != 270) {
            throw new IllegalArgumentException("rotation must be 0, 90, 180 or 270");
        }
        if (!OVERLAY_POSITIONS.contains(overlayPos)) throw new IllegalArgumentException("invalid overlayPos");
        if (!OVERLAY_FONTS.contains(overlayFont)) throw new IllegalArgumentException("invalid overlayFont");
        if (!COLOR.matcher(overlayColor).matches()) throw new IllegalArgumentException("overlayColor must be #RRGGBB");
        if (overlayText.length() > 200) overlayText = overlayText.substring(0, 200);
        title = title.replaceAll("[\\r\\n]+", " ").trim();
        if (title.length() > 60) title = title.substring(0, 60);
        if (title.isEmpty()) title = "CamStream";
        overlaySize = clamp(overlaySize, 1, 20);
        jpegQuality = clamp(jpegQuality, 10, 100);
        bitrateKbps = clamp(bitrateKbps, 200, 40000);
        if (width < 16 || height < 16 || width > 4096 || height > 4096) {
            throw new IllegalArgumentException("invalid size");
        }
    }

    /** Adjusts values to what the given camera supports (called after every merge and on load). */
    void sanitize(List<CameraCaps> cams) {
        if (cams.isEmpty()) return;
        CameraCaps cam = null;
        for (CameraCaps c : cams) if (c.id.equals(cameraId)) cam = c;
        if (cam == null) {
            for (CameraCaps c : cams) {
                if (cam == null && c.isBack()) cam = c;
            }
            if (cam == null) cam = cams.get(0);
            cameraId = cam.id;
        }

        if (!cam.supportsSize(width, height)) {
            int[] def = cam.defaultSize();
            width = def[0];
            height = def[1];
        }
        fps = cam.nearestFps(width, height, fps);
        zoom = Math.max(1f, Math.min(zoom, cam.maxZoom));
        exposure = clamp(exposure, cam.evMin, cam.evMax);
        afMode = cam.validMode(cam.afModes, afMode, 3, 4, 1, 0);
        awbMode = cam.validMode(cam.awbModes, awbMode, 1, 0);
        effect = cam.validMode(cam.effectModes, effect, 0);
        antibanding = cam.validMode(cam.antibandingModes, antibanding, 3, 0);
        if (!cam.flash) torch = false;
        if (!cam.aeLockAvailable) aeLock = false;
        if (!cam.awbLockAvailable) awbLock = false;
        if (!cam.supportsStabilization) stabilization = false;
        focusDistance = Math.max(0f, Math.min(focusDistance, cam.minFocusDistance));
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
