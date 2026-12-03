package com.phonecam.cctv;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public class MainActivity extends Activity {

    private static final int REQUEST_PERMISSIONS = 1;
    private static final int[] HEIGHTS = {480, 720, 1080};
    private static final String[] HEIGHT_LABELS = {
            "Low (480p) – smoothest on old phones", "Medium (720p)", "High (1080p)"};

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable refresher = new Runnable() {
        @Override
        public void run() {
            refresh();
            ui.postDelayed(this, 1000);
        }
    };

    private TextView status;
    private TextView url;
    private TextView hint;
    private Button toggle;
    private Spinner cameraChoice;
    private Spinner resolution;
    private EditText password;
    private EditText port;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        status = findViewById(R.id.status);
        url = findViewById(R.id.url);
        hint = findViewById(R.id.hint);
        toggle = findViewById(R.id.toggle);
        cameraChoice = findViewById(R.id.camera);
        resolution = findViewById(R.id.resolution);
        password = findViewById(R.id.password);
        port = findViewById(R.id.port);

        cameraChoice.setAdapter(adapter(new String[]{"Back camera", "Front camera"}));
        resolution.setAdapter(adapter(HEIGHT_LABELS));

        SharedPreferences prefs = getSharedPreferences(CameraService.PREFS, MODE_PRIVATE);
        cameraChoice.setSelection(prefs.getBoolean(CameraService.KEY_FRONT, false) ? 1 : 0);
        int height = prefs.getInt(CameraService.KEY_HEIGHT, 720);
        for (int i = 0; i < HEIGHTS.length; i++) {
            if (HEIGHTS[i] == height) resolution.setSelection(i);
        }
        password.setText(prefs.getString(CameraService.KEY_PASSWORD, ""));
        port.setText(String.valueOf(prefs.getInt(CameraService.KEY_PORT, 8080)));

        toggle.setOnClickListener(v -> {
            if (CameraService.running) {
                stopService(new Intent(this, CameraService.class));
                ui.postDelayed(this::refresh, 300);
            } else {
                startCameraIfAllowed();
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        ui.post(refresher);
    }

    @Override
    protected void onPause() {
        ui.removeCallbacks(refresher);
        super.onPause();
    }

    private ArrayAdapter<String> adapter(String[] items) {
        ArrayAdapter<String> a =
                new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, items);
        a.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        return a;
    }

    private void startCameraIfAllowed() {
        if (Build.VERSION.SDK_INT >= 23) {
            List<String> needed = new ArrayList<>();
            if (checkSelfPermission(Manifest.permission.CAMERA)
                    != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.CAMERA);
            }
            if (Build.VERSION.SDK_INT >= 33
                    && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS);
            }
            if (!needed.isEmpty()) {
                requestPermissions(needed.toArray(new String[0]), REQUEST_PERMISSIONS);
                return;
            }
        }
        startCamera();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode != REQUEST_PERMISSIONS) return;
        // The camera permission is essential; the notification one is optional.
        if (Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED) {
            startCamera();
        } else {
            Toast.makeText(this, "Camera permission is needed to share the camera.",
                    Toast.LENGTH_LONG).show();
        }
    }

    private void startCamera() {
        int portNumber;
        try {
            portNumber = Integer.parseInt(port.getText().toString().trim());
        } catch (NumberFormatException e) {
            portNumber = -1;
        }
        if (portNumber < 1024 || portNumber > 65535) {
            Toast.makeText(this, "Port must be between 1024 and 65535.", Toast.LENGTH_LONG).show();
            return;
        }

        getSharedPreferences(CameraService.PREFS, MODE_PRIVATE).edit()
                .putInt(CameraService.KEY_PORT, portNumber)
                .putString(CameraService.KEY_PASSWORD, password.getText().toString())
                .putBoolean(CameraService.KEY_FRONT, cameraChoice.getSelectedItemPosition() == 1)
                .putInt(CameraService.KEY_HEIGHT, HEIGHTS[resolution.getSelectedItemPosition()])
                .apply();

        CameraService.lastError = null;
        Intent intent = new Intent(this, CameraService.class);
        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(intent);
        } else {
            startService(intent);
        }
        ui.postDelayed(this::refresh, 500);
    }

    private void refresh() {
        boolean on = CameraService.running;
        String error = CameraService.lastError;

        toggle.setText(on ? "Stop camera" : "Start camera");
        cameraChoice.setEnabled(!on);
        resolution.setEnabled(!on);
        password.setEnabled(!on);
        port.setEnabled(!on);

        if (on) {
            String ip = localIp();
            int p = getSharedPreferences(CameraService.PREFS, MODE_PRIVATE)
                    .getInt(CameraService.KEY_PORT, 8080);
            if (ip == null) {
                status.setText("Camera is on, but Wi-Fi is not connected");
                url.setText("");
                hint.setText("Connect this phone to your Wi-Fi.");
            } else {
                status.setText(error != null ? error : "Camera is on. Watch it at:");
                url.setText("http://" + ip + ":" + p);
                hint.setText("Type this address into a browser on any phone or computer "
                        + "on the same Wi-Fi."
                        + (password.getText().length() > 0
                        ? " User name: anything. Password: the one below." : ""));
            }
        } else {
            status.setText(error != null ? error : "Camera is off");
            url.setText("");
            hint.setText("");
        }
    }

    /** The phone's address on the local network, preferring Wi-Fi. */
    private static String localIp() {
        String fallback = null;
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) {
                        if (ni.getName().startsWith("wlan")) return a.getHostAddress();
                        if (fallback == null) fallback = a.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return fallback;
    }
}
