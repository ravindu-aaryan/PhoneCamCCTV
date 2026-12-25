package com.phonecam.cctv;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.Switch;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import com.phonecam.protocol.FirebaseRest;
import com.phonecam.protocol.Protocol;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

public class MainActivity extends Activity {

    static final String EXTRA_AUTOSTART = "autostart";

    private static final int REQUEST_PERMISSIONS = 1;
    private static final int[] HEIGHTS = {480, 720, 1080};
    private static final String[] HEIGHT_LABELS = {
            "Low (480p) – smoothest on old phones", "Medium (720p)", "High (1080p)"};

    private static final String[] FPS_LABELS = {
            "5 fps", "10 fps", "15 fps", "20 fps", "30 fps"};
    private static final String[] WIFI_PREFIXES = {"wlan", "ap", "swlan", "softap"};
    private static final String[] MOBILE_PREFIXES = {"rmnet", "ccmni", "pdp", "v4-rmnet", "tun"};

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
    private Spinner fpsChoice;
    private Spinner orientationChoice;
    private static final String[] ORIENTATION_LABELS = {
            "Auto (recommended)", "Upright", "Rotate 90\u00b0", "Upside down", "Rotate 270\u00b0"};
    private static final String[] ORIENTATION_VALUES = {"auto", "0", "90", "180", "270"};
    private CheckBox audioBox;
    private EditText nameField;
    private EditText password;
    private EditText port;
    private Switch remoteSwitch;
    private EditText remoteDb;
    private EditText turnKeyId;
    private EditText turnKeyToken;
    private Button shareCode;
    private Button resetPairing;
    private TextView remoteStatus;
    private CheckBox autostartBox;
    private Button testButton;
    private boolean autostartRequested;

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
        fpsChoice = findViewById(R.id.fps);
        orientationChoice = findViewById(R.id.orientation);
        audioBox = findViewById(R.id.audio);
        nameField = findViewById(R.id.name);
        password = findViewById(R.id.password);
        port = findViewById(R.id.port);
        remoteSwitch = findViewById(R.id.remote_enabled);
        remoteDb = findViewById(R.id.remote_db);
        turnKeyId = findViewById(R.id.turn_key_id);
        turnKeyToken = findViewById(R.id.turn_key_token);
        shareCode = findViewById(R.id.share_code);
        resetPairing = findViewById(R.id.reset_pairing);
        remoteStatus = findViewById(R.id.remote_status);
        autostartBox = findViewById(R.id.autostart);
        testButton = findViewById(R.id.test_remote);

        cameraChoice.setAdapter(adapter(new String[]{"Back camera", "Front camera"}));
        resolution.setAdapter(adapter(HEIGHT_LABELS));
        fpsChoice.setAdapter(adapter(FPS_LABELS));
        orientationChoice.setAdapter(adapter(ORIENTATION_LABELS));

        SharedPreferences prefs = getSharedPreferences(CameraService.PREFS, MODE_PRIVATE);
        cameraChoice.setSelection(prefs.getBoolean(CameraService.KEY_FRONT, false) ? 1 : 0);
        int height = prefs.getInt(CameraService.KEY_HEIGHT, 720);
        for (int i = 0; i < HEIGHTS.length; i++) {
            if (HEIGHTS[i] == height) resolution.setSelection(i);
        }
        int fps = prefs.getInt(CameraService.KEY_FPS, 15);
        for (int i = 0; i < Protocol.FPS_VALUES.length; i++) {
            if (Protocol.FPS_VALUES[i] == fps) fpsChoice.setSelection(i);
        }
        String savedOrientation = prefs.getString(CameraService.KEY_ORIENTATION, "auto");
        for (int i = 0; i < ORIENTATION_VALUES.length; i++) {
            if (ORIENTATION_VALUES[i].equals(savedOrientation)) orientationChoice.setSelection(i);
        }
        audioBox.setChecked(prefs.getBoolean(CameraService.KEY_AUDIO, true));
        String savedName = prefs.getString(CameraService.KEY_NAME, "");
        nameField.setText(savedName == null || savedName.isEmpty() ? Build.MODEL : savedName);
        password.setText(prefs.getString(CameraService.KEY_PASSWORD, ""));
        port.setText(String.valueOf(prefs.getInt(CameraService.KEY_PORT, 8080)));

