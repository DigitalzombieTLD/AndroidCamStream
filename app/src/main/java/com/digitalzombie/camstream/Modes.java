package com.digitalzombie.camstream;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Human readable names for Camera2 mode constants. */
final class Modes {
    private Modes() {}

    static final String[] AF = {"Off (manual focus)", "Auto (single)", "Macro", "Continuous (video)",
            "Continuous (picture)", "Extended depth of field"};
    static final String[] AWB = {"Off", "Auto", "Incandescent", "Fluorescent", "Warm fluorescent", "Daylight",
            "Cloudy daylight", "Twilight", "Shade"};
    static final String[] EFFECT = {"None", "Mono", "Negative", "Solarize", "Sepia", "Posterize", "Whiteboard",
            "Blackboard", "Aqua"};
    static final String[] ANTIBANDING = {"Off", "50 Hz", "60 Hz", "Auto"};

    static JSONArray describe(int[] modes, String[] names) throws JSONException {
        JSONArray a = new JSONArray();
        for (int m : modes) {
            a.put(new JSONObject().put("id", m).put("name", m >= 0 && m < names.length ? names[m] : "Mode " + m));
        }
        return a;
    }
}
