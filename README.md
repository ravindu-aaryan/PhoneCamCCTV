# PhoneCam

Turns an old Android phone into a security camera. A second phone (or any
computer) on the same Wi-Fi shows the live picture, with no account and no
monthly fee. You can also watch from outside home; see below.

You need two apps:

- **PhoneCam Camera** goes on the **old phone** (the one that watches).
- **PhoneCam Viewer** goes on the **new phone** (the one you watch with).

Android 5.0 or newer is needed.

## Features

- **Watch at home** over Wi-Fi, with no account needed.
- **Watch from outside home** over the internet. Setup is optional and free.
- **Upright picture:** stand the old phone upright and the viewer shows tall
  9:16 video that fills a portrait screen (Picture orientation on Auto).
- **Fit / Fill button:** switch between the whole picture and filling the screen.
- **Upright snapshots:** saved photos are the right way up, in Pictures/PhoneCam.
- **Runs unattended:** the camera starts by itself after the phone restarts,
  recovers from crashes, restarts a frozen camera and reconnects after Wi-Fi drops.
- **Warnings:** the viewer tells you when the camera phone's battery is low, the
  charger is unplugged or the phone is hot (it lowers quality to protect itself).
- **Home ↔ Away switching:** the viewer moves to the internet when you leave home
  and back to Wi-Fi when you return.
- **Test outside access:** one button in the camera app checks the whole setup and
  says in plain words what to fix.

## Watch from outside home

Set this up once, using a free Google (Firebase) account and a free Cloudflare
account. Then the viewer can watch the camera from anywhere with internet. The
full steps are in [docs/OUTSIDE-ACCESS.md](docs/OUTSIDE-ACCESS.md).

## Get the apps

The apps are built automatically by GitHub, so you do not need to install any
developer tools.

1. Go to the project's GitHub page and sign in to GitHub.
2. Click the **Actions** tab.
3. Click the latest green (successful) **Build APKs** run.
4. Under **Artifacts**, download **PhoneCam-APKs**. This is a zip file.
5. Unzip it. You now have `PhoneCam-Camera.apk` and `PhoneCam-Viewer.apk`.
6. Copy each file to its phone.
7. On each phone, tap the file to install it. If asked, allow installing
   from unknown apps.

Downloads from GitHub expire after 90 days. To get fresh ones, go to
**Actions > Build APKs > Run workflow**, then download again.

## Set up the old phone (camera)

1. Connect the old phone to your Wi-Fi.
2. Open **PhoneCam Camera**. If you had the older **PhoneCam CCTV** app, this
   one installs over it and replaces it.
3. Choose your settings:
   - **Camera name**
   - **Back or front camera**
   - **Quality**: 480, 720 or 1080
   - **Frames per second**: 5 to 30
   - **Password** (optional, but recommended)
   - **Port** (the default is 8080; you can leave it)
4. Press **Start camera** and allow the camera permission.
5. The app shows its address, for example `http://192.168.1.23:8080`.
   Write it down. You may need it in step 4 below.
6. You can turn the screen off. The camera keeps running.

## Watch on the new phone (viewer)

1. Connect the new phone to the **same Wi-Fi** as the old phone.
2. Open **PhoneCam Viewer**. It searches for cameras on your Wi-Fi.
3. If you see no camera, press **Scan again**.
4. If the camera still does not appear, press **Add by address**. Type the
   address the camera app shows, including the `:8080` part.
5. Tap the camera to watch it.
6. If the camera has a password, the app asks for it. The app remembers it.

To remove a saved camera, or to change its password, press and hold the
camera in the list.

### Viewer controls

Tap the video to hide or show the controls. The controls are:

- Switch between front and back camera
- Light (flash) on or off
- Quality
- Frames per second
- Pause and resume
- Rotate the picture
- Zoom slider (only if the phone supports zoom)
- **Sound**: listen live, or mute. If sound is off at the camera, tap it to switch
  the camera's microphone on. Use the phone's volume keys to change the volume.
- **Snapshot**: saves a photo to the gallery in **Pictures/PhoneCam**

The screen also shows whether the video is live or still connecting, the
frame rate, the camera phone's battery level and whether it is charging, and
how many viewers are connected.

## Watch from a computer or browser

Any phone, tablet or computer on the same Wi-Fi can still watch in a web
browser. Open the camera's address (for example `http://192.168.1.23:8080`)
and enter the password if you set one. Tap **Sound on** to listen.

## Troubleshooting

If the viewer finds nothing, or the browser says the site can't be reached:

1. For home viewing, check that both phones are on the **same Wi-Fi name**.
   Mobile data does not count here, and neither does a guest Wi-Fi network. A different router or
   Wi-Fi extender with a different network name will also not work.
2. While testing, turn off **mobile data** and any **VPN** on both phones.
3. Check that the camera app says **Camera is on**.
4. In your router settings, make sure **AP isolation**, **client isolation**
   or **wireless isolation** is **off**. These settings stop devices from
   seeing each other.
5. In the viewer, try **Add by address** and type the exact address the
   camera app shows, including `:8080`.

## Tips for running all day

- Keep the old phone plugged into a charger.
- Go to **Settings > Battery** and set **PhoneCam Camera** to
  **Unrestricted** or **Don't optimise**. This stops Android from shutting
  the camera off.
- In your router, reserve a fixed IP address for the old phone, so its
  address never changes.
- On very old phones, **480p** and **10 fps** are the smoothest choice.

## Good to know

- **Sound** needs the microphone permission on the old phone. The camera app asks
  for it when you press Start; if you said no, allow it in Android's app settings.
  The microphone only runs while someone is listening.
- **Nothing is recorded.** You watch and listen live; only snapshots are saved.
- **Keep home viewing on your home Wi-Fi.** The home connection is not
  encrypted, so set a password. Outside access is encrypted from phone to
  phone, but the pairing code must stay private. Do not open the port to the
  internet.
- **After a restart** the camera starts by itself ("Start automatically" is on
  by default). On Android 14 and newer, Android may block this; you'll get a
  notification instead, tap it to start the camera. On Xiaomi, Oppo, Vivo, Huawei
  and Samsung phones, also allow **Autostart** for PhoneCam Camera in the phone's
  settings.

## For developers

- The code has three parts: `camera/` (the camera app), `viewer/` (the viewer
  app) and `protocol/` (the shared rules both apps use).
- The protocol is described in `docs/PROTOCOL.md`.
- To build and test, you need JDK 17 and the Android SDK. Then run:

  ```
  ./gradlew :protocol:selfTest assembleDebug
  ```

- Besides the browser page, the camera serves these addresses (useful for
  NVR software or VLC):

  | Address           | What it gives          |
  |-------------------|------------------------|
  | `/video`          | Live MJPEG stream      |
  | `/snapshot.jpg`   | One still image        |
  | `/api/status`     | Status as JSON         |
  | `/api/control`    | Change settings        |
