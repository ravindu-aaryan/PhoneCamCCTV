package com.phonecam.cctv;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.util.Log;

/** Starts the camera again after the phone was turned on or the app was updated. */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            String a = intent == null ? null : intent.getAction();
            if (!Intent.ACTION_BOOT_COMPLETED.equals(a)
                    && !"android.intent.action.QUICKBOOT_POWERON".equals(a)
                    && !"com.htc.intent.action.QUICKBOOT_POWERON".equals(a)
                    && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(a)) {
                return;
            }
            SharedPreferences prefs =
                    context.getSharedPreferences(CameraService.PREFS, Context.MODE_PRIVATE);
            if (prefs.getBoolean(CameraService.KEY_AUTOSTART, true)
                    && prefs.getBoolean(CameraService.KEY_WAS_RUNNING, false)) {
                AutoStart.start(context);
            }
        } catch (Exception e) {
            Log.w("PhoneCamCCTV", "Auto-start failed", e);
        }
    }
}
