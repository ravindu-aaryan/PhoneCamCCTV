# PhoneCam outside access (remote protocol, version 1)

Goal: watch and control the home camera from anywhere with internet, like
commercial cloud cameras, without renting a server. Built from:

- **Firebase Realtime Database (free Spark plan)** — a "mailbox" both phones
  reach over HTTPS. Used only for presence and connection setup (signaling).
  Accessed with the plain **REST API** (no Firebase SDK, no google-services.json).
- **WebRTC** (`io.getstream:stream-webrtc-android:1.3.10`, `org.webrtc.*`) — video,
  sound and a control data channel, peer-to-peer and encrypted (DTLS-SRTP).
- **Cloudflare Realtime TURN (free tier)** — relay used automatically when a
  direct link is impossible (mobile carrier NAT). Optional: without it only
  direct connections work.

At home the existing local mode (docs/PROTOCOL.md, MJPEG over HTTP) is unchanged
and preferred. Remote mode is used only when the camera is not reachable locally.

Constants live in `protocol/.../Protocol.java` (section "Remote"). Pure-Java
helpers for this spec live in `protocol/` (W2). Never hard-code values elsewhere.

## 1. Settings and secrets (camera app only)

New "Outside access" section in the camera app settings, all stored in prefs:

| Pref key | Meaning |
|---|---|
| `remote_enabled` | boolean, default false |
| `remote_db` | Firebase Realtime Database URL, e.g. `https://myproj-default-rtdb.firebaseio.com` or `https://myproj-default-rtdb.asia-southeast1.firebasedatabase.app` (no trailing slash; validate `https://` + host) |
| `remote_token` | 32 lowercase hex chars (16 bytes from `SecureRandom`), created on first enable. "Reset pairing" makes a new one; all paired viewers stop working until re-paired |
| `turn_key_id` | Cloudflare TURN key ID (optional) |
| `turn_key_token` | Cloudflare TURN key API token (optional, secret: never leaves the camera phone) |

The **token is the capability**: whoever knows db URL + token can reach the
signaling mailbox. The camera password (if set) is additionally required on the
data channel (section 5), so a leaked token alone still cannot watch.

## 2. Pairing (viewer learns db URL + token)

Two ways, both yield a `RemoteConfig {db, token, name}`:

1. **Automatic at home**: `GET /api/remote` on the local HTTP server (same Basic
   auth as other paths). `200` JSON `{"enabled":true,"db":"...","token":"...","name":"..."}`
   or `{"enabled":false}`. The viewer calls it after every successful local
   connection and stores the result with the camera (`CameraInfo`).
2. **Pairing code** (for adding a camera while away): camera app button
   "Share pairing code" (Android share sheet, plain text). Format built/parsed
   only by `RemotePairing.encode/decode` in protocol: `PHONECAM1-` +
   base64url(no padding) of `db + "\n" + token + "\n" + name` (UTF-8).
   The viewer's "Add by address" dialog also accepts a pairing code.

## 3. Firebase layout and rules

All data lives under `/p/<token>`. Database URL for a path: `<db>/p/<token>/<sub>.json`.

```
/p/<token>/cam          {"online": <ms since epoch, camera clock>, "name": "...", "v": 1}
/p/<token>/req/<sid>    {"t": {".sv":"timestamp"}, "v": 1}            written by viewer
/p/<token>/req/<sid>/answer   "<SDP string>"                          written by viewer
/p/<token>/res/<sid>    {"offer":"<SDP>", "ice":[...iceServers...]}   written by camera
                     or {"error":"<message>"}                         written by camera
```

- `<sid>`: 16 lowercase hex chars from `SecureRandom`, new for every viewing session.
- Camera writes `cam` on start and every 60 s while remote access is on. Viewer
  treats the camera as online if `now - online < 180 s` (allow clock skew: if
  `online` is in the future, treat as online).
- Rules the user pastes in the Firebase console (guide, W5):

```json
{
  "rules": {
    ".read": false,
    ".write": false,
    "p": {
      "$token": {
        ".read": "$token.length === 32",
        ".write": "$token.length === 32"
      }
    }
  }
}
```
Reads above `/p/<token>` are denied, so tokens cannot be listed.

### REST usage (W2 implements, `FirebaseRest`)
- `PUT <url>.json` with a JSON body (write/replace), `PATCH` (merge), `DELETE`,
  `GET` (read once). HTTPS, connect timeout 10 s, read timeout 15 s.
