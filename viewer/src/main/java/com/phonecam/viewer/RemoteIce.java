package com.phonecam.viewer;

import com.phonecam.protocol.Protocol;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** Parses the {@code ice} array of a camera offer (docs/REMOTE.md sections 4 and 6). Pure Java. */
final class RemoteIce {

    private RemoteIce() {
    }

    static final class Server {
        final List<String> urls = new ArrayList<String>();
        String username;
        String credential;
    }

    /**
     * Entries look like {@code {"urls":["stun:..."]}} or
     * {@code {"urls":"turn:...","username":"u","credential":"c"}}. Falls back to the default STUN
     * server when nothing usable is given.
     */
    static List<Server> parse(JSONArray ice) {
        List<Server> out = new ArrayList<Server>();
        if (ice != null) {
            for (int i = 0; i < ice.length(); i++) {
                JSONObject o = ice.optJSONObject(i);
                if (o == null) continue;
                Server s = new Server();
                JSONArray urls = o.optJSONArray("urls");
                if (urls != null) {
                    for (int k = 0; k < urls.length(); k++) {
                        String u = urls.optString(k);
                        if (u != null && u.length() > 0) s.urls.add(u);
                    }
                } else {
                    String u = o.optString("urls", "");
                    if (u.length() > 0) s.urls.add(u);
                }
                if (s.urls.isEmpty()) continue;
                String user = o.optString("username", "");
                String cred = o.optString("credential", "");
                if (user.length() > 0) s.username = user;
                if (cred.length() > 0) s.credential = cred;
                out.add(s);
            }
        }
        if (out.isEmpty()) {
            Server s = new Server();
            s.urls.add(Protocol.STUN_URL);
            out.add(s);
        }
        return out;
    }
}
