package com.digitalzombie.camstream;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Map;
import java.util.regex.Pattern;

/** Motion detection settings of ONE camera (every camera has its own). */
final class MotionConfig {
    private static final Pattern NUMBER = Pattern.compile("[+0-9 ()/-]{3,25}");

    boolean enabled = false;
    int sensitivity = 5; // 1 (needs big changes) .. 10 (very sensitive)
    int minAreaPercent = 2; // share of the picture that has to change
    int cooldownSec = 60; // minimum time between two motion events

    boolean smsEnabled = false;
    String smsNumber = "";
    String smsText = "Motion detected on {title} at {time}";
    int smsMaxCount = 3; // at most this many SMS ...
    int smsWindowMin = 60; // ... per this many minutes (0 = unlimited)

    boolean urlEnabled = false;
    String url = "";
    String urlMethod = "GET";
    int urlMaxCount = 20;
    int urlWindowMin = 10;

    boolean clipEnabled = false;
    int clipPreSec = 3;
    int clipSeconds = 30;
    boolean clipExtend = true;
    int keepClips = 100;

    boolean tlEnabled = false;
    int tlIntervalSec = 5;
    int tlDurationMin = 10;

    JSONObject toJson() {
        try {
            return new JSONObject()
                    .put("enabled", enabled).put("sensitivity", sensitivity)
                    .put("minAreaPercent", minAreaPercent).put("cooldownSec", cooldownSec)
                    .put("smsEnabled", smsEnabled).put("smsNumber", smsNumber).put("smsText", smsText)
                    .put("smsMaxCount", smsMaxCount).put("smsWindowMin", smsWindowMin)
                    .put("urlEnabled", urlEnabled).put("url", url).put("urlMethod", urlMethod)
                    .put("urlMaxCount", urlMaxCount).put("urlWindowMin", urlWindowMin)
                    .put("clipEnabled", clipEnabled).put("clipPreSec", clipPreSec)
                    .put("clipSeconds", clipSeconds).put("clipExtend", clipExtend).put("keepClips", keepClips)
                    .put("tlEnabled", tlEnabled).put("tlIntervalSec", tlIntervalSec)
                    .put("tlDurationMin", tlDurationMin);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Applies every key present in {@code p}; throws IllegalArgumentException on invalid values. */
    void merge(JSONObject p) throws JSONException {
        if (p.has("enabled")) enabled = p.getBoolean("enabled");
        if (p.has("sensitivity")) sensitivity = p.getInt("sensitivity");
        if (p.has("minAreaPercent")) minAreaPercent = p.getInt("minAreaPercent");
        if (p.has("cooldownSec")) cooldownSec = p.getInt("cooldownSec");
        if (p.has("smsEnabled")) smsEnabled = p.getBoolean("smsEnabled");
        if (p.has("smsNumber")) smsNumber = p.getString("smsNumber").trim();
        if (p.has("smsText")) smsText = p.getString("smsText");
        if (p.has("smsMaxCount")) smsMaxCount = p.getInt("smsMaxCount");
        if (p.has("smsWindowMin")) smsWindowMin = p.getInt("smsWindowMin");
        if (p.has("urlEnabled")) urlEnabled = p.getBoolean("urlEnabled");
        if (p.has("url")) url = p.getString("url").trim();
        if (p.has("urlMethod")) urlMethod = p.getString("urlMethod").toUpperCase(java.util.Locale.ROOT);
        if (p.has("urlMaxCount")) urlMaxCount = p.getInt("urlMaxCount");
        if (p.has("urlWindowMin")) urlWindowMin = p.getInt("urlWindowMin");
        if (p.has("clipEnabled")) clipEnabled = p.getBoolean("clipEnabled");
        if (p.has("clipPreSec")) clipPreSec = p.getInt("clipPreSec");
        if (p.has("clipSeconds")) clipSeconds = p.getInt("clipSeconds");
        if (p.has("clipExtend")) clipExtend = p.getBoolean("clipExtend");
        if (p.has("keepClips")) keepClips = p.getInt("keepClips");
        if (p.has("tlEnabled")) tlEnabled = p.getBoolean("tlEnabled");
        if (p.has("tlIntervalSec")) tlIntervalSec = p.getInt("tlIntervalSec");
        if (p.has("tlDurationMin")) tlDurationMin = p.getInt("tlDurationMin");
        validate();
    }

    private void validate() {
        sensitivity = clamp(sensitivity, 1, 10);
        minAreaPercent = clamp(minAreaPercent, 1, 50);
        cooldownSec = clamp(cooldownSec, 0, 3600);
        smsMaxCount = clamp(smsMaxCount, 0, 1000);
        smsWindowMin = clamp(smsWindowMin, 1, 10080);
        urlMaxCount = clamp(urlMaxCount, 0, 100000);
        urlWindowMin = clamp(urlWindowMin, 1, 10080);
        clipPreSec = clamp(clipPreSec, 0, 10);
        clipSeconds = clamp(clipSeconds, 5, 600);
        keepClips = clamp(keepClips, 0, 1000);
        tlIntervalSec = clamp(tlIntervalSec, 1, 3600);
        tlDurationMin = clamp(tlDurationMin, 1, 1440);
        if (!smsNumber.isEmpty() && !NUMBER.matcher(smsNumber).matches()) {
            throw new IllegalArgumentException("Phone number may only contain digits, + ( ) - / and spaces");
        }
        if (smsText.length() > 300) smsText = smsText.substring(0, 300);
        if (!url.isEmpty() && !(url.startsWith("http://") || url.startsWith("https://"))) {
            throw new IllegalArgumentException("The URL must start with http:// or https://");
        }
        if (url.length() > 500) throw new IllegalArgumentException("The URL is too long");
        if (!urlMethod.equals("GET") && !urlMethod.equals("POST")) throw new IllegalArgumentException("URL method must be GET or POST");
    }

    MotionConfig copy() {
        MotionConfig c = new MotionConfig();
        try {
            c.merge(toJson());
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        return c;
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    /** Luma difference (0-255) a picture cell must exceed to count as changed. */
    int pixelThreshold() {
        return 40 - 3 * sensitivity; // 37 .. 10
    }

    /** Replaces {name} placeholders; values are URL-encoded when {@code urlEncode} is set. */
    static String expand(String template, Map<String, String> vars, boolean urlEncode) {
        String out = template;
        for (Map.Entry<String, String> e : vars.entrySet()) {
            String v = e.getValue();
            if (urlEncode) {
                try {
                    v = java.net.URLEncoder.encode(v, "UTF-8");
                } catch (java.io.UnsupportedEncodingException ignored) {
                    // UTF-8 is always available
                }
            }
            out = out.replace("{" + e.getKey() + "}", v);
        }
        return out;
    }
}
