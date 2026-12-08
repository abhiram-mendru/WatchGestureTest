# Watch Gesture Test

Two small apps for testing wrist gestures:

- **wear** (Galaxy Watch6): detects gestures only while the app is open, buzzes, and sends the gesture name to the phone.
- **mobile** (Galaxy S23): receives each gesture and shows it in a log. It doesn't do anything else.

Both apps use the application ID `com.abroom.gesturetest`. The Wearable Data Layer only delivers messages between apps with the same ID **and** the same signing key. Debug builds from the same Android Studio install meet both conditions automatically.

## Gestures

The names assume the watch is on your **left wrist** with the buttons toward your hand. The phone log also shows the raw axis and sign, so you can rename gestures if your setup differs.

### Motion (gyroscope)

| Gesture | Movement | Gyro axis |
|---|---|---|
| `TWIST_PALM_UP` / `TWIST_PALM_DOWN` | Rotate your forearm, like turning a doorknob | X |
| `FLICK_UP` / `FLICK_DOWN` | Quickly raise or lower your hand, pivoting at the elbow | Y |
| `SWIPE_LEFT` / `SWIPE_RIGHT` | Quickly sweep your forearm sideways | Z |
| `DOUBLE_<gesture>` | The same gesture twice in a row without pausing (e.g. `DOUBLE_TWIST_PALM_UP`) | any |
| `CIRCLE_CW` / `CIRCLE_CCW` | Trace one circle in the air with your hand, pivoting at the elbow (like stirring a big pot). About ¾ of a circle or more | Y + Z |
| `SHAKE` | Rapid back-and-forth for **about half a second or more**. **Closes the app** | any |
| `UNCLEAR` | Two axes moved about equally (a diagonal movement) | — |

Each movement is split into "strokes" (bursts of fast rotation in one direction). A gesture ends once the watch has been still for about 0.2 s. Two out-strokes make a double; 5+ quick back-and-forth strokes make a shake. A short, quick shake (about 4 strokes) reads as a double instead, so shake a little longer to exit. Thresholds are at the top of `wear/.../GestureDetector.kt`. The phone log shows each event's `peak`, `ratio` and `strokes` to help with tuning.

Which circle direction is "CW" depends on how you look at it. If the names feel backwards, swap them in `GestureDetector.kt` (search for `CIRCLE_CCW`).

### Punch / pull (linear accelerometer)

> **Currently disabled.** Set `PUNCH_ENABLED = true` in `wear/.../MainActivity.kt` to turn it back on.

| Gesture | Movement |
|---|---|
| `PUNCH` | Thrust your arm straight forward (toward your hand), with a sharp stop |
| `PULL` | Yank your arm straight back toward you |

These need a quick, mostly straight movement along the forearm with little rotation, so they don't trigger on flicks, swipes or shakes. Twist/flick/swipe detections within 0.6 s after a punch or pull are ignored. Tuning is in `wear/.../PunchDetector.kt` (`TRIGGER`, `DOMINANCE`, `MAX_ROTATION_RAD_S`). The phone log shows the peak in m/s².

### Poses (gravity sensor)

| Pose | Hold for ~0.7 s, fairly still |
|---|---|
| `POSE_PALM_UP` | Turn your palm up (watch face down) |
| `POSE_ARM_RAISED` | Point your hand straight up (forearm vertical) |

Each pose fires once and re-arms when you leave it. Turning your palm up quickly can also log a `TWIST_PALM_UP` first; that's expected.

### Battery

- **Screen:** the app no longer forces the screen on. After the normal screen timeout the watch switches to a dim, mostly-black **ambient** screen and keeps detecting gestures (a partial wake lock keeps the CPU running). Tap the screen or raise your wrist to wake it. This needs **Always On Display** turned on in the watch settings; without it the screen turns off and detection pauses until you wake the watch.
- **Auto-exit:** the app closes itself after **1 minute** with no gestures, poses, mode changes, bezel turns or button taps (`APP_IDLE_EXIT_MS`). It never closes while roller/lift mode is on or the recorder is open. You feel one soft medium pulse when it closes.
- **Level sender:** the 10×/s loop that streams levels to the phone only runs while roller or lift mode is on (or a level change still needs sending).

### Vibration patterns

Single flicks, swipes and twists are ignored in every mode (for now); only doubles register.

| Event | Vibration |
|---|---|
| Double flick, double swipe | two shorter pulses (25 ms each, strength 200) |
| Roller / lift mode on | medium pulse (100 ms, 200) + extra-short pulse (15 ms, 150) |
| Roller / lift mode auto end (held still 1.5 s) | one medium pulse (100 ms, 150); the selected bulb(s) also dip to 70% of their brightness for a moment (`MODE_AUTO_END`) |
| Roller / lift mode ended by leaving the pose | one long pulse (140 ms, 200) |