- Streaming: `GET <url>.json` with `Accept: text/event-stream`. Server-Sent
  Events: `event: put|patch` + `data: {"path":"/...","data":...}`,
  `event: keep-alive` (data null), `event: cancel`, `event: auth_revoked`.
  The first `put` has `path:"/"` and the whole current subtree. Reconnect on
  EOF/error with back-off 1, 2, 4, 8, 15 s (max 15); a new stream starts again
  with a full `put` at `/`. Some servers answer `307` to another host
  (`Location`), follow it.
- `FirebaseRest` is string-based (raw JSON in/out) so `protocol/` stays
  dependency-free; apps parse with `org.json`.

## 4. Session setup (camera offers, non-trickle ICE)

1. **Viewer** checks `cam.online` (GET `/p/<t>/cam`). Offline → show
   "Camera is offline" and retry every 10 s.
2. **Viewer** creates `sid`, opens an SSE stream on `/p/<t>/res/<sid>`, then
   PUTs `/p/<t>/req/<sid>` = `{"t":{".sv":"timestamp"},"v":1}`.
3. **Camera** keeps an SSE stream on `/p/<t>/req` while remote access is on.
   - The first full `put` at `/` lists **stale** requests: DELETE them, ignore.
   - A later `put` at `/<sid>` whose data has no `answer` = new request.
     Max 3 remote sessions at once; beyond that write `res/<sid>` = `{"error":"busy"}`.
   - Camera fetches TURN credentials if configured (section 6) — cache them,
     refresh when less than 6 h of their TTL remains.
   - Camera creates a PeerConnection (iceServers = STUN `stun:stun.cloudflare.com:3478`
     plus TURN if any), adds the video track, the audio track (if sound is on and
     permitted), creates the data channel `"ctl"` (ordered, reliable), creates the
     offer, sets it, **waits for ICE gathering COMPLETE (max 6 s)**, then PUTs
     `res/<sid>` = `{"offer": localDescription.description, "ice": <iceServers JSON array, see 6>}`.
4. **Viewer** receives `res/<sid>`: if `error` → show it. Else builds its
   PeerConnection with the same `ice` servers, sets remote offer, creates
   answer, waits for ICE gathering complete (max 6 s), PUTs
   `req/<sid>/answer` = the SDP string.
5. **Camera** gets the `put` at `/<sid>/answer` → setRemoteDescription.
6. When the camera sees the PeerConnection `CONNECTED`, or after 60 s without
   it, it DELETEs `req/<sid>` and `res/<sid>`. The viewer closes its SSE stream
   once connected. Viewer gives up after 30 s without `CONNECTED` → "Couldn't
   connect" + retry button; it also DELETEs its `req/<sid>`.
7. Session end: PeerConnection `DISCONNECTED` for > 10 s, `FAILED` or `CLOSED`,
   or data channel closed → both sides dispose it. Viewer reconnects with a new
   `sid` (back-off 2, 4, 8, 15 s) while the screen is visible.

SDP and ICE are plain WebRTC; no custom munging. Video codec: whatever
`DefaultVideoEncoderFactory`/`DefaultVideoDecoderFactory` negotiate (H.264 HW
or VP8). Encryption is WebRTC's own (DTLS-SRTP); TURN cannot read media.

## 5. Data channel `"ctl"`

Text messages are JSON objects with an `op`. Binary messages are snapshot chunks.

| Direction | Message | Meaning |
|---|---|---|
| V→C | `{"op":"auth","password":"..."}` | Must be the FIRST message. If the camera has a password and it doesn't match → camera sends `{"op":"auth","ok":false}` and closes the session after 1 s. Otherwise `{"op":"auth","ok":true}`. Before a successful auth the camera ignores every other op and sends **no media** (tracks are added but `setEnabled(false)` until auth ok). |
| V→C | `{"op":"status"}` | Camera replies `{"op":"status","status":{...}}` — exactly the `/api/status` JSON |
| V→C | `{"op":"control","params":{"quality":"480",...}}` | Same validation/apply as `/api/control` (values as strings). Reply: `status` message, or `{"op":"error","error":"..."}` |
| V→C | `{"op":"snapshot","id":N}` | Camera replies `{"op":"snap-begin","id":N,"size":BYTES,"rotation":R}`, then binary chunks of ≤ 16 KiB (`DataChannel.Buffer(binary=true)`), then `{"op":"snap-end","id":N}`; or `{"op":"error","error":"..."}` |
| V→C | `{"op":"bitrate","kbps":K}` | Camera sets this session's video `RtpSender` encoding `maxBitrateBps = K*1000` (clamp 100..4000) |
| C→V | `{"op":"status",...}` | Also pushed by the camera every 3 s while the session is open |