        remoteSwitch.setChecked(prefs.getBoolean(RemoteSettings.KEY_ENABLED, false));
        remoteDb.setText(prefs.getString(RemoteSettings.KEY_DB, ""));
        turnKeyId.setText(prefs.getString(RemoteSettings.KEY_TURN_ID, ""));
        turnKeyToken.setText(prefs.getString(RemoteSettings.KEY_TURN_TOKEN, ""));
        remoteSwitch.setOnCheckedChangeListener((button, checked) -> {
            // The pairing token is created the first time outside access is switched on.
            if (checked) RemoteSettings.ensureToken(
                    getSharedPreferences(CameraService.PREFS, MODE_PRIVATE));
        });
        shareCode.setOnClickListener(v -> sharePairingCode());
        resetPairing.setOnClickListener(v -> confirmResetPairing());
        testButton.setOnClickListener(v -> testOutsideAccess());
        autostartBox.setChecked(prefs.getBoolean(CameraService.KEY_AUTOSTART, true));
        autostartBox.setOnCheckedChangeListener((button, checked) ->
                getSharedPreferences(CameraService.PREFS, MODE_PRIVATE).edit()
                        .putBoolean(CameraService.KEY_AUTOSTART, checked).apply());
        takeAutostart(getIntent());

        toggle.setOnClickListener(v -> {
            if (CameraService.running) {
                getSharedPreferences(CameraService.PREFS, MODE_PRIVATE).edit()
                        .putBoolean(CameraService.KEY_WAS_RUNNING, false).apply();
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
        if (autostartRequested) {
            autostartRequested = false;
            if (!CameraService.running) {
                startCameraIfAllowed();
            } else if (CameraService.cameraBlocked) {
                // Restarting from the visible app gives the service access to the camera.
                stopService(new Intent(this, CameraService.class));
                ui.postDelayed(this::startCameraIfAllowed, 800);
            }
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        takeAutostart(intent);
    }

    /** Remembers the request of the "tap to start" notification, once. */
    private void takeAutostart(Intent intent) {
        if (intent == null || !intent.getBooleanExtra(EXTRA_AUTOSTART, false)) return;
        intent.removeExtra(EXTRA_AUTOSTART);
        // A relaunch from the recent apps list carries the old extra again: ignore that.
        if ((intent.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0) {
            autostartRequested = true;
        }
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
            if (audioBox.isChecked()
                    && checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.RECORD_AUDIO);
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
        // The camera permission is essential; the microphone and notification ones are optional.
        if (Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED) {
            if (audioBox.isChecked()
                    && checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(this, "Sound needs the microphone permission. "
                        + "The camera starts without sound.", Toast.LENGTH_LONG).show();
            }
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
        if (remoteSwitch.isChecked() && password.getText().toString().isEmpty()) {
            // Outside access must never be open to anyone who learns the pairing code.
            Toast.makeText(this, "Set a password before turning on outside access.",
                    Toast.LENGTH_LONG).show();
            password.requestFocus();
            return;
        }

        getSharedPreferences(CameraService.PREFS, MODE_PRIVATE).edit()
                .putInt(CameraService.KEY_PORT, portNumber)
                .putString(CameraService.KEY_PASSWORD, password.getText().toString())
                .putBoolean(CameraService.KEY_FRONT, cameraChoice.getSelectedItemPosition() == 1)
                .putInt(CameraService.KEY_HEIGHT, HEIGHTS[resolution.getSelectedItemPosition()])
                .putInt(CameraService.KEY_FPS, Protocol.FPS_VALUES[fpsChoice.getSelectedItemPosition()])
                .putString(CameraService.KEY_ORIENTATION,
                        ORIENTATION_VALUES[orientationChoice.getSelectedItemPosition()])
                .putBoolean(CameraService.KEY_AUDIO, audioBox.isChecked())
                .putString(CameraService.KEY_NAME, nameField.getText().toString().trim())
                .apply();

        SharedPreferences prefs = getSharedPreferences(CameraService.PREFS, MODE_PRIVATE);
        boolean remoteOn = remoteSwitch.isChecked();
        String db = RemoteSettings.normalizeDb(remoteDb.getText().toString());
        if (remoteOn && db == null) {
            Toast.makeText(this, "Outside access needs the Firebase database URL "
                    + "(https://...). Fix it or switch outside access off.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        SharedPreferences.Editor remoteEdit = prefs.edit()
                .putBoolean(RemoteSettings.KEY_ENABLED, remoteOn)
                .putString(RemoteSettings.KEY_DB, db != null ? db : remoteDb.getText().toString().trim())
                .putString(RemoteSettings.KEY_TURN_ID, turnKeyId.getText().toString().trim())
                .putString(RemoteSettings.KEY_TURN_TOKEN, turnKeyToken.getText().toString().trim());
        remoteEdit.apply();
        if (remoteOn) RemoteSettings.ensureToken(prefs);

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
        fpsChoice.setEnabled(!on);
        orientationChoice.setEnabled(!on);
        audioBox.setEnabled(!on);
        nameField.setEnabled(!on);
        password.setEnabled(!on);
        port.setEnabled(!on);
        remoteSwitch.setEnabled(!on);
        remoteDb.setEnabled(!on);
        turnKeyId.setEnabled(!on);
        turnKeyToken.setEnabled(!on);
        resetPairing.setEnabled(!on);
        autostartBox.setEnabled(!on);
        remoteStatus.setText(remoteLine(on));

        if (on) {
            String sound = soundLine();
            List<String> ips = localIps();
            int p = getSharedPreferences(CameraService.PREFS, MODE_PRIVATE)
                    .getInt(CameraService.KEY_PORT, 8080);
            if (ips.isEmpty()) {
                status.setText("Camera is on, but Wi-Fi is not connected");
                url.setText("");
                hint.setText("Connect this phone to your Wi-Fi.");
            } else {
                status.setText(error != null ? error : "Camera is on. Watch it at:");
                StringBuilder lines = new StringBuilder();
                for (String ip : ips) {
                    if (lines.length() > 0) lines.append('\n');
                    lines.append("http://").append(ip).append(':').append(p);
                }
                url.setText(lines.toString());
                hint.setText("The PhoneCam Viewer app finds this camera automatically. "
                        + "Or type an address into a browser on any phone or computer "
                        + "on the same Wi-Fi."
                        + (password.getText().length() > 0
                        ? " User name: anything. Password: the one below." : "")
                        + "\n" + sound);
            }
        } else {
            status.setText(error != null ? error : "Camera is off");
            url.setText("");
            hint.setText("");
        }
    }

    private String remoteLine(boolean cameraOn) {
        String state = cameraOn ? RemoteAccess.uiState : "off";
        String first;
        switch (state) {
            case "online":
                first = "Outside access: online";
                break;
            case "connecting":
                first = "Outside access: connecting";
                break;
            case "error": {
                String d = RemoteAccess.uiDetail;
                first = "Outside access: error" + (d == null || d.isEmpty() ? "" : ": " + d);
                break;
            }
            default:
                first = "Outside access: off";
                break;
        }
        if (!cameraOn || state.equals("off")) return first;
        return first + "\nRelay: " + (RemoteAccess.uiRelay ? "ready" : "not available")
                + "\nRemote viewers: " + RemoteAccess.uiViewers;
    }

    /** Validates the fields, saves database and token, opens the share sheet with the code. */
    private void sharePairingCode() {
        String db = RemoteSettings.normalizeDb(remoteDb.getText().toString());
        if (db == null) {
            Toast.makeText(this, "Enter the Firebase database URL first (https://...).",
                    Toast.LENGTH_LONG).show();
            return;
        }
        SharedPreferences prefs = getSharedPreferences(CameraService.PREFS, MODE_PRIVATE);
        String token = RemoteSettings.ensureToken(prefs);
        if (!CameraService.running) prefs.edit().putString(RemoteSettings.KEY_DB, db).apply();
        String name = nameField.getText().toString().trim();
        if (name.isEmpty()) name = Build.MODEL;
        try {
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("text/plain");
            send.putExtra(Intent.EXTRA_TEXT, RemoteSettings.shareText(db, token, name));
            startActivity(Intent.createChooser(send, "Share pairing code"));
        } catch (Exception e) {
            Toast.makeText(this, "Could not share the code: " + e.getMessage(),
                    Toast.LENGTH_LONG).show();
        }
    }

    /** Runs the checks of docs/RELIABILITY.md section 5 with what is typed in the fields. */
    private void testOutsideAccess() {
        SharedPreferences prefs = getSharedPreferences(CameraService.PREFS, MODE_PRIVATE);
        final OutsideTest.Input in = new OutsideTest.Input();
        in.password = password.getText().toString();
        String typed = remoteDb.getText().toString().trim();
        String normalized = RemoteSettings.normalizeDb(typed);
        in.db = normalized != null ? normalized : typed;
        in.token = RemoteSettings.ensureToken(prefs);
        in.turnKeyId = turnKeyId.getText().toString();
        in.turnKeyToken = turnKeyToken.getText().toString();
        if (CameraService.running && prefs.getBoolean(RemoteSettings.KEY_ENABLED, false)) {
            in.cameraState = RemoteAccess.uiState;
        }
        in.now = System.currentTimeMillis();

        testButton.setEnabled(false);
        testButton.setText("Testing\u2026");
        new Thread(() -> {
            String result;
            try {
                StringBuilder sb = new StringBuilder();
                for (OutsideTest.Line line : OutsideTest.run(in, realNet(in.db))) {
                    sb.append(line).append('\n');
                }
                result = sb.toString().trim();
            } catch (Exception e) {
                result = "\u2717 The test failed: " + e.getMessage();
            }
            final String text = result;
            // The report never contains the password, pairing token or API token.
            final String report = "PhoneCam outside access test\nAndroid "
                    + Build.VERSION.RELEASE + ", " + Build.MANUFACTURER + " " + Build.MODEL
                    + "\nDatabase: " + OutsideTest.host(in.db) + "\n" + text;
            ui.post(() -> showTestResult(text, report));
        }, "outside-test").start();
    }

    private void showTestResult(String text, String report) {
        testButton.setEnabled(true);
        testButton.setText("Test outside access");
        if (isFinishing() || isDestroyed()) return;
        try {
            new AlertDialog.Builder(this)
                    .setTitle("Outside access test")
                    .setMessage(text)
                    .setPositiveButton("Copy report", (DialogInterface d, int which) -> {
                        ClipboardManager clipboard =
                                (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                        clipboard.setPrimaryClip(ClipData.newPlainText("PhoneCam report", report));
                        Toast.makeText(this, "Report copied.", Toast.LENGTH_SHORT).show();
                    })
                    .setNegativeButton("Close", null)
                    .show();
        } catch (Exception e) {
            Log.w("PhoneCamCCTV", "Could not show the test result", e);
        }
    }

    private static OutsideTest.Net realNet(String db) {
        // Only used when the address passed the format check, so the constructor gets a URL.
        final FirebaseRest rest = new FirebaseRest(db);
        return new OutsideTest.Net() {
            @Override
            public void put(String path, String json) throws IOException {
                rest.put(path, json);
            }

            @Override
            public String get(String path) throws IOException {
                return rest.get(path);
            }

            @Override
            public void delete(String path) throws IOException {
                rest.delete(path);
            }

            @Override
            public String turn(String keyId, String apiToken) throws IOException {
                return new TurnCredentials.HttpFetcher().fetch(keyId, apiToken);
            }
        };
    }

    private void confirmResetPairing() {
        new AlertDialog.Builder(this)
                .setTitle("Reset pairing?")
                .setMessage("Every viewer paired so far stops working until you share the new "
                        + "pairing code with it.")
                .setPositiveButton("Reset", (DialogInterface d, int which) -> {
                    RemoteSettings.resetToken(
                            getSharedPreferences(CameraService.PREFS, MODE_PRIVATE));
                    Toast.makeText(this, "New pairing created. Share the code again.",
                            Toast.LENGTH_LONG).show();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private String soundLine() {
        boolean wanted = getSharedPreferences(CameraService.PREFS, MODE_PRIVATE)
                .getBoolean(CameraService.KEY_AUDIO, true);
        if (!wanted) return "Sound: off";
        if (Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            return "Sound: no permission";
        }
        int n = CameraService.audioListeners;
        return n > 0 ? "Sound: on (" + n + (n == 1 ? " listener)" : " listeners)") : "Sound: on";
    }

    /**
     * Addresses other devices can use to reach this phone, Wi-Fi first. Never includes
     * mobile-data or VPN interfaces.
     */
    @SuppressWarnings("deprecation")
    private List<String> localIps() {
        Set<String> found = new LinkedHashSet<>();
        try {
            WifiManager wm = (WifiManager) getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            WifiInfo info = wm == null ? null : wm.getConnectionInfo();
            int ip = info == null ? 0 : info.getIpAddress();
            if (ip != 0) found.add(ipToString(ip));
        } catch (Exception ignored) {
        }
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                String name = ni.getName();
                if (startsWithAny(name, MOBILE_PREFIXES) || !startsWithAny(name, WIFI_PREFIXES)) {
                    continue;
                }
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) {
                        found.add(a.getHostAddress());
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return new ArrayList<>(found);
    }

    /** WifiInfo gives the address as a little-endian int. */
    private static String ipToString(int ip) {
        return (ip & 0xff) + "." + ((ip >> 8) & 0xff) + "."
                + ((ip >> 16) & 0xff) + "." + ((ip >> 24) & 0xff);
    }

    private static boolean startsWithAny(String s, String[] prefixes) {
        for (String p : prefixes) if (s.startsWith(p)) return true;
        return false;
    }
}
