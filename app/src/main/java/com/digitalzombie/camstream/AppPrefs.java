package com.digitalzombie.camstream;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.List;

/**
 * Persistent app + stream settings. Stored in device-protected storage so the stream can be resumed after a
 * reboot even before the phone has been unlocked for the first time.
 */
final class AppPrefs {
    private AppPrefs() {}

    private static SharedPreferences sp(Context c) {
        Context app = c.getApplicationContext();
        Context dp = app.createDeviceProtectedStorageContext();
        return dp.getSharedPreferences("camstream", Context.MODE_PRIVATE);
    }

    static boolean enabled(Context c) {
        return sp(c).getBoolean("enabled", false);
    }

    static void setEnabled(Context c, boolean v) {
        sp(c).edit().putBoolean("enabled", v).apply();
    }

    static boolean autostart(Context c) {
        return sp(c).getBoolean("autostart", true);
    }

    static void setAutostart(Context c, boolean v) {
        sp(c).edit().putBoolean("autostart", v).apply();
    }

    static int httpPort(Context c) {
        return sp(c).getInt("httpPort", 8080);
    }

    static int rtspPort(Context c) {
        return sp(c).getInt("rtspPort", 8554);
    }

    static String user(Context c) {
        return sp(c).getString("user", "admin");
    }

    static String password(Context c) {
        return sp(c).getString("password", "");
    }

    static void saveServer(Context c, int httpPort, int rtspPort, String user, String password) {
        sp(c).edit().putInt("httpPort", httpPort).putInt("rtspPort", rtspPort)
                .putString("user", user).putString("password", password).apply();
    }

    // ---- HTTPS / certificate

    static boolean httpsEnabled(Context c) {
        return sp(c).getBoolean("httpsEnabled", false);
    }

    static boolean httpsOnly(Context c) {
        return sp(c).getBoolean("httpsOnly", false);
    }

    static int httpsPort(Context c) {
        return sp(c).getInt("httpsPort", 8443);
    }

    static String certDomain(Context c) {
        return sp(c).getString("certDomain", "");
    }

    static String kasUser(Context c) {
        return sp(c).getString("kasUser", "");
    }

    static String kasPassword(Context c) {
        return sp(c).getString("kasPassword", "");
    }

    static String acmeEmail(Context c) {
        return sp(c).getString("acmeEmail", "");
    }

    static boolean acmeStaging(Context c) {
        return sp(c).getBoolean("acmeStaging", false);
    }

    static boolean certAutoRenew(Context c) {
        return sp(c).getBoolean("certAutoRenew", true);
    }

    static int dnsWaitSeconds(Context c) {
        return sp(c).getInt("dnsWaitSeconds", 90);
    }

    static void saveHttps(Context c, boolean enabled, boolean only, int port, String domain, String kasUser,
                          String kasPassword, String email, boolean staging, boolean autoRenew, int dnsWait) {
        sp(c).edit().putBoolean("httpsEnabled", enabled).putBoolean("httpsOnly", only).putInt("httpsPort", port)
                .putString("certDomain", domain).putString("kasUser", kasUser).putString("kasPassword", kasPassword)
                .putString("acmeEmail", email).putBoolean("acmeStaging", staging)
                .putBoolean("certAutoRenew", autoRenew).putInt("dnsWaitSeconds", dnsWait).apply();
    }

    static String certLastResult(Context c) {
        return sp(c).getString("certLastResult", "");
    }

    static void setCertLastResult(Context c, String v) {
        sp(c).edit().putString("certLastResult", v).apply();
    }

    // ---- motion detection (one config per camera)

    static synchronized MotionConfig motionConfig(Context c, String cameraId) {
        MotionConfig cfg = new MotionConfig();
        String json = sp(c).getString("motion_" + cameraId, null);
        if (json != null) {
            try {
                cfg.merge(new JSONObject(json));
            } catch (JSONException | IllegalArgumentException e) {
                cfg = new MotionConfig();
            }
        }
        return cfg;
    }

    static synchronized void saveMotionConfig(Context c, String cameraId, MotionConfig cfg) {
        sp(c).edit().putString("motion_" + cameraId, cfg.toJson().toString()).apply();
    }

    /** Camera that runs next to the streamed one for motion detection only ("" = off). */
    static String motionSecondary(Context c) {
        return sp(c).getString("motionSecondary", "");
    }

    static void setMotionSecondary(Context c, String cameraId) {
        sp(c).edit().putString("motionSecondary", cameraId).apply();
    }

    /** Set when trying to run two cameras at once failed on this phone, so we do not try again on every start. */
    static String concurrentUnsupported(Context c, String pair) {
        return sp(c).getString("concurrentUnsupported_" + pair, "");
    }

    static void setConcurrentUnsupported(Context c, String pair, String reason) {
        SharedPreferences.Editor e = sp(c).edit();
        if (reason == null || reason.isEmpty()) e.remove("concurrentUnsupported_" + pair);
        else e.putString("concurrentUnsupported_" + pair, reason);
        e.apply();
    }

    // ---- timelapse

    static synchronized TimelapseConfig timelapseConfig(Context c) {
        TimelapseConfig cfg = new TimelapseConfig();
        String json = sp(c).getString("timelapse", null);
        if (json != null) {
            try {
                cfg.merge(new JSONObject(json));
            } catch (JSONException | IllegalArgumentException e) {
                cfg = new TimelapseConfig();
            }
        }
        return cfg;
    }

    static synchronized void saveTimelapseConfig(Context c, TimelapseConfig cfg) {
        sp(c).edit().putString("timelapse", cfg.toJson().toString()).apply();
    }

    static boolean timelapseActive(Context c) {
        return sp(c).getBoolean("timelapseActive", false);
    }

    static void setTimelapseActive(Context c, boolean v) {
        sp(c).edit().putBoolean("timelapseActive", v).apply();
    }

    static synchronized StreamSettings loadSettings(Context c) {
        StreamSettings s = new StreamSettings();
        String json = sp(c).getString("stream", null);
        if (json != null) {
            try {
                s.merge(new JSONObject(json));
            } catch (JSONException | IllegalArgumentException e) {
                Log.w("AppPrefs", "stored settings invalid, using defaults", e);
                s = new StreamSettings();
            }
        }
        return s;
    }

    static synchronized void saveSettings(Context c, StreamSettings s) {
        sp(c).edit().putString("stream", s.toJson().toString()).apply();
    }

    /** Merges a patch into the stored settings while the service is not running. */
    static synchronized StreamSettings updateStored(Context c, JSONObject patch, List<CameraCaps> cams)
            throws JSONException {
        StreamSettings s = loadSettings(c);
        s.merge(patch);
        s.sanitize(cams);
        saveSettings(c, s);
        return s;
    }
}
