package com.digitalzombie.camstream;

import android.app.Application;

public class CamApp extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        // If anything crashes the process, ask the alarm manager to bring the stream back a moment later.
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            try {
                if (AppPrefs.enabled(this)) Watchdog.schedule(this, 3000);
            } catch (Throwable ignored) {
            }
            if (previous != null) previous.uncaughtException(thread, error);
            else System.exit(2);
        });
    }
}
