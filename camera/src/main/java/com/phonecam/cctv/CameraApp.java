package com.phonecam.cctv;

import android.app.AlarmManager;
import android.app.Application;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.util.Log;

/** Restarts the camera after a crash (docs/RELIABILITY.md section 2). */
public class CameraApp extends Application {

    private static final String TAG = "PhoneCamCCTV";
    private static final long RESTART_DELAY_MS = 5_000;

    @Override
    public void onCreate() {
        super.onCreate();
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            try {
                onCrash(error);
            } catch (Throwable t) {
                Log.e(TAG, "Crash handling failed", t);
            }
            if (previous != null) previous.uncaughtException(thread, error);
        });
    }

    private void onCrash(Throwable error) {
        SharedPreferences prefs = getSharedPreferences(CameraService.PREFS, MODE_PRIVATE);
        long now = System.currentTimeMillis();
        String first = String.valueOf(error);
        int nl = first.indexOf('\n');
        if (nl >= 0) first = first.substring(0, nl);
        // commit(), not apply(): the process is about to die.
        SharedPreferences.Editor edit = prefs.edit()
                .putLong(CameraService.KEY_LAST_CRASH_TIME, now)
                .putString(CameraService.KEY_LAST_CRASH, first);
        if (!prefs.getBoolean(CameraService.KEY_WAS_RUNNING, false)) {
            edit.commit();
            return;
        }
        String history = RestartLimiter.tryAcquire(
                prefs.getString(CameraService.KEY_RESTARTS, ""), now);
        if (history == null) {
            edit.putLong(CameraService.KEY_RESTART_BLOCKED, now).commit();
            AutoStart.notifyStopped(this);
            return;
        }
        edit.putString(CameraService.KEY_RESTARTS, history)
                .remove(CameraService.KEY_RESTART_BLOCKED)
                .commit();
        int flags = PendingIntent.FLAG_UPDATE_CURRENT
                | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent restart = PendingIntent.getBroadcast(this, 3,
                new Intent(this, RestartReceiver.class), flags);
        AlarmManager alarms = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
        if (alarms != null) {
            alarms.set(AlarmManager.RTC_WAKEUP, now + RESTART_DELAY_MS, restart);
        }
    }
}
