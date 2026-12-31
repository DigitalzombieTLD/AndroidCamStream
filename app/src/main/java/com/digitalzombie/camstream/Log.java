package com.digitalzombie.camstream;

/** android.util.Log wrapper that also works on a plain JVM (used for host-side testing). */
final class Log {
    private Log() {}

    static void i(String tag, String msg) {
        try {
            android.util.Log.i(tag, msg);
        } catch (Throwable t) {
            System.err.println("I/" + tag + ": " + msg);
        }
    }

    static void w(String tag, String msg, Throwable e) {
        try {
            android.util.Log.w(tag, msg, e);
        } catch (Throwable t) {
            System.err.println("W/" + tag + ": " + msg + (e != null ? " " + e : ""));
        }
    }

    static void e(String tag, String msg, Throwable e) {
        try {
            android.util.Log.e(tag, msg, e);
        } catch (Throwable t) {
            System.err.println("E/" + tag + ": " + msg + (e != null ? " " + e : ""));
        }
    }
}