Data saver (viewer): ON (default) → `bitrate 400`; OFF → `bitrate 1500`. Sent
right after auth and whenever toggled. (~180 MB/hour at 400 kbps.)

## 6. TURN credentials (camera side)

If `turn_key_id` and `turn_key_token` are set: POST
`https://rtc.live.cloudflare.com/v1/turn/keys/<turn_key_id>/credentials/generate-ice-servers`,
headers `Authorization: Bearer <turn_key_token>`, `Content-Type: application/json`,
body `{"ttl": 86400}`. Response `{"iceServers":[{urls:[...]} , {urls:[...], username, credential}]}`.
- Drop any URL containing `:53` (port 53 is often blocked and slows gathering).
- The (filtered) `iceServers` array is exactly what goes into `res/<sid>.ice`.
  Map each entry to `PeerConnection.IceServer.builder(urls).setUsername(..).setPassword(credential)`.
- If the call fails, use STUN only (`[{"urls":["stun:stun.cloudflare.com:3478"]}]`)
  and log; the status line in the camera app shows "Relay: not available".

## 7. Camera media pipeline

- The camera keeps its single `android.hardware.Camera` (no second camera open).
  While ≥ 1 remote session is authed, every preview frame (subject to the fps
  setting) is **copied** and fed to an `org.webrtc.VideoSource` via
  `getCapturerObserver().onFrameCaptured(new VideoFrame(new NV21Buffer(copy, w, h, null), rotation, timestampNs))`
  with `capturerStarted(true)` once. `rotation` = the status `rotation` (section 8).
  The local MJPEG path is unaffected. Pause stops feeding both.
- One `PeerConnectionFactory` (created lazily on first session, disposed when
  remote access is turned off or the service stops), one shared VideoSource and
  VideoTrack, one AudioSource/AudioTrack (`JavaAudioDeviceModule`), added to
  every session. Sound off (`audio=0`) disables the audio track.
- Known limitation: on many phones only one app part can record the mic at a
  time; if local `/audio` and a remote viewer listen simultaneously, one of them
  may be silent. Acceptable.

## 8. Orientation (portrait 9:16)

- Camera pref `orientation`: `auto` (default), `0`, `90`, `180`, `270`.
- `auto`: an `OrientationEventListener` (works from the service) gives the phone's
  physical rotation, rounded to 0/90/180/270 (ignore `ORIENTATION_UNKNOWN`, keep
  last). Frame rotation = back camera `(sensorOrientation + deviceRotation) % 360`,
  front camera `(sensorOrientation - deviceRotation + 360) % 360` (same formula
  as `Camera.Parameters.setRotation` docs). Fixed values are used as-is.
- Status gains `"rotation": 0|90|180|270` = clockwise degrees to rotate a frame
  for upright display. Control param `orientation` = `auto|0|90|180|270`
  (persisted). Status also gains `"orientation":"auto"|...`.
- Local MJPEG viewers (app and browser page) rotate the picture by `rotation`
  automatically; the user's manual Rotate adds on top. Snapshots are saved
  upright (viewer rotates the decoded bitmap before saving, quality 92).
- WebRTC frames carry `rotation` in `VideoFrame`, so remote video is upright
  automatically.
- Viewer "Fit / Fill" toggle (remembered): Fill = scale to cover the screen
  (crop edges), Fit = whole picture with black bars. Default Fill in portrait,
  Fit in landscape. An upright camera phone gives 9:16 video that fills a
  portrait screen.

## 9. Viewer connection choice

On opening a camera: try local first (`/api/status` on the saved LAN address,
2 s timeout, or a discovery hit). Success → local mode ("Home" badge), and
refresh the stored `RemoteConfig` from `/api/remote`. Failure → if the camera
has a `RemoteConfig`, remote mode ("Away · Direct" or "Away · Relay", from
WebRTC stats: selected candidate pair, `candidateType == "relay"` on either
side → Relay). No `RemoteConfig` → "Can't reach the camera. Connect once at
home, or add a pairing code."
