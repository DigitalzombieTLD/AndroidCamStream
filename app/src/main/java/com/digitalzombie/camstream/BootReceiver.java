package com.digitalzombie.camstream;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Resumes streaming after a reboot or an app update, if it was running before. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (AppPrefs.enabled(context) && AppPrefs.autostart(context)) {
            Watchdog.schedule(context, Watchdog.INTERVAL_MS);
            StreamService.start(context);
        }
    }
}
