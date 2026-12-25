package com.phonecam.cctv;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** Fired by the alarm that CameraApp sets after a crash. */
public class RestartReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            if (context.getSharedPreferences(CameraService.PREFS, Context.MODE_PRIVATE)
                    .getBoolean(CameraService.KEY_WAS_RUNNING, false)) {
                AutoStart.start(context);
            }
        } catch (Exception e) {
            Log.w("PhoneCamCCTV", "Restart failed", e);
        }
    }
}
