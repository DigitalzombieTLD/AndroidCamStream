package com.digitalzombie.camstream;

import org.json.JSONException;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.regex.Pattern;

/** Settings of timelapse sessions (kept separate from the live stream settings). */
final class TimelapseConfig {
    private static final Pattern COLOR = Pattern.compile("#[0-9a-fA-F]{6}");

    int intervalSec = 10;
    boolean images = true;
    boolean video = true;
    int videoFps = 25;
    int jpegQuality = 92;

    // optional custom text, burned into the timelapse frames only
    boolean overlay = false;
    String overlayText = "";
    String overlayPos = "bl";
    String overlayFont = "sans-serif";
    boolean overlayBold = true;
    boolean overlayItalic = false;
    String overlayColor = "#FFFFFF";
    int overlaySize = 3;

    // optional date/time stamp: its own overlay, independent of the custom text
    boolean timeOverlay = false;
    String timeFormat = "datetime"; // datetime | time | date
    String timePos = "br";
    String timeFont = "sans-serif";
    boolean timeBold = true;
    boolean timeItalic = false;
    String timeColor = "#FFFFFF";
    int timeSize = 3;

    JSONObject toJson() {
        try {
            return new JSONObject()
                    .put("intervalSec", intervalSec)
                    .put("images", images)
                    .put("video", video)
                    .put("videoFps", videoFps)
                    .put("jpegQuality", jpegQuality)
                    .put("overlay", overlay)
                    .put("overlayText", overlayText)
                    .put("overlayPos", overlayPos)
                    .put("overlayFont", overlayFont)
                    .put("overlayBold", overlayBold)
                    .put("overlayItalic", overlayItalic)
                    .put("overlayColor", overlayColor)
                    .put("overlaySize", overlaySize)
                    .put("timeOverlay", timeOverlay)
                    .put("timeFormat", timeFormat)
                    .put("timePos", timePos)
                    .put("timeFont", timeFont)
                    .put("timeBold", timeBold)
                    .put("timeItalic", timeItalic)
                    .put("timeColor", timeColor)
                    .put("timeSize", timeSize);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Applies every key present in {@code p}; throws IllegalArgumentException on invalid values. */
    void merge(JSONObject p) throws JSONException {
        if (p.has("intervalSec")) intervalSec = p.getInt("intervalSec");
        if (p.has("images")) images = p.getBoolean("images");
        if (p.has("video")) video = p.getBoolean("video");
        if (p.has("videoFps")) videoFps = p.getInt("videoFps");
        if (p.has("jpegQuality")) jpegQuality = p.getInt("jpegQuality");
        if (p.has("overlay")) overlay = p.getBoolean("overlay");
        if (p.has("overlayText")) overlayText = p.getString("overlayText");
        if (p.has("overlayPos")) overlayPos = p.getString("overlayPos");
        if (p.has("overlayFont")) overlayFont = p.getString("overlayFont");
        if (p.has("overlayBold")) overlayBold = p.getBoolean("overlayBold");
        if (p.has("overlayItalic")) overlayItalic = p.getBoolean("overlayItalic");
        if (p.has("overlayColor")) overlayColor = p.getString("overlayColor");
        if (p.has("overlaySize")) overlaySize = p.getInt("overlaySize");
        if (p.has("timeOverlay")) timeOverlay = p.getBoolean("timeOverlay");
        if (p.has("timeFormat")) timeFormat = p.getString("timeFormat");
        if (p.has("timePos")) timePos = p.getString("timePos");
        if (p.has("timeFont")) timeFont = p.getString("timeFont");
        if (p.has("timeBold")) timeBold = p.getBoolean("timeBold");
        if (p.has("timeItalic")) timeItalic = p.getBoolean("timeItalic");
        if (p.has("timeColor")) timeColor = p.getString("timeColor");
        if (p.has("timeSize")) timeSize = p.getInt("timeSize");
        validate();
    }

    private void validate() {
        if (!images && !video) throw new IllegalArgumentException("Choose images, video or both");
        intervalSec = Math.max(1, Math.min(86400, intervalSec));
        videoFps = Math.max(1, Math.min(60, videoFps));
        jpegQuality = Math.max(50, Math.min(100, jpegQuality));
        overlaySize = Math.max(1, Math.min(20, overlaySize));
        if (!StreamSettings.OVERLAY_POSITIONS.contains(overlayPos)) throw new IllegalArgumentException("invalid position");
        if (!StreamSettings.OVERLAY_FONTS.contains(overlayFont)) throw new IllegalArgumentException("invalid font");
        if (!COLOR.matcher(overlayColor).matches()) throw new IllegalArgumentException("color must be #RRGGBB");
        timeSize = Math.max(1, Math.min(20, timeSize));
        if (!StreamSettings.OVERLAY_POSITIONS.contains(timePos)) throw new IllegalArgumentException("invalid time position");
        if (!StreamSettings.OVERLAY_FONTS.contains(timeFont)) throw new IllegalArgumentException("invalid time font");
        if (!COLOR.matcher(timeColor).matches()) throw new IllegalArgumentException("time color must be #RRGGBB");
        if (!timeFormat.equals("datetime") && !timeFormat.equals("time") && !timeFormat.equals("date")) {
            throw new IllegalArgumentException("invalid time format");
        }
        if (overlayText.length() > 200) overlayText = overlayText.substring(0, 200);
    }

    TimelapseConfig copy() {
        TimelapseConfig c = new TimelapseConfig();
        try {
            c.merge(toJson());
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        return c;
    }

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

    Overlay.Style timeStyle() {
        Overlay.Style st = new Overlay.Style();
        st.pos = timePos;
        st.font = timeFont;
        st.bold = timeBold;
        st.italic = timeItalic;
        st.color = timeColor;
        st.size = timeSize;
        return st;
    }

    /** Custom text for the text overlay ("" if it is off). */
    String customText() {
        return overlay ? overlayText.trim() : "";
    }

    /** Date/time text for a frame captured at {@code when} ("" if the time overlay is off). */
    String timeTextFor(Date when) {
        if (!timeOverlay) return "";
        String pattern = timeFormat.equals("time") ? "HH:mm:ss"
                : timeFormat.equals("date") ? "yyyy-MM-dd" : "yyyy-MM-dd HH:mm:ss";
        return new SimpleDateFormat(pattern, Locale.US).format(when);
    }
}
