# :security

Instant Hide (ADFA-40): a single, eyes-free way to disguise the IDE for a user who may be in
danger. Any of four triggers swaps Code On The Go to a working offline cryptogram game ("Code
Breaker"), swaps the launcher name/icon, and masks the app in Recents. The disguise persists across
restarts and reboots until the user performs the exit gesture. Instant Hide is **off by default**;
the user arms it in Settings → Security.

## Triggers (when armed)

Owned by `SecurityController`. `InstantHide.register`, called from `IDEApplication`, mounts one on
every activity through `ActivityLifecycleCallbacks` and wraps its window callback to see its input, so
the triggers are live on every screen whatever its base class, the terminal included. The security
Settings screen implements `InstantHide.GesturesExempt`, so arming the feature there does not hide it.

- **Three-finger tap** (`GestureDetectorHelper.ThreeFingerTapDetector`, fed every touch on the window
  and on its dialogs).
- **Screen off** (`ACTION_SCREEN_OFF` broadcast; registered once and kept across `onPause`, since the
  pause races the broadcast).
- **Face-down** (`FaceDownDetector`): gravity Z past a threshold, armed only by a face-up or upright
  reading, so a phone already face down when a screen opens (held overhead, lying on your back) does
  not fire.
- **60s inactivity**: a `Handler` reset by every touch, key and mouse event on the window, and by
  soft-keyboard typing, which reaches the focused view rather than the window: an `EditText` reports
  it through a `TextWatcher`, the code editor and the terminal through `ImeInput` (in `:resources`),
  which wraps their `InputConnection` (ADFA-7656). A dialog is a window of its own: `InstantHide`
  learns of each one through [Curtains](https://github.com/square/curtains), which LeakCanary also uses,
  and feeds its touches, keys, mouse-wheel and trackball input, and text-field typing to the activity's
  timer (ADFA-7657). When the timer runs out while a popup (a menu, a dropdown) or a system dialog
  has the focus, or while the soft keyboard shows over a view whose typing is not seen (a Compose
  field, a WebView, a plugin's view), on the activity's window or a focused dialog's, it starts again
  instead of hiding. The keyboard opening or closing over the activity's window, and the window getting
  the focus back, reset it too; over a dialog only the typing does. A phone left like that still hides
  when its screen times out.

Any trigger calls `triggerInstantHide()`: set the hidden-state flag, swap to the stealth launcher
alias, close the floating windows (the `onHide` hook), mask the notifications (`NeutralNotifications`),
then `InstantHide.showDisguise`: launch `CryptogramActivity` (`NEW_TASK | CLEAR_TASK`), remove the app's
other tasks, finish the IDE screen. The disguise has a task affinity of its own because disabling the
default alias makes Android remove the task that alias started, about a second later, with everything
in it.

While the flag is set, the same lifecycle callbacks send every activity but the disguise to it as it is
created or resumed, so no entry point can surface IDE UI. Entry points whose `onCreate` does work —
`LauncherActivity`, `DeepLinkActivity`, `ExternalFileInstallActivity`, `CrashHandlerActivity` — also
call `InstantHide.redirectIfHidden` and return, so the work never starts. The redirect reuses a running
disguise (`CLEAR_TOP | SINGLE_TOP`), so a link or file opened while hidden does not reset the puzzle.
The redirect removes the entry point's own task too, so Recents keeps one card, the disguise's. The
exit gesture (slow double three-finger tap) clears the flag, restores the default alias, returns to
the IDE, and removes the disguise's task.

## Notifications

On a hide, `NeutralNotifications.mask` removes the app's ordinary notifications. A
foreground-service notification cannot be removed while the service runs, so it is replaced under
the same id by one that shows only the disguise's name and a neutral icon. `GradleBuildService` and
`TermuxService` build that neutral notification themselves while the flag is set, so their updates do
not bring the IDE's text back. After the exit gesture each shows its own again on its next update.

## Launcher aliases

The real launcher activity is `LauncherActivity`, with no launcher filter. The default alias is named
`org.appdevforall.codeonthego.activities.SplashActivity`, the launcher component from before Instant
Hide, so `adb shell am start -n` commands that name it keep working. The five stealth aliases share
the target. The
disguise's Recents entry uses this device's stealth alias icon (`LauncherAliasManager.stealthIcon`).

## Screenshot / Recents masking

`FLAG_SECURE` is applied whenever Instant Hide is armed — it blocks screenshots and masks the Recents
thumbnail (a single flag; the two can't be separated). There is **no UI toggle**. The only override is
a QA escape hatch: if `/sdcard/Download/CodeOnTheGo.mfs` exists (`SecurityOverride`), `FLAG_SECURE` is
not applied and the app shows a one-time advisory, so QA can capture screenshots and bug reports.

## Known limits

The app's own name, `<application android:label>`, is fixed at install; only the launcher entry's name
and icon can be swapped, because each alias has its own label. Android shows the app's name wherever
it lists the app, so these still say "Code on the Go" while hidden:

- The App info page, in Settings → Apps and two taps from the disguise: tap the title of its Recents
  card, then App info.
- A screen reader's label for that Recents card: the Pixel launcher reads the app's name before the
  task's title when the two differ, so TalkBack says "Code on the Go Code Breaker" aloud.

Renaming the app would rename it everywhere, hidden or not, and tie the disguise's name to the IDE.

A popup window (a popup menu, a dropdown, the editor's completion list) has no `Window` whose input can
be watched, so a three-finger tap on one does nothing, and while a focusable one is open the screen does
not hide for inactivity. A tap on a popup that does not take the focus, such as the completion list, does
not count as input. The Instant Hide summary in Settings warns of this. Curtains reaches the app's
windows through hidden APIs; if a future Android blocks them, dialogs fall back to the popups' behaviour.
A dialog built on a context that is not an activity (the application's, for example) belongs to no
activity's timer, so it behaves as a popup too.

## Pieces

| File | Role |
|---|---|
| `GestureDetectorHelper.kt` | Three-finger tap + slow-double-three-finger-tap detectors (unit-tested). |
| `InstantHide.kt` | Mounts a controller on every activity and redirects to the disguise while hidden. |
| `FaceDownDetector.kt` | When a gravity reading completes a flip to face down (unit-tested). |
| `NeutralNotifications.kt` | Removes or neutralises the app's notifications while hidden (unit-tested). |
| `HideState.kt` | The armed and hidden flags, behind an interface tests can replace. |
| `LauncherAliasManager.kt` | Picks one of five stealth aliases per device (FNV-1a hash); enables/disables aliases. |
| `SecurityController.kt` | Owns the four triggers, the inactivity timer, and the `FLAG_SECURE` policy. |
| `SecurityOverride.kt` | The `CodeOnTheGo.mfs` magic-file check. |
| `CryptogramActivity.kt` + `FlowLayout.kt` + `res/layout/activity_cryptogram.xml` | The disguise game. |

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
