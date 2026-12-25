package com.phonecam.cctv;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.util.Log;

/** Starting the camera without the user, and the "tap to start again" fallback. */
final class AutoStart {

    private static final String TAG = "PhoneCamCCTV";
    private static final String CHANNEL = "stopped";
    private static final int NOTIFICATION_ID = 2;

    private AutoStart() {
    }

    static boolean hasCameraPermission(Context c) {
        return Build.VERSION.SDK_INT < 23
                || c.checkSelfPermission(Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED;
    }

    /** Starts the service as a foreground service; posts the notification when that fails. */
    static void start(Context c) {
        try {
            if (!hasCameraPermission(c)) {
                notifyStopped(c);
                return;
            }
            Intent i = new Intent(c, CameraService.class)
                    .putExtra(CameraService.EXTRA_AUTO, true);
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
            else c.startService(i);
        } catch (Exception e) {
            Log.w(TAG, "Could not start the camera automatically", e);
            notifyStopped(c);
        }
    }

    @SuppressWarnings("deprecation")
    static void notifyStopped(Context c) {
        try {
            NotificationManager nm =
                    (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            Notification.Builder b;
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Camera stopped",
                        NotificationManager.IMPORTANCE_HIGH));
                b = new Notification.Builder(c, CHANNEL);
            } else {
                b = new Notification.Builder(c).setPriority(Notification.PRIORITY_HIGH)
                        .setDefaults(Notification.DEFAULT_ALL);
            }
            Intent open = new Intent(c, MainActivity.class)
                    .putExtra(MainActivity.EXTRA_AUTOSTART, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT
                    | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
            String text = "PhoneCam stopped — tap to start the camera again";
            b.setSmallIcon(R.drawable.ic_stat_cam)
                    .setContentTitle("PhoneCam CCTV")
                    .setContentText(text)
                    .setStyle(new Notification.BigTextStyle().bigText(text))
                    .setContentIntent(PendingIntent.getActivity(c, 2, open, flags))
                    .setAutoCancel(true);
            nm.notify(NOTIFICATION_ID, b.build());
        } catch (Exception e) {
            Log.w(TAG, "Could not show the stopped notification", e);
        }
    }

    static void cancelStopped(Context c) {
        try {
            ((NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE))
                    .cancel(NOTIFICATION_ID);
        } catch (Exception e) {
            Log.w(TAG, "Could not remove the notification", e);
        }
    }
}
