# PhoneCam CCTV

Turns an old Android phone (Android 5.0 or newer) into a Wi-Fi security camera.
The phone runs a small web server; you watch the live picture in any browser on
the same Wi-Fi. No account, no cloud, no extra app on the viewing device.

## Build the APK

**Option A – Android Studio (easiest)**

1. Install Android Studio and choose *Open*, then pick this folder.
2. Wait for the first sync to finish (it downloads the build tools).
3. Plug in the old phone with USB debugging on and press *Run*,
   or use *Build > Build APK(s)* and copy `app/build/outputs/apk/debug/app-debug.apk`
   to the phone.

**Option B – command line** (needs JDK 17+ and the Android SDK)

    ./gradlew assembleDebug

**Option C – no tools installed**

Upload this folder to a GitHub repository. The included workflow
(`.github/workflows/build-apk.yml`) builds the APK; download it from the
*Actions* tab under *Artifacts*.

## Use it

1. Connect the old phone to your Wi-Fi and open **PhoneCam CCTV**.
2. Pick the camera and quality, set a password, press **Start camera**
   and allow the camera permission.
3. The app shows an address such as `http://192.168.1.23:8080`.
   Open it in a browser on another phone or computer on the same Wi-Fi.
4. You can switch the old phone's screen off; the camera keeps running.

Viewer page buttons: Rotate, Light on/off (phone flashlight), Save photo, Full screen.

Other addresses, handy for NVR software or VLC:

| Address          | What it gives            |
|------------------|--------------------------|
| `/video`         | Live MJPEG stream        |
| `/snapshot.jpg`  | One still image          |
| `/torch?on=1`    | Flashlight on (`0` = off)|

## Tips for running all day

- Keep the phone on a charger.
- In *Settings > Battery*, set the app to *Unrestricted* / *Don't optimise*.
- In your router, reserve a fixed IP address for the phone so the address never changes.
- 480p is the smoothest choice on very old phones.

## Good to know

- Video only: there is no sound and nothing is recorded on the phone.
- The stream is plain HTTP, protected only by the optional password. Use it on
  a home Wi-Fi you trust; do not forward the port to the internet.
- After the phone restarts, open the app and press Start again.
