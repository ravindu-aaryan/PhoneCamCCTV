# Watch from outside home

With this setup you can watch your old phone camera from anywhere that has
internet, using PhoneCam Viewer on your new phone. It works in a similar way to
cloud cameras from Mi or Tapo.

## How it works

Both phones connect out to a free "mailbox" run by Google (Firebase) so they
can find each other. The video then goes straight from phone to phone when
possible. If that direct link fails, which often happens on mobile data, it
goes through a free relay run by Cloudflare. The video is encrypted from phone
to phone, so the relay cannot see it. At home, the viewer still connects over
Wi-Fi directly, as before.

## What you need

- A **Google account**. The free "Spark" plan of Firebase is used. No payment
  card is needed.
- A **Cloudflare account** (free) for the relay. The relay is optional, but
  strongly recommended, because direct connections often fail on mobile data.
- A computer or a phone browser for Parts A and B.
- Internet on both phones.
- Both apps installed (see the Get the apps section in README.md).

You only do Parts A to C once.

## Part A: Create the Firebase database

1. Go to **console.firebase.google.com** and sign in with your Google account.
2. Click **Create a project**. Give it any name. You can turn Analytics off.
3. In the left menu, under **Build**, click **Realtime Database**, then click
   **Create database**.
4. Pick a location. **asia-southeast1 (Singapore)** is the closest to India.
5. Choose **locked mode**, then finish the setup.
6. Open the **Rules** tab. Delete everything in the box and paste the text
   below exactly. Then click **Publish**.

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

7. Open the **Data** tab. The database address is shown at the top. It looks
   like one of these:
   - `https://NAME-default-rtdb.asia-southeast1.firebasedatabase.app`
   - `https://NAME-default-rtdb.firebaseio.com`

   Copy the whole address. Keep it for Part C.

## Part B: Create the Cloudflare relay key

1. Go to **dash.cloudflare.com** and sign up for a free account.
2. In the left menu, look for **Realtime**. In some accounts it is under
   **Media** or **Calls**. If the names are different, look for **TURN**.
3. Click **TURN Server**, then **Create**. Give it any name.
4. Copy the **Turn Token ID**. Keep it for Part C.
5. Copy the **API Token**. It is shown only once, so save it somewhere safe
   now. Keep it private.

## Part C: Turn on outside access in the camera app

1. Stop the camera if it is running. Make sure a **password** is set: outside
   access will not start without one.
2. Scroll to the **Outside access** section.
3. Turn on **Watch from outside home**.
4. Paste the Firebase database address from Part A, step 7.
5. Paste the **Turn Token ID** into the **TURN key ID** box. Paste the
   **API Token** into the **TURN key API token** box.
6. Press **Start camera**.
7. Check the status lines. They should say:
   - **Outside access: online**
   - **Relay: ready**

   If the relay says **not available**, check the two TURN details and start
   the camera again.

## Part D: Pair the viewer (new phone)

**Option 1 (easiest): pair at home.**

1. Put both phones on the same Wi-Fi.
2. Open the camera once in PhoneCam Viewer.
3. It pairs automatically. A small globe icon appears next to the camera name.

**Option 2: pair from anywhere.**

1. In PhoneCam Camera, tap **Share pairing code**.
2. Send it to yourself, for example on WhatsApp.
3. On the new phone, open PhoneCam Viewer and tap **Add by address**.
4. Paste the whole message or code.

## Part E: Watch from outside

1. On the new phone, use mobile data or another Wi-Fi network.
2. Open PhoneCam Viewer and tap the camera.
3. Look at the top of the screen:
   - **Home**: you are on the same Wi-Fi as the camera.
   - **Away · Direct**: you are outside, and the phones connect directly.
   - **Away · Relay**: you are outside, and the video goes through the relay.
4. Tap the video to show or hide the controls.
5. For sound, the camera's microphone must be on. If sound is off at the
   camera, tap **Sound** to switch it on. Use the phone's volume keys to change
   the volume.
6. Tap **Snapshot** to save a photo to **Pictures/PhoneCam** in your gallery.
7. The **Saver** button is on by default. It keeps video to about 400 kbps,
   roughly 180 MB per hour. Tap it to switch to **HD**, which uses about
   1.5 Mbps, roughly 700 MB per hour.

## Upright picture and Fit/Fill

- Stand the old phone upright and leave **Picture orientation** on **Auto**.
  The viewer then shows tall 9:16 video that fills a portrait screen.
- Tap **Fit/Fill** to switch views. **Fill** covers the whole screen and may
  crop the edges. **Fit** shows the whole picture with black bars.
- Snapshots are saved the right way up too.

## Keeping it safe

- The **camera password** is required for outside access. It is needed even
  when someone has your pairing code.
- Do not share the **pairing code** or the **Cloudflare API token**. The
  pairing code contains the key that reaches your camera.
- To cut off every paired viewer, tap **Reset pairing** in the camera app. Then
  pair your phones again using Part D.
- Both phones connect outwards, so you do not need to change your router. Do
  not open any port to the internet.

## If something does not work

**First, run the self-test:** in PhoneCam Camera, open Outside access and tap
**Test outside access**. Each line says what works (✓), what's risky (⚠) and what
to fix (✗). In the viewer, when Away mode fails, tap **Details** → **Copy** to get
a log you can send for help.


- **"Camera offline"**: the old phone has no internet, the camera app is
  stopped, or the Firebase address is wrong. Check each one.
- **"Couldn't connect" when you are outside**: check the TURN details in
  Part C, and make sure the camera shows **Relay: ready**.
- **Works at home but not outside**: open the camera once at home to pair it
  (Part D, Option 1).
- **Camera stops after a while**: Android battery optimisation can stop the
  camera app. Go to **Settings > Battery** and set **PhoneCam Camera** to
  **Unrestricted** or **Don't optimise**. Keep the old phone charging.

## Limits and data use

- Both phones need internet.
- The relay uses Cloudflare's free allowance, which is the first 1,000 GB each
  month. Direct connections do not use the relay.
- Video uses mobile data as shown in the Saver numbers above.
- Firebase is used only for tiny setup messages, so its free plan is generous
  for one family.
- Nothing is recorded. You watch and listen live. Only snapshots are saved.
