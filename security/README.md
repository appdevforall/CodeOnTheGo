# :security

Instant Hide (ADFA-40): a single, eyes-free way to disguise the IDE for a user who may be in
danger. Any of three triggers swaps Code On The Go to a working offline cryptogram game ("Code
Breaker"), swaps the launcher name/icon, and masks the app in Recents. The disguise persists across
restarts and reboots until the user performs the exit gesture. Instant Hide is **off by default**;
the user arms it in Settings → Security.

## Triggers (when armed)

Owned by `InstantHide` and one `SecurityController` per activity. `InstantHide.register`, called from
`IDEApplication` through `registerInstantHide`, mounts one on every activity through
`ActivityLifecycleCallbacks` and wraps its window callback to see its input, so the triggers are live on
every screen whatever its base class, the terminal included. Settings is `InstantHide.GesturesExempt` only
while the page with the Instant Hide switch is on show (read at each trigger), so arming the feature there
does not hide it; every other Settings page hides as any screen does. Arming or disarming starts or stops
the triggers at once on every open window (`InstantHide.armedChanged`), one resumed beside Settings on a
large screen included.

- **Three-finger tap** (`GestureDetectorHelper.ThreeFingerTapDetector`, fed every touch on the window
  and on its dialogs). A dialog is a window of its own: `InstantHide` learns of each one through
  [Curtains](https://github.com/square/curtains), which LeakCanary also uses, and feeds its touches to
  the activity's detector (ADFA-7657). A popup window (a popup menu, a dropdown, the editor's
  completion list) has no `Window` to hook, so a tap on one does nothing; the Security page warns
  in bold red that an open menu may block the hide (`DialogsWarning`). A dialog built on a context
  that is not an activity belongs to no activity, so it behaves as a popup. Curtains reaches the app's
  windows through hidden APIs; if a future Android blocks them, dialogs behave as popups too.
  Android 9 closes a dialog as the first finger lands outside it, before the others land, so there,
  while armed, a touch that starts outside a dialog reaches it only as the last finger lifts, which is
  when later versions close one, and not at all once a third finger lands.
  Android gives each finger's touches to the view under it, so a finger on a button that lifts first would
  click it before the tap is complete. Once a third finger lands, the window therefore gets a cancel and
  nothing more of that gesture, whether it turns out to hide or not (`HideTouchFilter`): while armed, no
  screen or dialog but an exempt one's sees a gesture of three or more fingers. One- and two-finger
  gestures, a pinch among them, are not touched.
- **Screen off** (`ACTION_SCREEN_OFF` broadcast). `InstantHide` registers one receiver on the Application,
  only while armed and only in the IDE's process, so it works with every screen paused, and with none open
  while a build or the terminal keeps the process alive after its task was swiped away. It does not hide
  when every open screen is exempt. See Known limits for a process that is not running.
- **Face-down** (`FaceDownDetector`): gravity Z past a threshold, armed only by a face-up or upright
  reading, so a phone already face down when a screen opens (held overhead, lying on your back) does
  not fire. `InstantHide` runs the sensor only while armed, and while a screen is resumed or a floating
  window shows.

A floating window (`:floating-window`) draws over other apps from a service, with no activity to watch it.
`:floating-window` does not know this module, so `registerInstantHide`, in `:app`, connects them:
`FLAG_SECURE` through `DockingManager.secure`, on windows already open too, and its touches through
`DockingManager.touchFilter`, one `HideTouchFilter` per window. While the only screen resumed is exempt,
neither the tap on a floating window nor turning the phone face down hides.

Any trigger calls `InstantHide.hide`: set the hidden-state flag (one that can't be saved does not
stop the hide), swap to the stealth launcher
alias, close the floating windows (the `onHide` hook), mask the notifications (`NeutralNotifications`),
then `InstantHide.showDisguise`: launch `CryptogramActivity` (`NEW_TASK | CLEAR_TASK`), remove the app's
other tasks, finish the IDE screen. The disguise has a task affinity of its own because disabling the
default alias makes Android remove the task that alias started, about a second later, with everything
in it.

While the flag is set, or the stealth icon is on, the same lifecycle callbacks send every activity but
the disguise to it as it is created or resumed, so no entry point can surface IDE UI. The icon counts
because it outlasts a flag that couldn't be saved; a launcher that can't be read counts as showing it.
Entry points whose `onCreate` does work — `LauncherActivity`, `DeepLinkActivity`,
`ExternalFileInstallActivity`, `CrashHandlerActivity` — also call `InstantHide.redirectIfHidden` and
return, so the work never starts. The redirect reuses a running
disguise (`CLEAR_TOP | SINGLE_TOP`), so a link or file opened while hidden does not reset the puzzle.
The redirect removes the entry point's own task too, so Recents keeps one card, the disguise's. The
exit gesture (slow double three-finger tap) clears the flag, restores the default alias, returns to
the IDE, and removes the disguise's task.

The exit gesture is the only way out, and the game shows none, since that would give the disguise away. So
the switch does not turn on where the touchscreen can't report the gesture: `canReportThreeFingers`
wants the platform's five-point feature, the only one above two points, or three fingers seen at once on
any IDE screen since the app started, for a screen that tracks three or four points or under-declares.
With touch exploration on (`isTouchExplorationOn`), as with TalkBack, the switch asks first: the screen
reader handles touches itself, so the app may not see the taps that hide and exit. One turned on after
arming gets no such question; Settings always says to turn it off before using the taps
(`ScreenReaderWarning`), which also gets a user stuck in the game out.

## The IDE ends behind the disguise

`CryptogramActivity` runs in a process of its own, `:disguise` (`DisguiseProcess`). Each time it comes
to the front it ends the IDE: SIGKILL to every other process of the app (`AppProcessKiller`: the IDE's,
the Gradle tooling server and daemons, the Termux shells and what they started), then it clears the
app's notifications. Nothing the IDE was doing gets the chance to save, clean up or show anything over
the disguise: a build, a Git job, the terminal sessions and unsaved edits all end, on every hide,
whatever triggered it. An IDE screen the stealth icon or a link opens while hidden starts the IDE's
process again to reach the disguise, which ends it once more. The `Application` starts nothing of the
IDE in `:disguise`, telemetry included, and a crash there ends it without the system's crash dialog,
which would name the IDE. The hidden flag is written to disk before the hide goes on, since the IDE's
process may be killed before a queued write lands. The exit gesture writes it the same way, starts
the IDE fresh, and ends `:disguise`, so the next hide starts a fresh one: this one read the settings
before the IDE ran again, and a stale copy would miss a feature turned on since, or undo settings
changed since when written back.

A write of the flag that fails, as on a full disk, leaves a flag that reads as no hide, which can tell
neither the disguise to end the IDE nor the IDE's own end that it is still hidden: the IDE then ends
itself, as for a refused disguise (below), whatever the flag reads. An exit whose write fails throws,
which ends `:disguise` as any crash there does: the IDE does not start, and the stealth icon opens the
disguise again.

Android starts no activity for an app with nothing on screen, so a hide as the screen goes off cannot
show the disguise: `showDisguise` finds no task of the disguise's. The IDE then ends itself
(`DisguiseProcess.endIdeHere`): it kills its other processes and switches off its components, as the
disguise would, then SIGKILLs its own process. The phone wakes to the home screen, and the stealth icon
opens the disguise. A start that throws, or app tasks that can't be read, count as refused too: the
IDE ends either way. Had the game in fact started, the kill ends its process too, and the phone shows
the home screen. A kill stops at once if the disguise ends meanwhile: the exit gesture starts the
IDE while the disguise may still be killing the old one.

Once the IDE is ended, nothing may start its process again while the disguise is up. The same thread
switches off every component of the app's that runs in the IDE's process (`IdeComponents`), so no
broadcast starts it (a restart's `BOOT_COMPLETED`), no other app opens a file with it, and the system
file picker no longer lists the IDE's documents provider: that root, the terminal's home folder, showed
under the app's real name and icon, and anyone could browse it while the app was hidden. The disguise's
own process keeps its components, the stealth icon's `StealthSplashActivity` among them; the launcher
aliases are `LauncherAliasManager`'s, and `LauncherActivity`, which the real icon opens, is left on. The exit switches the components back to what the manifest declares before it
starts the IDE. Only WorkManager sets one of them at run time, its job service, which it switches on
again whenever it starts. Both run under one lock, and a switch-off that comes after the exit leaves the
components on.

## Telemetry

Turning Instant Hide on turns telemetry off (`TelemetryOff`): the consent is recorded as declined in
device-protected storage, which the IDE reads before the phone is unlocked, so Sentry (to GlitchTip)
and Firebase Analytics never start again; Sentry is closed, Firebase's own saved collection setting
is turned off, and the help pages go offline, as for any decline. The IDE does the same as it starts,
for an install that turned the feature on before this existed, and telemetry does not start while the
feature is on, whatever the recorded consent says, in case that record was never written. Nor does
it start before the first unlock after a boot, when the setting can't be read: a process started then
starts it once the phone is unlocked, if the feature is off and consent allows. Nothing turns
telemetry back on: consent is asked only at setup. While the feature is on, a build does not upload
a Gradle build scan (`--scan` sends the build's details, project names included), whatever the build
setting says.

## Notifications

On a hide, before the disguise starts, `NeutralNotifications.mask` removes the app's ordinary
notifications, and the disguise clears them again once the IDE is gone. A
foreground-service notification cannot be removed while the service runs, so it is replaced under
the same id by one that shows only the disguise's name and a neutral icon. `GradleBuildService` and
`TermuxService` build that neutral notification themselves while the flag is set, so their updates do
not bring the IDE's text back, nor does a service Android restarts after the disguise killed it.
After the exit gesture each shows its own again on its next update.

## Launcher aliases

The real launcher activity is `LauncherActivity`, with no launcher filter. The default alias is named
`org.appdevforall.codeonthego.activities.SplashActivity`, the launcher component from before Instant
Hide, so `adb shell am start -n` commands that name it keep working. The five stealth aliases target
`StealthSplashActivity`, in `:disguise`, whose splash theme (`AppTheme.Splash.Stealth`) has no Code On
the Go logo: the system paints the starting window from the activity's theme before any app code runs,
and `LauncherActivity`'s shows the IDE's. It shows the disguise and starts nothing of the IDE. It is not
exported, so no other app can start it and, through `showDisguise`, close the IDE. The disguise's
Recents entry uses this device's stealth alias icon (`LauncherAliasManager.stealthIcon`).

## Screenshot / Recents masking

`FLAG_SECURE` is applied to each activity's window, and to each floating window, whenever Instant Hide is
armed — it blocks screenshots and masks the Recents thumbnail (a single flag; the two can't be separated).
A dialog or popup has a window of its own, which the flag does not cover. There is **no UI toggle**. The
only override is a QA escape hatch: if `/sdcard/Download/CodeOnTheGo.mfs` exists (`SecurityOverride`),
`FLAG_SECURE` is not applied and the app shows a one-time advisory, so QA can capture screenshots and bug
reports.

## Known limits

The app's own name, `<application android:label>`, is fixed at install; only the launcher entry's name
and icon can be swapped, because each alias has its own label. Android shows the app's name wherever
it lists the app, so these still say "Code on the Go" while hidden:

- The App info page, in Settings → Apps and two taps from the disguise: tap the title of its Recents
  card, then App info.
- A screen reader's label for that Recents card: the Pixel launcher reads the app's name before the
  task's title when the two differ, so TalkBack says "Code on the Go Code Breaker" aloud.

Renaming the app would rename it everywhere, hidden or not, and tie the disguise's name to the IDE.

A build copied to the Download folder keeps its own name there, out of the disguise's reach, so
Export asks first while Instant Hide is on: Copy anyway, or Cancel. Sharing a build sends it wherever
the user picks, and asks nothing.

Apps the user built and installed stay in view while hidden: each is an app of its own, and Android
lets one app uninstall another only once the user confirms. Settings says so below the switch, under a
heading that names the feature (`SecurityWarnings`), and to uninstall them (`BuiltAppsNotice`). The
switch's own summary says that open files close unsaved, and shows all of its lines at any font size:
the standard row stops at ten.

The settings live in credential-protected storage, which can't be read before the first unlock after a
boot. Until then Instant Hide reads as off and does nothing (`SecurityPreferences.readable`); after it,
every process reads the real settings, even one started before the unlock, whose shared `prefManager`
stays on the empty device-protected storage.

Screen off needs the IDE's process. Android can end it once the user leaves the app, and nothing then
listens. Since Android 14 it also holds the broadcast back from a cached process, one with no screen on
show and no foreground service, until the process next runs, if it ever does. Until then the launcher keeps
the IDE's name and icon. An app armed when the phone restarts listens once its process starts after the
unlock, or else once a screen of its opens. Settings says to hide before leaving the app
(`StoppedAppNotice`).

A three-finger tap on a floating window needs all three fingers on that window: Android gives a finger
beside it to whatever is behind. A small or minimized one may have no room; turn the phone face down
instead. The debugger's floating toolbar shows only its buttons, no code, so it has neither the tap nor
`FLAG_SECURE`.

The three-finger tap is not seen on a popup menu, dropdown or completion list (see Three-finger tap
above); a dialog, a bottom sheet included, no longer blocks it. The screen-off and face-down triggers
still work over a popup. The Security page says so in bold red, and to close it first with Back or turn
the phone face down (`DialogsWarning`).

## Pieces

| File | Role |
|---|---|
| `GestureDetectorHelper.kt` | Three-finger tap + slow-double-three-finger-tap detectors (unit-tested). |
| `InstantHide.kt` | Mounts a controller on every activity, runs the screen-off and face-down triggers, hides, and redirects to the disguise while hidden. |
| `HideTouchFilter.kt` | Keeps a three-finger tap from clicking what is under the fingers. One per window. |
| `FaceDownDetector.kt` | When a gravity reading completes a flip to face down (unit-tested). |
| `NeutralNotifications.kt` | Removes or neutralises the app's notifications while hidden (unit-tested). |
| `HideState.kt` | The armed and hidden flags, behind an interface tests can replace. |
| `LauncherAliasManager.kt` | Picks one of five stealth aliases per device (FNV-1a hash); enables/disables aliases. |
| `SecurityController.kt` | One activity's three-finger tap and `FLAG_SECURE`. |
| `SecurityOverride.kt` | The `CodeOnTheGo.mfs` magic-file check. |
| `CryptogramActivity.kt` + `FlowLayout.kt` + `res/layout/activity_cryptogram.xml` | The disguise game. |
| `DisguiseProcess.kt` | The disguise's own process, which ends the IDE's as it comes to the front (unit-tested). |
| `IdeComponents.kt` | Switches the IDE's components off while the disguise is up, and back on at the exit (unit-tested). |
| `AppProcessKiller.kt` | Kills the app's other processes and waits for them to exit (unit-tested). |

The on/off flag and hidden-state flag live in `:preferences`
(`preferences/.../internal/SecurityPreferences.kt`, `PreferenceManager`-backed). The Settings UI and
the launcher activity-aliases live in `:app`. User-facing strings live in `:resources`
(`security_strings.xml`) so they reach the Crowdin translation flow.

## ADR 0009 exception (Views, not Compose)

[ADR 0009](../docs/adr/0009-jetpack-compose-for-new-ui.md) requires new IDE UI to be Jetpack Compose.
The cryptogram disguise is a **deliberate, documented exception**: it is disposable camouflage ported
as-is from the Security Mockup prototype, not core IDE UI, and a Compose rebuild was explicitly out of
scope for ADFA-40. It is rendered in Views (XML + `FlowLayout`) with the game logic in the Activity.
It also, by design, omits the long-press help affordance (REVIEW.md §9) — surfacing IDE help on the
"game" would blow the disguise. A future Compose rebuild would be a separate change.
