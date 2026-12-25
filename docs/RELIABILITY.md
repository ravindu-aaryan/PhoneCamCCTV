# Reliability, auto-start and outside-access self-test (spec)

Goal: the old phone works as an unattended camera for weeks: it starts by itself,
recovers from crashes, camera hiccups and Wi-Fi drops, warns about battery and heat,
and explains in plain words why outside access is not working.

## 1. Camera app: auto-start

- Pref `autostart` (boolean, default **true**). Settings checkbox
  "Start automatically when the phone turns on". Editable while stopped.
- Pref `was_running`: set true when the camera starts, false only when the **user**
  stops it (Stop button or the notification's Stop action). Not changed by crashes,
  shutdowns or the system killing the app.
- Manifest: `RECEIVE_BOOT_COMPLETED`; a `BootReceiver` (exported, for
  `android.intent.action.BOOT_COMPLETED`, `android.intent.action.QUICKBOOT_POWERON`,
  `com.htc.intent.action.QUICKBOOT_POWERON`, and `android.intent.action.MY_PACKAGE_REPLACED`).
  If `autostart && was_running` → start `CameraService` as a foreground service.
- If starting fails (e.g. `ForegroundServiceStartNotAllowedException` on Android 12+,
  `SecurityException` for the camera type on Android 14+, or the camera permission
  was revoked), post a high-importance notification "PhoneCam stopped — tap to start
  the camera again" whose tap opens `MainActivity` with extra `autostart=true`,
  which starts the camera immediately (permissions permitting).

## 2. Camera app: crash and kill recovery

- `CameraService.onStartCommand` returns `START_STICKY`. A null intent (system
  restart after a kill) → resume normally if `was_running`, else `stopSelf()`.
- An `Application` subclass installs an uncaught-exception handler: store
  `last_crash_time` + first line of the stack trace in prefs, schedule a restart in
  5 s with `AlarmManager.set(RTC_WAKEUP)` → a `RestartReceiver` that starts the
  service (same fallback notification as §1 on failure), then delegate to the
  previous default handler. At most **3 automatic restarts per 10 minutes**
  (timestamps in prefs); beyond that, only post the notification.

## 3. Camera app: watchdog (thread in CameraService, every 10 s)

| Check | Action | Warning code |
|---|---|---|
| No preview frame for 20 s while the camera should be open (not reopening, service running; pause does NOT stop preview frames) | Release and reopen the camera on the camera thread | `camera_restarted` |
| HTTP server accept loop has died | Restart the HTTP server on the same port (retry every 10 s) | – |
| Outside access status "error" for more than 2 minutes | Restart RemoteAccess | – |
| Network changed (Wi-Fi lost/regained, new IP) | Re-register NSD, restart the UDP discovery responder, tell RemoteAccess to reconnect now (skip its back-off) | – |

Network changes: `ConnectivityManager.registerDefaultNetworkCallback` on API 24+,
`CONNECTIVITY_ACTION` broadcast receiver on 21–23. Debounce 3 s.
A warning code stays active for 10 minutes after the event.

## 4. Camera app: battery and heat

- From the sticky `ACTION_BATTERY_CHANGED`: level, plugged, and
  `BatteryManager.EXTRA_TEMPERATURE` (tenths of °C).
- Status JSON additions (local `/api/status` and the remote data channel status):
  - `"temperature"`: °C with one decimal, `-1` when unknown
  - `"warnings"`: array of codes, any of
    `battery_low` (≤ 15 % and not charging), `not_charging` (unplugged),
    `hot` (≥ 43 °C), `very_hot` (≥ 48 °C), `camera_restarted`, `crash_recovered`
    (a crash restart in the last 10 minutes)
  - `"throttled"`: true while heat protection is active
  - `"uptime"`: seconds since the service started
- **Heat protection**: when `very_hot`, temporarily cap fps at 5 and quality at
  480 (not persisted; reported status values stay the user's settings, `throttled`
  shows it). Restore when the temperature falls below 40 °C.
- The foreground notification text shows the most important warning, e.g.
  "Running · Battery 12 %, charger unplugged" or "Running · Hot 49 °C, reduced quality".
- Remote presence (`/p/<token>/cam`, written every 60 s) gains
  `"battery"`, `"charging"`, `"warnings"` so the viewer's list can show them while away.

## 5. Camera app: "Test outside access"

Button in the Outside access section, usable whether the camera is running or not,
using the values currently typed in the fields. Runs off the main thread, shows a
dialog with one line per step (✓ / ⚠ / ✗ + plain-language advice) and a
"Copy report" button.

1. Password set? ✗ "Set a password — outside access needs one."
2. Database URL format (`https://` + host, Firebase domain `firebaseio.com` or
   `firebasedatabase.app`; other hosts ⚠ "This doesn't look like a Firebase
   Realtime Database address").
3. Write test: PUT `/p/<token>/diag` = `{"t":<now>}` (create a token first if none).
   - unknown host / no route → ✗ "Database address not found. Copy it again from
     Firebase → Realtime Database → Data (top of the page)."
   - HTTP 401/403 or body containing "Permission denied" → ✗ "Firebase refused
     access: the database rules are not published. Open Realtime Database → Rules,
     paste the rules from the guide and press Publish."
   - HTTP 404 → ✗ "No database at this address."
   - HTTP 423 → ✗ "This database is disabled in Firebase."
   - timeout / other IO → ✗ "No internet connection on this phone (or Firebase is
     blocked on this network)."
4. Read back (GET) equals what was written → ✓ "Firebase works"; then DELETE it.
5. Relay: if the TURN fields are empty → ⚠ "No relay set. Watching from outside
   will often fail on mobile data. Add the Cloudflare TURN key (guide, Part B)."
   Else call the Cloudflare endpoint (REMOTE.md §6):
   401/403 → ✗ "Cloudflare rejected the API token."; 404 → ✗ "Cloudflare TURN key
   ID not found."; success → ✓ "Relay ready (N servers)".
6. If the camera is running with outside access: ✓/✗ "Camera is announcing itself
   online" based on RemoteAccess status.

The step logic must be testable on a desktop JVM (pure Java + org.json-free where
possible; inject the HTTP calls).

## 6. Viewer app

1. **Warnings banner** under the top overlay, from `warnings` (+ battery %,
   temperature): "🔋 Camera phone battery low (12 %)", "🔌 Charger unplugged on the
   camera phone", "🌡 Camera phone is hot (45 °C)", "🌡 Very hot (49 °C) — quality
   reduced to protect the phone", "↻ Camera restarted itself a moment ago",
   "↻ Camera app recovered from a crash". Tap ✕ hides it until a new code appears.
   Missing fields (older cameras) → no banner.
2. **Away diagnostics**: specific messages instead of generic failures:
   - Firebase 401/403 → "The camera phone's outside access isn't set up correctly
     (database rules). Open the camera app → Test outside access."
   - camera offline → "Camera is offline — last seen <relative time, e.g. 25 min ago>"
     (from `cam.online`; "never" if missing).
   - connect timeout and the offer's `ice` had no TURN server → "Couldn't connect
     directly. Add the Cloudflare relay in the camera app (guide, Part B)."
   - connect timeout with TURN → "Couldn't connect even through the relay. Check
     the internet on both phones."
   - `busy` → "Too many people are watching (max 3)."
   - A **Details** button opens a session log (timestamped: presence result, request
     sent, offer received (ICE servers, relay yes/no), answer sent, ICE gathering /
     ICE connection / peer connection state changes, selected candidate types,
     errors) with **Copy**, so the user can send it for support. Keep the last 200 lines.
3. **Camera list status**: for cameras with remote pairing, read `cam` presence in
   the background when the list opens (and every 30 s while visible): "🌐 Away
   ready" / "Offline · last seen 2 h ago", plus "🔋 12 %" / "🌡" when warnings exist.
   Local discovery hits show "Home".
4. **Automatic switching**: in Home (local) mode, if the stream has failed
   continuously for 10 s and the camera has remote pairing → switch to Away mode
   (e.g. walking out of Wi-Fi range). In Away mode, probe the local address every
   30 s (2 s timeout); if reachable → switch to Home (saves mobile data). Show a
   short toast "Switched to Home Wi-Fi" / "Switched to internet".
