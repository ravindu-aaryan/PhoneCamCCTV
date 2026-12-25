package com.phonecam.viewer;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import com.phonecam.protocol.FirebaseRest;
import com.phonecam.protocol.Protocol;
import com.phonecam.protocol.RemotePairing;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Launcher screen: discovered and saved cameras. */
public class CameraListActivity extends Activity {

    private static final int ROW_HEADER = 0;
    private static final int ROW_CAMERA = 1;
    private static final long PRESENCE_POLL_MS = 30000;

    private static final class Row {
        final int type;
        final String title;
        final CameraInfo cam;
        final boolean saved;
        final boolean online;

        Row(int type, String title, CameraInfo cam, boolean saved, boolean online) {
            this.type = type;
            this.title = title;
            this.cam = cam;
            this.saved = saved;
            this.online = online;
        }
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, CameraInfo> discovered = new LinkedHashMap<String, CameraInfo>();
    private final List<Row> rows = new ArrayList<Row>();
    private List<CameraInfo> saved = new ArrayList<CameraInfo>();

    private Discovery discovery;
    private boolean scanning;
    private boolean connecting;
    private boolean destroyed;
    private AlertDialog dialog;

    private TextView banner;
    private TextView status;
    private TextView help;
    private ListView listView;
    private RowAdapter adapter;

    private final Map<String, Presence> presence = new HashMap<String, Presence>(); // by token
    private ExecutorService presenceExec; // non-null while the list is visible

