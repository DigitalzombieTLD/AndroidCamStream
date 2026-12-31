package com.digitalzombie.camstream;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.telephony.SmsManager;

import java.util.ArrayList;

final class SmsSender {
    private SmsSender() {}

    /** Sends an SMS; returns "sent" or a short error description. Never throws. */
    static String send(Context ctx, String number, String text) {
        try {
            if (ctx.checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
                return "no SMS permission (grant it in the app)";
            }
            if (!ctx.getPackageManager().hasSystemFeature(PackageManager.FEATURE_TELEPHONY)) {
                return "this device has no telephony";
            }
            SmsManager sm = android.os.Build.VERSION.SDK_INT >= 31 ? ctx.getSystemService(SmsManager.class)
                    : SmsManager.getDefault();
            if (sm == null) return "no SMS service";
            ArrayList<String> parts = sm.divideMessage(text);
            if (parts.size() > 1) sm.sendMultipartTextMessage(number, null, parts, null, null);
            else sm.sendTextMessage(number, null, text, null, null);
            return "sent";
        } catch (RuntimeException e) {
            return "failed: " + e.getMessage();
        }
    }
}
