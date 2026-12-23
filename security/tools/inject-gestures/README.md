# Gesture injector for device tests

Instant Hide and Instant Wipe fire on gestures that `adb shell input` cannot make: `input tap` is one
finger and `input swipe` one straight line. Scripts that write raw `sendevent` streams fail too, since
SELinux keeps the shell from writing `/dev/input` on current Android. `Inject.java` instead injects real
multi-touch `MotionEvent`s, with the timing the detectors in `GestureDetectorHelper` check, through
the framework's hidden `injectInputEvent`, which a program run as the shell user through `app_process`
may call.

| Command | Gesture | What it does |
|---|---|---|
| `Inject hide` | One three-finger tap | Instant Hide, when armed, on any IDE screen |
| `Inject exit` | Two three-finger taps 0.5 s apart | Leaves the disguise |
| `Inject circle` | A one-finger circle, 80% of the screen wide, in 0.9 s | Instant Wipe, when armed: **deletes everything the app keeps** |

The circle is centred on the screen, whose size the injector reads from `wm size` and prints; the
taps are centred across it, a third of the way down: in the game the keyboard covers the lower part,
and a tap with a finger on it is not seen (the exit fails). `circle cx cy r`, or `hide`/`exit` with
`cx cy r` (r ignored), places a gesture by hand, in pixels. Tested on a Pixel 8a running Android 17.

## Build

With JDK 11 or later and the Android SDK:

```bash
javac --release 11 -cp "$ANDROID_HOME/platforms/android-36/android.jar" -d out Inject.java
"$ANDROID_HOME/build-tools/36.0.0/d8" --min-api 28 --output . out/*.class   # writes classes.dex
adb push classes.dex /data/local/tmp/inject.dex
```

## Run

```bash
adb shell CLASSPATH=/data/local/tmp/inject.dex app_process / Inject hide
```

- The gesture must land on an IDE screen. Settings and the practice screens ignore the triggers, and
  so does the game, but for its own circle and exit gestures.
- Start the IDE with `adb shell am start -n org.appdevforall.codeonthego/.activities.SplashActivity`:
  debug builds have a second launcher entry, LeakCanary's.
- To rehearse a wipe without deleting anything, in a debug build, create
  `/sdcard/Download/CodeOnTheGo.nowipe` first: the circle then only lists what it would delete, in logcat.