    private final Runnable presenceTick = new Runnable() {
        @Override
        public void run() {
            if (presenceExec == null) return;
            pollPresence();
            adapter.notifyDataSetChanged(); // "last seen" ages even without news
            main.postDelayed(this, PRESENCE_POLL_MS);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_camera_list);
        banner = (TextView) findViewById(R.id.list_banner);
        status = (TextView) findViewById(R.id.list_status);
        help = (TextView) findViewById(R.id.list_help);
        listView = (ListView) findViewById(R.id.list_list);
        adapter = new RowAdapter();
        listView.setAdapter(adapter);
        discovery = new Discovery(this);

        listView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                if (position < 0 || position >= rows.size()) return;
                Row r = rows.get(position);
                if (r.type != ROW_CAMERA) return;
                CameraInfo c = withSavedPassword(r.cam);
                if (!c.hasLan()) {
                    openViewer(c); // away-only camera: remote mode directly
                } else {
                    connect(c);
                }
            }
        });
        listView.setOnItemLongClickListener(new AdapterView.OnItemLongClickListener() {
            @Override
            public boolean onItemLongClick(AdapterView<?> parent, View view, int position,
                                           long id) {
                if (position < 0 || position >= rows.size()) return false;
                Row r = rows.get(position);
                if (r.type != ROW_CAMERA || !r.saved) return false;
                showSavedMenu(r.cam);
                return true;
            }
        });
        ((Button) findViewById(R.id.list_scan)).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startScan();
            }
        });
        ((Button) findViewById(R.id.list_add)).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showAddDialog();
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        startScan();
        presenceExec = Executors.newSingleThreadExecutor();
        main.post(presenceTick);
    }

    @Override
    protected void onPause() {
        super.onPause();
        main.removeCallbacks(presenceTick);
        if (presenceExec != null) {
            presenceExec.shutdownNow();
            presenceExec = null;
        }
        discovery.stop();
        scanning = false;
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        discovery.stop();
        dismissDialog();
        super.onDestroy();
    }

    // ---- scanning ----

    private void startScan() {
        discovered.clear();
        scanning = true;
        updateBanner();
        refresh();
        discovery.start(new Discovery.Listener() {
            @Override
            public void onCameraFound(CameraInfo c) {
                if (destroyed) return;
                discovered.put(c.key(), c);
                refresh();
            }

            @Override
            public void onScanFinished() {
                if (destroyed) return;
                scanning = false;
                refresh();
            }
        });
    }

    @SuppressWarnings("deprecation")
    private void updateBanner() {
        boolean wifi = false;
        try {
            ConnectivityManager cm =
                    (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            NetworkInfo ni = cm == null ? null : cm.getActiveNetworkInfo();
            wifi = ni != null && ni.isConnected()
                    && (ni.getType() == ConnectivityManager.TYPE_WIFI
                    || ni.getType() == ConnectivityManager.TYPE_ETHERNET);
        } catch (RuntimeException e) {
            wifi = true; // cannot tell: do not nag
        }
        banner.setVisibility(wifi ? View.GONE : View.VISIBLE);
    }

    private void refresh() {
        saved = CameraStore.load(this);
        rows.clear();
        rows.add(new Row(ROW_HEADER, "Cameras on this Wi-Fi", null, false, false));
        for (CameraInfo c : discovered.values()) {
            rows.add(new Row(ROW_CAMERA, null, withSavedPassword(c), isSaved(c.key()), true));
        }
        rows.add(new Row(ROW_HEADER, "Saved cameras", null, false, false));
        for (CameraInfo c : saved) {
            rows.add(new Row(ROW_CAMERA, null, c, true, discovered.containsKey(c.key())));
        }
        adapter.notifyDataSetChanged();

        if (scanning) {
            status.setText("Searching…");
        } else if (discovered.isEmpty()) {
            status.setText("No cameras found");
        } else {
            status.setText(discovered.size() == 1 ? "1 camera found"
                    : discovered.size() + " cameras found");
        }
        help.setVisibility(!scanning && discovered.isEmpty() ? View.VISIBLE : View.GONE);
    }

    private boolean isSaved(String key) {
        for (CameraInfo c : saved) if (c.key().equals(key)) return true;
        return false;
    }

    private CameraInfo withSavedPassword(CameraInfo c) {
        CameraInfo out = c.copy();
        for (CameraInfo s : saved) {
            if (s.key().equals(c.key())) {
                if (out.password == null) out.password = s.password;
                if (!out.hasRemote()) {
                    out.remoteDb = s.remoteDb;
                    out.remoteToken = s.remoteToken;
                }
                break;
            }
        }
        return out;
    }

    // ---- outside access presence ----

    /** Reads {@code cam} of every paired camera in the list, off the main thread. */
    private void pollPresence() {
        final ExecutorService ex = presenceExec;
        if (ex == null) return;
        final Map<String, String> paired = new LinkedHashMap<String, String>(); // token -> db
        for (Row r : rows) {
            if (r.cam != null && r.cam.hasRemote()) paired.put(r.cam.remoteToken, r.cam.remoteDb);
        }
        for (final Map.Entry<String, String> e : paired.entrySet()) {
            final String token = e.getKey();
            final String db = e.getValue();
            ex.execute(new Runnable() {
                @Override
                public void run() {
                    final Presence p = readPresence(db, token);
                    if (p == null) return; // unreachable: keep what we knew, it ages by itself
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (destroyed) return;
                            presence.put(token, p);
                            adapter.notifyDataSetChanged();
                        }
                    });
                }
            });
        }
    }

    private static Presence readPresence(String db, String token) {
        try {
            String json = new FirebaseRest(db).get(Protocol.remoteRoot(token) + "/cam").trim();
            if (json.equals("null")) return new Presence(0, -1, null);
            JSONObject o = new JSONObject(json);
            JSONArray a = o.optJSONArray("warnings");
            List<String> codes = new ArrayList<String>();
            if (a != null) {
                for (int i = 0; i < a.length(); i++) codes.add(a.optString(i));
            }
            return new Presence(o.optLong("online", 0), o.optInt("battery", -1), codes);
        } catch (IOException e) {
            return null;
        } catch (Exception e) {
            return null; // bad address or unexpected reply
        }
    }

    // ---- connecting ----

    private void connect(final CameraInfo cam) {
        if (connecting) return;
        connecting = true;
        status.setText("Connecting to " + cam.name + "…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                JSONObject st = null;
                ApiClient.ApiException err = null;
                try {
                    st = ApiClient.status(cam);
                } catch (ApiClient.ApiException e) {
                    err = e;
                }
                if (st != null) ApiClient.refreshRemote(cam); // pairing for outside access
                final JSONObject fst = st;
                final ApiClient.ApiException ferr = err;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        connecting = false;
                        if (destroyed) return;
                        refresh();
                        onConnectResult(cam, fst, ferr);
                    }
                });
            }
        }, "phonecam-connect").start();
    }

    private void onConnectResult(CameraInfo cam, JSONObject st, ApiClient.ApiException err) {
        if (err == null) {
            String n = st.optString("name", "");
            if (n.length() > 0 && (cam.name == null || cam.name.equals(cam.key()))) cam.name = n;
            CameraStore.save(this, cam);
            openViewer(cam);
        } else if (err.isAuthError()) {
            askPassword(cam, cam.password != null);
        } else if (cam.hasRemote()) {
            openViewer(cam); // not reachable at home: the viewer falls back to remote mode
        } else {
            Toast.makeText(this, "Can't reach " + cam.name + " (" + cam.key() + "): "
                    + err.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void openViewer(CameraInfo cam) {
        Intent i = new Intent(this, ViewerActivity.class);
        i.putExtra(CameraInfo.EXTRA, cam.toJson().toString());
        startActivity(i);
    }

    // ---- dialogs ----

    private void dismissDialog() {
        if (dialog != null) {
            try {
                dialog.dismiss();
            } catch (RuntimeException e) {
                // window already gone
            }
            dialog = null;
        }
    }

    private void show(AlertDialog.Builder b) {
        dismissDialog();
        if (destroyed || isFinishing()) return;
        dialog = b.create();
        dialog.show();
    }

    private EditText newInput(int inputType, String text) {
        EditText e = new EditText(this);
        e.setInputType(inputType);
        e.setSingleLine(true);
        if (text != null) e.setText(text);
        return e;
    }

    private void askPassword(final CameraInfo cam, boolean wrong) {
        final EditText input = newInput(
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, null);
        input.setHint("Password");
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle(cam.name)
                .setMessage(wrong ? "Wrong password. Enter the camera password."
                        : "This camera is password protected.")
                .setView(input)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("OK", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        CameraInfo c = cam.copy();
                        String p = input.getText().toString();
                        c.password = p.length() == 0 ? null : p;
                        c.authRequired = true;
                        connect(c);
                    }
                });
        show(b);
    }

    private void showSavedMenu(final CameraInfo cam) {
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle(cam.name)
                .setItems(new CharSequence[]{"Remove", "Change password"},
                        new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface d, int which) {
                                if (which == 0) {
                                    CameraStore.remove(CameraListActivity.this, cam.key());
                                    refresh();
                                } else {
                                    showChangePassword(cam);
                                }
                            }
                        });
        show(b);
    }

    private void showChangePassword(final CameraInfo cam) {
        final EditText input = newInput(
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, cam.password);
        input.setHint("Password (empty = none)");
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle("Password for " + cam.name)
                .setView(input)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        CameraInfo c = cam.copy();
                        String p = input.getText().toString();
                        c.password = p.length() == 0 ? null : p;
                        CameraStore.save(CameraListActivity.this, c);
                        refresh();
                    }
                });
        show(b);
    }

    private void showAddDialog() {
        final EditText input = newInput(InputType.TYPE_CLASS_TEXT, null);
        input.setHint("192.168.1.20 or a pairing code");
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle("Add by address")
                .setMessage("IP address of the camera phone (optionally with :port), "
                        + "or the pairing code shared from the camera app")
                .setView(input)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Add", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        String text = input.getText().toString();
                        if (text.contains(Protocol.PAIRING_PREFIX)) {
                            addByPairingCode(text);
                            return;
                        }
                        CameraInfo c = parseAddress(text);
                        if (c == null) {
                            Toast.makeText(CameraListActivity.this,
                                    "Invalid address. Use e.g. 192.168.1.20 or 192.168.1.20:8080",
                                    Toast.LENGTH_LONG).show();
                            return;
                        }
                        connect(withSavedPassword(c));
                    }
                });
        show(b);
    }

    private void addByPairingCode(String text) {
        RemotePairing.Result r;
        try {
            r = RemotePairing.decode(text);
        } catch (IllegalArgumentException e) {
            Toast.makeText(this, "Invalid pairing code: " + e.getMessage(), Toast.LENGTH_LONG)
                    .show();
            return;
        }
        CameraInfo c = pairingCamera(saved, r);
        CameraStore.save(this, c);
        refresh();
        pollPresence();
        Toast.makeText(this, c.hasLan() ? "Pairing updated for " + c.name
                : c.name + " added (away only)", Toast.LENGTH_LONG).show();
    }

    /**
     * Camera for a pairing code: an already saved camera with the same token gets its pairing
     * refreshed, otherwise a new camera without LAN address is made.
     */
    static CameraInfo pairingCamera(List<CameraInfo> saved, RemotePairing.Result r) {
        for (CameraInfo s : saved) {
            if (s.hasRemote() && s.remoteToken.equals(r.token)) {
                CameraInfo c = s.copy();
                c.remoteDb = r.db;
                return c;
            }
        }
        String name = r.name == null || r.name.trim().length() == 0 ? "Camera" : r.name.trim();
        return CameraInfo.remoteOnly(name, r.db, r.token);
    }

    /** Parses "host" or "host:port"; returns null when invalid. */
    static CameraInfo parseAddress(String text) {
        if (text == null) return null;
        String s = text.trim();
        if (s.toLowerCase().startsWith("http://")) s = s.substring(7);
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        if (s.length() == 0) return null;
        String host = s;
        int port = Protocol.DEFAULT_HTTP_PORT;
        int colon = s.lastIndexOf(':');
        if (colon >= 0) {
            host = s.substring(0, colon);
            String ps = s.substring(colon + 1);
            if (ps.length() == 0 || ps.length() > 5) return null;
            for (int i = 0; i < ps.length(); i++) {
                if (ps.charAt(i) < '0' || ps.charAt(i) > '9') return null;
            }
            port = Integer.parseInt(ps);
            if (port < 1 || port > 65535) return null;
        }
        if (host.length() == 0 || host.length() > 253) return null;
        for (int i = 0; i < host.length(); i++) {
            char ch = host.charAt(i);
            boolean ok = (ch >= '0' && ch <= '9') || (ch >= 'a' && ch <= 'z')
                    || (ch >= 'A' && ch <= 'Z') || ch == '.' || ch == '-';
            if (!ok) return null;
        }
        if (host.startsWith(".") || host.endsWith(".") || host.startsWith("-")) return null;
        return new CameraInfo(host + ":" + port, host, port);
    }

    // ---- adapter ----

    private final class RowAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return rows.size();
        }

        @Override
        public Object getItem(int position) {
            return rows.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public int getViewTypeCount() {
            return 2;
        }

        @Override
        public int getItemViewType(int position) {
            return rows.get(position).type;
        }

        @Override
        public boolean areAllItemsEnabled() {
            return false;
        }

        @Override
        public boolean isEnabled(int position) {
            return rows.get(position).type == ROW_CAMERA;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            Row r = rows.get(position);
            if (r.type == ROW_HEADER) {
                TextView t = (TextView) convertView;
                if (t == null) {
                    t = new TextView(CameraListActivity.this);
                    t.setBackgroundColor(0xFFDDDDDD);
                    t.setTextColor(0xFF333333);
                    t.setTextSize(14);
                    t.setPadding(32, 12, 32, 12);
                }
                t.setText(r.title);
                return t;
            }
            View v = convertView;
            if (v == null) {
                v = LayoutInflater.from(CameraListActivity.this)
                        .inflate(R.layout.item_camera, parent, false);
            }
            ((TextView) v.findViewById(R.id.list_item_name)).setText(r.cam.name);
            String detail = r.cam.hasLan() ? r.cam.key() : "Away only";
            Presence p = r.cam.hasRemote() ? presence.get(r.cam.remoteToken) : null;
            if (r.cam.hasRemote() && (p == null || r.online)) detail += "  🌐";
            String state = Presence.listText(r.online, p, System.currentTimeMillis());
            if (state.length() > 0) detail += "  •  " + state;
            if (r.cam.authRequired || r.cam.password != null) detail += "  •  password";
            ((TextView) v.findViewById(R.id.list_item_detail)).setText(detail);
            return v;
        }
    }
}
