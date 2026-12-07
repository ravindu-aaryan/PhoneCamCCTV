# PhoneCam protocol (version 1)

The **camera** app (old phone, package `com.phonecam.cctv`) runs an HTTP server.
The **viewer** app (new phone, package `com.phonecam.viewer`) finds it, shows its
video and controls it. Browsers keep working against the same server.

All constants live in `protocol/src/main/java/com/phonecam/protocol/Protocol.java`.
Never hard-code these values elsewhere.

## 1. Transport and auth

- Plain HTTP/1.1 over TCP, default port `8080` (user can change it). One request per
  connection (`Connection: close`).
- Optional password. When set, every path needs HTTP Basic auth. The user name is
  ignored; only the password is checked. Wrong/missing → `401` with
  `WWW-Authenticate: Basic realm="PhoneCam CCTV"`.
- Text bodies are UTF-8.

## 2. Discovery (viewer finds cameras without typing an IP)

Two mechanisms; the viewer runs both at the same time and merges results by `ip:port`.

### 2a. Android NSD (mDNS/DNS-SD)
- Camera registers service type `Protocol.NSD_SERVICE_TYPE` (`_phonecam._tcp.`)
  with service name = the camera's display name (`Build.MODEL` by default), on the
  HTTP port, while the camera is running. Unregister when it stops.

### 2b. UDP broadcast (fallback; NSD is unreliable on many old phones)
- Camera listens on UDP port `Protocol.DISCOVERY_PORT` (`39888`) while running.
- Viewer sends the ASCII datagram `Protocol.DISCOVERY_REQUEST` (`PHONECAM_DISCOVER_V1`)
  to `255.255.255.255:39888` and to the Wi-Fi subnet broadcast address, 3 times,
  500 ms apart, then listens for replies for 3 s total.
- Camera answers to the sender's address/port with one ASCII line:

  `PHONECAM_V1 <httpPort> <auth 0|1> <name, URL-encoded UTF-8>`

  e.g. `PHONECAM_V1 8080 1 Redmi%20Note%204`. The viewer takes the IP from the
  datagram's source address. Build and parse it only with
  `Protocol.buildDiscoveryReply(...)` / `Protocol.parseDiscoveryReply(...)`.
- The viewer must hold a `WifiManager.MulticastLock` while discovering.

## 3. Endpoints

| Method/path | Purpose |
|---|---|
| `GET /` | Browser viewer page (unchanged) |
| `GET /video` | MJPEG stream, `multipart/x-mixed-replace; boundary=phonecamframe` (unchanged format: each part has `Content-Type: image/jpeg` and `Content-Length`) |
| `GET /snapshot.jpg` | One JPEG |
| `GET /torch?on=1\|0` | Legacy, used by the browser page; keep working |
| `GET /api/status` | Status JSON (below) |
| `GET /api/control?...` | Change settings, returns the new status JSON |
| `GET /audio` | Live sound, streaming WAV (section 5) |

### 3a. `/api/status` — `200`, `application/json; charset=utf-8`

```json
{
  "protocol": 1,
  "name": "Redmi Note 4",
  "paused": false,
  "camera": "back",
  "cameras": ["back", "front"],
  "quality": 720,
  "width": 1280, "height": 720,
  "fps": 15,
  "torch": false, "torchSupported": true,
  "zoom": 0, "maxZoom": 30, "zoomSupported": true,
  "viewers": 1,
  "battery": 84, "charging": true,
  "audio": true, "audioAvailable": true, "listeners": 0, "sampleRate": 16000,
  "error": null
}
```
- `camera` is `"back"` or `"front"`; `cameras` lists those the phone has.
- `quality` is one of `480`, `720`, `1080` (the requested target height);
  `width`/`height` are the real preview size (0 while the camera is opening).
- `fps` is the configured maximum frame rate (one of 5, 10, 15, 20, 30).
- `battery` 0–100, or -1 if unknown. `error` is a string when the camera
  cannot be opened, else `null`.
- `audio`: sound is switched on in the camera app. `audioAvailable`: the
  microphone permission is granted and the phone has a microphone (if false,
  `audio=1` cannot work until the permission is given on the camera phone).
  `listeners`: open `/audio` connections. `sampleRate`: the rate `/audio` uses
  (0 when unknown). Viewers must treat all four as optional (older cameras).

### 3b. `/api/control` — query parameters, any combination, applied in this order

| Param | Values | Effect |
|---|---|---|
| `camera` | `back`, `front` | Switch camera (reopens it; torch is turned off) |
| `quality` | `480`, `720`, `1080` | Change resolution (reopens camera) |
| `fps` | `5`, `10`, `15`, `20`, `30` | Max frames per second sent |
| `torch` | `1`, `0` | Flashlight |
| `zoom` | integer `0..maxZoom` (clamped) | Camera zoom |
| `pause` | `1`, `0` | When paused the camera stays open but no new frames are sent; the stream simply stalls on the last frame |
| `audio` | `1`, `0` | Switch sound on/off at the camera (saved in preferences). Turning it off closes every `/audio` connection |

- Success: `200` + status JSON *after* applying (camera reopen may still be in
  progress, then `width`/`height` may be 0 — the viewer re-polls).
- Unknown parameter or invalid value: `400`, JSON `{"error":"<message>"}`, nothing applied.
- Unsupported feature (torch/zoom/front camera missing): `200`, the value is just
  not changed; the viewer reads the returned status.
- Settings that change (`camera`, `quality`, `fps`, `audio`) are saved in the camera app's
  preferences so they survive restarts and match its own settings screen.

## 4. Viewer behaviour summary
- Poll `/api/status` every 2 s while the viewer screen is visible.
- The stream connection reconnects by itself with back-off 1 s, 2 s, 4 s, max 5 s.
- `401` on any request → ask for the password, store it with that camera.

## 5. Sound (`GET /audio`)

- Response: `200`, `Content-Type: audio/wav`, `Cache-Control: no-store`,
  `Connection: close`, no `Content-Length`. Body = `WavFormat.header(rate)`
  (44 bytes, sizes 0xFFFFFFFF) followed by raw PCM forever: 16-bit signed
  little-endian, mono, `rate` = `Protocol.AUDIO_SAMPLE_RATE` (16000) or, if the
  microphone refuses that, the first working rate of `Protocol.AUDIO_FALLBACK_RATES`.
- If sound is off (`audio` false) or not available: `503` with a short text body.
  Same auth rules as every other path.
- The camera records only while at least one `/audio` client is connected
  (saves battery, and Android's microphone indicator is only on while someone listens).
  Source: `MediaRecorder.AudioSource.MIC`; chunks of `AUDIO_CHUNK_MS` (40 ms).
- Each client gets the newest audio: a client that falls behind by more than
  0.5 s skips ahead (drops the old chunks) instead of building up delay.
- Viewers parse the header with `WavFormat.readHeader` and play with low latency
  (keep at most ~300 ms buffered; drop data if playback falls further behind).
  Browsers can play `/audio` with a plain `<audio>` element after a user tap.
- The camera phone must grant `RECORD_AUDIO`. On Android 14+ the foreground
  service runs with type `camera|microphone` when that permission is granted,
  and `camera` only otherwise.