Durations are constants at the top of the watch `MainActivity.kt` (`SHORT_MS`, `SHORTER_MS`, `MEDIUM_MS`, `EXTRA_SHORT_MS`, `SOFT_AMPLITUDE`).

### Roller (0–100 level)

- **Roller mode is on while your arm is raised:** point your hand straight up and hold for ~0.7 s (`POSE_ARM_RAISED`). Roller mode turns on (a medium pulse, then an extra-short softer one). Lower your arm past ~45° from vertical and it turns off (one long pulse). It also turns off if you hold your wrist still (no roll or bezel) for 1.5 s; lower and raise your arm to start it again. The **Roller** chip toggles it manually too. The phone gets `ROLLER_ON` / `ROLLER_OFF`. (`DOUBLE_FLICK` is now just a normal gesture.)
- **While roller mode is on:** roll your wrist like turning a knob (with the arm up, that's turning your hand around the forearm). About 90° of roll covers 0→100, starting from the current level. Rolling past 0 or 100 is forgotten, so rolling back responds right away (the same goes for warmth in white mode). The roll is measured with the gyroscope, so it works with the arm vertical. Flicks, twists, swipes and palm-up are ignored in this mode.
- **Touch bezel:** adjusts the level any time (2% per step, one step per 20 rotary pixels). On Galaxy Watch6 (non-Classic), the touch bezel has to be on in watch **Settings → Display → Touch bezel**.
- While rolling, a gentle tick plays every 5° of roll (`ROLL_TICK_DEG` in `Roller.kt`), but only when the roll will actually change something: no ticks when rolling further past a limit (warmest/coolest white on a selected bulb, which the phone reports to the watch, or 0/100% with no bulb selected). Color mode always ticks since hue wraps around. Bezel steps still buzz every `TICK_EVERY_PERCENT` (currently 2%). Roller on is two strong pulses, off is one long pulse. The level is sent on `/levels` at most 10× per second, and the phone shows it as a bar.
- If the roll or the bezel goes the "wrong" way, flip `ROLL_DIRECTION` / `BEZEL_DIRECTION` in `wear/.../Roller.kt`. If the bezel feels too fast or slow, change `BEZEL_PX_PER_STEP`.

### Lift (palm-up) level — a second, separate 0–100 level

- **Start:** turn your palm up (watch face down) with your forearm roughly level and hold still for ~0.7 s (`POSE_PALM_UP`). Lift mode turns on (a medium pulse, then an extra-short softer one). The phone gets `LIFT_ON`.
- **Adjust:** raise or lower your hand. About 30 cm of hand height change covers 0→100, starting from the current level. Moving past 0 or 100 is forgotten, so if you keep lifting at 100% and then lower your hand a little, the level drops right away. The watch buzzes at the same steps as the roller (`TICK_EVERY_PERCENT`).
- **End:** turn your palm away from facing up (more than ~50°, for 0.3 s). That's one long pulse, and the phone gets `LIFT_OFF`. Holding still for 1.5 s also ends it (one softer medium pulse).
- Holding your hand still for 1.5 s (under ~0.6 cm of movement) ends lift mode; turn your palm away and back up to start it again. Tuning: `IDLE_END_MS`, `IDLE_ROLL_DEG`, `IDLE_HEIGHT_CM` in the watch `MainActivity.kt`.
- While lift mode is on, flicks, twists, swipes and other poses are ignored. Turning on roller mode ends lift mode.
- **How height is measured (gyroscope + accelerometer fused):**
  1. *Tilt:* a complementary filter. The gyroscope turns a running "gravity direction" estimate (fast, smooth), and the accelerometer slowly corrects it whenever it reads ~1 g (so it never drifts).
  2. *Elbow pivot:* wrist height = forearm length (30 cm, `FOREARM_LENGTH_M`) × sin(forearm angle).
  3. *Extra up/down movement* (e.g. lifting from the shoulder without tilting the forearm): accelerometer minus gravity, along "up", integrated during each movement. Speed resets to zero whenever the hand holds still, so drift can't build up. Only the part not already explained by the elbow pivot is added.
  In simulation at 50 Hz this tracked elbow lifts to <0.5 cm, straight lifts to ~1.5 cm (on 15 cm), and stayed flat while holding still. Straight-line movement gets noisier if the accelerometer is noisier than expected. If it wanders, set `USE_TRANSLATION = false` to use the forearm angle only.
- Sent on `/levels` with `channel: "lift"`; the phone shows it as a second bar. Tuning is in `wear/.../LiftDimmer.kt` (`FULL_RANGE_CM`, `DIRECTION`, `FOREARM_LENGTH_M`, `USE_TRANSLATION`, `EXIT_ROLL_DEG`).

## LIFX bulb selection (circles)

The phone controls LIFX bulbs through the LIFX cloud API.

- **Setup:** put your token from cloud.lifx.com → Settings → Personal access tokens in `local.properties` as `lifx.token=...`. That file is git-ignored. Then sync Gradle and run **mobile**. Changing the token needs a rebuild.
- **Circle CW** selects the **next** bulb, **circle CCW** the **previous** one (online bulbs only, sorted by group then name, wrapping around).
- The selected bulb turns **green at its own brightness**, and turns on if it was off. Moving away puts it back exactly as it was (power, color/white, brightness).
- **Release** (the selected bulb goes back to normal): shake to close the watch app, **30 s** with no circles, or the **Release** button on the phone.
- The watch shows the selected bulb (e.g. "💡 Desk lamp (2/4)"). The phone has **◀ Prev / Next ▶ / Release / Refresh** buttons for testing without gestures.
- Each step uses 3 LIFX requests (restore, read, set green); the limit is 120 per minute. Saved bulb states are stored on the phone, so a bulb can't get stuck green if Android closes the app; anything left over is restored on the next action or app start.

### Selecting all bulbs

**Double twist palm-down** (`DOUBLE_TWIST_PALM_DOWN`) selects every online bulb at once. They all turn green at their own brightness, and the watch shows "All lights (N)". From there, the modes, roll and lift below set **every** bulb to the same color, warmth or brightness. Warmth is limited to the range every bulb supports. Color mode needs all bulbs to support color. Circling goes back to selecting single bulbs, and release or auto-release works the same as for one bulb.

### Adjusting the selected bulb

While a bulb is selected (green):

| Gesture | Effect |
|---|---|
| **Double flick up** | **Color mode** |
| **Double flick down** | **White mode** |
| **Arm raised + wrist roll** | Color mode: **hue**, endless. 150° of roll = once around the color wheel, and it keeps wrapping. White mode: **warmth**, about 150° from warmest to coolest, stopping at the bulb's limits. |
| **Palm-up lift** | **Brightness** in either mode (about 30 cm = 0→100%) |

- Before you double-flick, roll and lift work in whatever mode the bulb was already in (color if it had color, otherwise white).
- The first change ends the green highlight. From then on the bulb **keeps its new look** when you circle to another bulb or it auto-releases. Bulbs you only passed over (still green) are restored.
- Gestures keep the 30 s auto-release from firing while you're adjusting.
- Live changes go over **local Wi-Fi** (LIFX LAN protocol, UDP 56700, up to ~20 updates/s). The phone must be on the same Wi-Fi as the bulbs. If a bulb can't be reached locally (e.g. a network that blocks device-to-device traffic), the app falls back to the cloud API at ~1.6 updates/s. The phone card shows `via LAN` or `via cloud`. **Refresh** reports how many bulbs answered on local Wi-Fi.
- Tuning is at the top of `mobile/.../BulbSelector.kt`: `HUE_ROLL_DEG_PER_TURN`, `KELVIN_ROLL_FULL_RANGE_DEG`, `LIFT_FULL_RANGE_CM`, `HUE_DIRECTION`, `KELVIN_DIRECTION`.

## Recording mode (training data)

Tap **Rec** on the watch's main screen. Gesture detection pauses while the recorder is open.

1. Tap the **label chip** to choose what you're recording: `pinch`, `double_pinch`, `fist`, `tap`, or `none` (normal movement, for negative examples).
2. **Cues on/off.** With cues on, the watch buzzes every 3–5 s (random) after a 2 s lead-in. Do the gesture right after each buzz. Each buzz is logged as `CUE_<label>`.
3. Tap **Start**. The screen turns red while recording, and recording stops automatically after **30 s**. Tap anywhere on the screen (not a chip) to log a `MARK`, for example right as you pinch. **Stop** ends early, **Back** returns to gestures.
4. Pull the files to the laptop (from the project folder):
   ```powershell
   .\pull-recordings.ps1          # finds the watch automatically, saves to .\recordings
   .\pull-recordings.ps1 -Clear   # same, then deletes them from the watch
   ```

Each session saves `session_<date>_<time>_<label>.csv` plus a `.json` summary (sample counts, average rates, PPG status, cue/mark counts). The CSV is long-format:

| column | acc / gyro | ppg | event |
|---|---|---|---|
| `t_ns` | sensor timestamp | when the app received it | when it happened |
| `stream` | `acc` (m/s², incl. gravity) / `gyro` (rad/s) | `ppg` | `event` |
| `v1, v2, v3` | x, y, z | green value, status (0 = ok), SDK time in ms | — |
| `note` | — | `batch=<n>` (1 = arrived in real time) | `START`, `STOP`, `CUE_<label>`, `MARK`, `PPG_STATUS:<text>` |

All `t_ns` values use the same clock, so streams line up directly. Motion sensors run at the fastest rate the watch allows (shown live on screen). The cue buzz itself shows up in the accelerometer for about 50 ms after each `CUE`, so mask that out when labeling.

### Adding PPG (optical) data

Without extra setup, the app records motion only (the screen shows `ppg … no SDK`). To add raw green PPG:

1. Download the **Samsung Health Sensor SDK** from developer.samsung.com/health/sensor (needs a Samsung account). Put `samsung-health-sensor-api-<version>.aar` into **`wear/libs/`** and **Sync Gradle**. The build automatically switches from the stub to the real PPG code. The `.aar` is git-ignored, since it's Samsung's file to distribute.
2. On the watch, turn on the **Health Platform developer mode**: find **Health Platform** (Settings → Apps), tap it about 10 times until **[Dev mode]** appears. This allows testing without Samsung partner approval.
3. Run **wear** again, open the recorder, and tap **Start**. Allow the **body sensors** permission when asked.

The app prefers **on-demand PPG (100 Hz, delivered in real time)**, which Samsung says is meant for ~30 s foreground sessions (hence the 30 s limit), and falls back to continuous PPG (25 Hz). Check `ppgMaxBatch` in the `.json`: `1` means real time, while larger numbers mean readings arrived in batches. If the screen shows `error: SDK_POLICY_ERROR`, developer mode isn't on. `PERMISSION_ERROR` means the body-sensors permission was denied. If the build fails with missing classes after adding the `.aar`, send the error over (the SDK may need an extra library).

## Setup (one time)

1. **Install Android Studio** on the laptop. On first launch, let it install the Android SDK. If it asks, also install **SDK Platform 35** from the SDK Manager.
2. **Open this folder** in Android Studio (File → Open → `WatchGestureTest`) and let Gradle sync. Accept any suggested Gradle or plugin updates.
3. **Phone:** go to Settings → About phone → Software information and tap *Build number* 7 times. Then turn on Developer options → **USB debugging** (or Wireless debugging) and connect the phone.
4. **Watch:** go to Settings → About watch → Software and tap *Software version* about 5 times. Then turn on Developer options → **ADB debugging** and **Wireless debugging**.
   - In Android Studio, use the device dropdown → **Pair Devices Using Wi‑Fi**, then pair the watch with its pairing code. The laptop and watch need to be on the same Wi‑Fi network.
   - Alternative from a terminal: `adb pair <ip>:<pair-port>` (enter the code), then `adb connect <ip>:<port>`.

## Run

1. Choose the **mobile** run configuration and select your S23, then click Run.
2. Choose the **wear** run configuration and select your watch, then click Run.
3. Open **Gesture Test** on both devices, make some gestures, and watch the phone log fill in.

Logcat on the phone also shows each event under the tag `GestureTest`.

## Troubleshooting

- **Watch says "Phone not connected":** check that the watch is connected in the Galaxy Wearable app.
- **Watch says "Sent to phone" but nothing shows up:** both apps must be installed from the same Android Studio install (same debug key) with the same application ID. Reinstall both.
- **Too many false triggers:** raise `TRIGGER` (for example to 4.0).
- **Gestures are missed:** lower `TRIGGER` (for example to 2.5).
- **Too many UNCLEAR results:** lower `DOMINANCE` (for example to 1.25).
- **Doubles detected as singles:** do the two movements without pausing in between, or raise `QUIET_NS`.
- **Circles not detected:** make the circle bigger or smoother (from the elbow, not just the wrist), or lower `CIRCLE_MIN_TURN_DEG`.
- **Punch/pull missed:** punch harder, or lower `TRIGGER` in `PunchDetector.kt` (for example to 10). **Triggering by accident:** raise it.
- **Shake not closing the app:** shake a bit longer, or lower `SHAKE_MIN_STROKES` to 4. That makes quick doubles more likely to read as shakes.

## Next step

`mobile/.../GestureListenerService.kt` is where light control (LIFX scene activation, Govee API calls, etc.) would go.
