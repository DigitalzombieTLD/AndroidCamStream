package com.digitalzombie.camstream;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class WatchdogReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (!AppPrefs.enabled(context)) return;
        Watchdog.schedule(context, Watchdog.INTERVAL_MS);
        if (!StreamService.isRunning()) StreamService.start(context);
    }
}
