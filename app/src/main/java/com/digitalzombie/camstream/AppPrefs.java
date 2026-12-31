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
