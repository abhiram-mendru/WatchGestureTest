# Watch Gesture Test

Two small apps for testing wrist gestures:

- **wear** (Galaxy Watch6): detects gestures only while the app is open, buzzes, and sends the gesture name to the phone.
- **mobile** (Galaxy S23): receives each gesture and shows it in a log. It doesn't do anything else.

Both apps use the application ID `com.abroom.gesturetest`. The Wearable Data Layer only delivers messages between apps with the same ID **and** the same signing key. Debug builds from the same Android Studio install meet both conditions automatically.

## Gestures

The names assume the watch is on your **left wrist** with the buttons toward your hand. The phone log also shows the raw axis and sign, so you can rename gestures if your setup differs.

| Gesture | Movement | Gyro axis |
|---|---|---|
| `TWIST_PALM_UP` / `TWIST_PALM_DOWN` | Rotate your forearm, like turning a doorknob | X |
| `FLICK_UP` / `FLICK_DOWN` | Quickly raise or lower your hand, pivoting at the elbow | Y |
| `SWIPE_LEFT` / `SWIPE_RIGHT` | Quickly sweep your forearm sideways | Z |
| `SHAKE` | Rapid back-and-forth on any axis. **Closes the app** (after sending to the phone) | — |
| `UNCLEAR` | Two axes moved about equally (a diagonal movement) | — |

Each gesture takes about 0.4 s to recognize, followed by a 0.5 s pause so the return movement isn't counted. You can tune the thresholds at the top of `wear/.../GestureDetector.kt` (`TRIGGER`, `DOMINANCE`, and so on). The phone log shows each event's `peak` and `ratio` to help with tuning.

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

## Next step

`mobile/.../GestureListenerService.kt` is where light control (LIFX scene activation, Govee API calls, etc.) would go.
