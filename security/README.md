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

- **Three-finger tap** (`GestureDetectorHelper.ThreeFingerTapDetector`, fed every touch on the window).
- **Screen off** (`ACTION_SCREEN_OFF` broadcast; registered once and kept across `onPause`, since the
  pause races the broadcast).
- **Face-down** (`FaceDownDetector`): gravity Z past a threshold, armed only by a face-up or upright
  reading, so a phone already face down when a screen opens (held overhead, lying on your back) does
  not fire.
- **60s inactivity**: a `Handler` reset by every touch, key and mouse event on the window. When it runs
  out while the soft keyboard is showing or a dialog or popup has the focus, it starts again instead
  of hiding, since those take input the window never sees. The keyboard opening or closing, and the
  window getting the focus back, reset it too. A phone left like that still hides when its screen
  times out.

Any trigger calls `triggerInstantHide()`: set the hidden-state flag, swap to the stealth launcher
alias, close the floating windows (the `onHide` hook), mask the notifications (`NeutralNotifications`),
then `InstantHide.showDisguise`: launch `CryptogramActivity` (`NEW_TASK | CLEAR_TASK`), remove the app's
other tasks, finish the IDE screen. The disguise has a task affinity of its own because disabling the
default alias makes Android remove the task that alias started, about a second later, with everything
in it.

While the flag is set, or the install is neutralized by Instant Wipe (below), the same lifecycle
callbacks send every activity but the disguise to it as it is created or resumed, so no entry point can surface IDE UI. Entry points whose `onCreate` does work —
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
Hide, so `adb shell am start -n` commands that name it keep working. The five stealth aliases target
`StealthSplashActivity`. The disguise's Recents entry uses this device's stealth alias icon
(`LauncherAliasManager.stealthIcon`).

A swap disables the default alias first, so if a `PackageManager` call throws midway the launcher
shows no icon rather than the real one beside the disguise (ADFA-6507).
`LauncherAliasManager.reconcile` repairs a swap left half done: the disguise and `LauncherActivity`
each check, as they start, that the launcher shows only their own icon, and redo the swap if it
shows both icons or neither.

## Screenshot / Recents masking

`FLAG_SECURE` is applied whenever Instant Hide is armed — it blocks screenshots and masks the Recents
thumbnail (a single flag; the two can't be separated). There is **no UI toggle**. The only override is
a QA escape hatch: if `/sdcard/Download/CodeOnTheGo.mfs` exists (`SecurityOverride`), `FLAG_SECURE` is
not applied and the app shows a one-time advisory, so QA can capture screenshots and bug reports.

## Instant Wipe (ADFA-6510)

A separately-armed escalation (its own Settings toggle, off by default, behind a blocking destructive
warning). When armed, a single-finger **circular sweep** (`GestureDetectorHelper.CircleGestureDetector`:
most of the screen wide, a near-full turn, and round in any direction, so a swipe out and back is not one)
on any surface -- IDE, the disguise, or the terminal -- irreversibly destroys the user's work and
neutralizes the app to the disguise. Instant, no dialog, no undo. As for a hide, the disguise shows at
once, with the floating windows closed and the notifications masked (`InstantHide.hideOutsideActivities`).
The Settings and practice screens are `InstantHide.GesturesExempt`, so arming/practicing cannot wipe.

- **Destroy** (`WipeManager` + `SecureShredder`): cancel the build, stop Termux, kill the app's other
  processes (`AppProcessKiller`: the tooling server, the Gradle daemons, the Termux shells and what
  they started) and wait, up to 2 s, until they have exited, close the project and the Recents DB, then
  overwrite-then-delete the source and DB files and fast-delete the bulk regenerable caches: the
  `build` and `.gradle` folders Gradle makes in the projects (`GradleCacheDirs`: beside a build or
  settings script, so a source package, project or module of that name is still overwritten), the IDE
  and Gradle homes, and in `noBackupFilesDir` the relocated build output (`gradle-build`, ADFA-4930)
  and Quick Build's `quickbuild-scratch`. Neither the shred nor the fast delete follows a symbolic
  link: a link is removed, never what it points to, which may be outside the wipe. The overwrite is
  **best-effort only** -- not a guaranteed erase on flash -- so strings say "delete", not "securely
  erase"; device at-rest encryption is the real protection. The deletes run twice: a write from a
  thread of the app's own process, or from a process that outlasted the 2 s wait, can put a file back
  behind the first pass. One wipe runs at a time (`WipeGate` in `AppWipeService`); a dry run lets the
  next one start when it ends.
- **Neutralize** (`NeutralizationMarker`): after a wipe, `.pip` (filesDir) and `.pip2` (noBackupFilesDir)
  markers are written and the prefs blanked. Every activity, not only the launcher, then goes to the
  disguise whenever a marker is present (`HideState.neutralized`, read by `InstantHide.redirectIfHidden`). **Tamper**: clearing app data strips the markers but the launcher stealth alias
  survives, so blank prefs + a stealth icon in place of the real one (any stealth alias enabled, the real
  icon disabled) + no marker is treated as tamper and also neutralizes. The real icon beside a stealth one
  is not: only a restore that failed halfway leaves that, on an install that was never wiped.
  It **does not re-wipe** -- the signature cannot tell a prior wipe from a plain Instant Hide whose data
  was cleared, so re-wiping would risk destroying work never meant for it. The exit gesture is a no-op
  once neutralized. The check runs once per process, on a thread of its own started with the
  `Application`, and its answer is kept in memory (`Neutralization`, ADFA-7585): a screen that asks
  before it finishes waits for it, and a wipe in the running process marks the answer at once. An
  answer found before the user unlocked the phone after a restart (Direct Boot), when neither the
  markers nor the prefs can be read, is checked again after unlock, and a check that fails is not
  kept.
- **Module boundary**: the engine (`WipeManager`, `SecureShredder`, `CircleGestureDetector`) and the
  markers live in `:security`; the `:app` side (`AppWipeService`, which owns the build service, Termux,
  project manager and Room DB) implements the `WipeService` interface and is reached from `:security`
  via `WipeServiceProvider` on the `Application`.
- **Splash**: the stealth aliases route through `StealthSplashActivity` with a logo-free splash
  (`AppTheme.Splash.Stealth`) so launching the disguise never flashes the Code On The Go logo. It is
  not exported, so no other app can start it and, through `showDisguise`, close the IDE.
- **`CodeOnTheGo.nowipe`** (`SecurityOverride.isWipeDryRun`): a **debug-only** dev/QA override -- the wipe
  enumerates and logs its targets but deletes nothing (honored only in `BuildConfig.DEBUG`). It still
  runs the teardown, so it kills the tooling server: reopen the project before building again. A real
  wipe logs nothing, so logcat tells no one that a wipe ran or what it removed. The steps it shares with
  a hide (concealing the launcher shortcuts, the icon switch, closing the floating windows, masking the
  notifications, removing the other tasks) stay quiet when they fail. The disguise it then shows still
  logs a failure to read or repair its launcher icon (`LauncherAliasManager.stealthIcon`, `reconcile`),
  as it does after a hide; neither line mentions a wipe.
- **Practice**: arming either feature opens a safe, full-screen gesture rehearsal
  (`WipePracticeOverlayView` / `HidePracticeOverlayView`) that recognises the real gestures but never
  hides or wipes.

## Launcher shortcuts (ADFA-7375)

The app's launcher shortcuts (ADFA-3010: Create project, Open project, the newest recent projects) would
show the IDE, and project names, on the disguise's icon and on the home screen. `InstantHide.register`
takes two hooks, `onConceal` and `onReveal`; `IDEApplication` points them at `AppShortcutPublisher`.

- **Conceal** runs on every hide and wipe right after the hidden flag is set and before the alias swap,
  so nothing that can fail runs before it, and before a wipe closes the recent-projects database.
  Pinned copies cannot be removed by an app, so each is relabelled with the disguise's name and icon,
  with an intent that names no project, then disabled; every dynamic shortcut is removed. Android
  would disable only the pinned copies still in the menu when the default alias goes, and leave a pin
  outside the menu working. The relabel can be refused (rate-limited while the app is in the
  background); disabling and removing cannot. That split is from AOSP's `ShortcutService`, not yet
  seen on a phone. A concealed pin carries a mark in its extras, so a refused relabel is retried on
  the next cold start while hidden. It also drops a project switch the editor holds, which
  would otherwise open as the hide closes the editor.
- **Gate**: `InstantHide.isConcealed` (hidden, or neutralized by a wipe). While it is true the publisher
  never observes the recent-projects table and never opens its database; `ShortcutActivity` shows the
  disguise; `MainActivity` and the editor ignore a `ShortcutRequest`.
- **Reveal** runs when the exit gesture ends a hide, after the default alias is restored: the menu is
  published again, pinned copies of listed projects get their names back, and a pin whose project left
  the list gets a generic label.
- Every shortcut names the default alias as its activity; Android would otherwise attach it to the
  first enabled launcher activity, the disguise's while hidden. Ids name the disguise, not the IDE.
- Wipe deletes the shortcut-id key (`quote.key` in `noBackupFilesDir`), so a pin left on the home
  screen cannot be matched to a project.
- Debug builds turn off LeakCanary's own dynamic shortcut, which would show on the disguise's icon.

Limits: a pinned copy of a manifest shortcut from an earlier build is immutable, so it stays greyed
with its label "Create project" or "Open project"; Security settings counts the pinned shortcuts and
asks the user to remove them. If the relabel is rate-limited, a pinned copy is greyed with its old label until the next cold start
while hidden retries it.

## Known limits

The app's own name, `<application android:label>`, is fixed at install; only the launcher entry's name
and icon can be swapped, because each alias has its own label. Android shows the app's name wherever
it lists the app, so these still say "Code on the Go" while hidden:

- The App info page, in Settings → Apps and two taps from the disguise: tap the title of its Recents
  card, then App info.
- A screen reader's label for that Recents card: the Pixel launcher reads the app's name before the
  task's title when the two differ, so TalkBack says "Code on the Go Code Breaker" aloud.

Renaming the app would rename it everywhere, hidden or not, and tie the disguise's name to the IDE.

Instant Wipe cannot stop the threads of its own process. Android has no way to kill one thread, and a
thread in the middle of a write does not stop when asked. The editor saving its list of open files
as the disguise covers it is one such write. The second delete pass removes what such a write puts
back before it, not what it puts back after. A killed process can still finish the system call it
is in; the wipe waits up to 2 s for each to exit, so one stuck longer, such as a write on stalled
storage, is not waited for. The kills stop after 10 rounds, so a process whose kill failed in every
round, or one started after the last, keeps running; a failed kill is unlikely, since these processes
share the app's uid. A child process that made itself non-dumpable is hidden from the app by `/proc`'s
hidepid mount, so it is not killed. In each of these cases the wipe deletes anyway and reports
nothing: waiting longer leaves the work on a phone that may be taken, and a report could tell an
observer that a wipe ran. The components a wipe stops still log
their own shutdown in a real wipe, as when a project closes: the project manager and the indexers
stopping, the tooling server exiting with code 137, the terminal finding its shells gone. None of
them mentions a wipe.

The tamper check needs a stealth icon in place of the real one. If the wipe's own switch to the
disguise fails partway, leaving no stealth icon, or if someone with root enables the real icon
again, clearing the app's data afterwards leaves no tamper signature: the markers, which a data clear
removes, were the only record of the wipe.

## Pieces

| File | Role |
|---|---|
| `GestureDetectorHelper.kt` | Three-finger tap + slow-double-three-finger-tap (hide) and single-finger circle-sweep (wipe) detectors (unit-tested). |
| `InstantHide.kt` | Mounts a controller on every activity and redirects to the disguise while hidden. |
| `FaceDownDetector.kt` | When a gravity reading completes a flip to face down (unit-tested). |
| `NeutralNotifications.kt` | Removes or neutralises the app's notifications while hidden (unit-tested). |
| `HideState.kt` | The armed and hidden flags, behind an interface tests can replace. |
| `LauncherAliasManager.kt` | Picks one of five stealth aliases per device (FNV-1a hash); enables/disables aliases. |
| `SecurityController.kt` | Owns the hide triggers, the inactivity timer, the `FLAG_SECURE` policy, and the wipe circle detector. |
| `SecurityOverride.kt` | The `CodeOnTheGo.mfs` (FLAG_SECURE) and `CodeOnTheGo.nowipe` (debug-only wipe dry-run) magic-file checks. |
| `CryptogramActivity.kt` + `FlowLayout.kt` + `res/layout/activity_cryptogram.xml` | The disguise game. |
| `WipeManager.kt` + `SecureShredder.kt` | Instant Wipe engine: teardown orchestration + overwrite-then-delete, twice (unit-tested). |
| `GradleCacheDirs.kt` | Which folders in a project are Gradle's, fast-deleted rather than overwritten (unit-tested). |
| `AppProcessKiller.kt` | Kills the app's other processes, and waits for them to exit, before the wipe deletes anything (unit-tested). |
| `WipeService.kt` | `WipeService` / `WipeServiceProvider` boundary interfaces (impl in `:app`). |
| `NeutralizationMarker.kt` | `.pip`/`.pip2` tripwire + the tamper signature (`isWiped`/`isTampered`). |
| `Neutralization.kt` | The marker check, once per process and off the main thread, kept in memory. |
| `WipePracticeOverlayView.kt` / `HidePracticeOverlayView.kt` + their activities | Safe full-screen gesture rehearsals. |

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

The Instant Wipe / Hide **practice overlays** (`WipePracticeOverlayView`, `HidePracticeOverlayView`)
are also Views under this exception: they do custom `Canvas` finger-trail rendering and feed raw
`MotionEvent`s to the **same** `GestureDetectorHelper` detectors as the real triggers, so the rehearsal
exercises the production recognition exactly. Rebuilding them on Compose's higher-level gesture APIs
would fork that recognition; it is a possible future change, not a goal here.

## REVIEW.md exception (`android.util.Log`, not SLF4J)

REVIEW.md §6 asks for SLF4J. This module and `AppWipeService` use `android.util.Log` on purpose: it
reaches logcat only. In the IDE, an SLF4J line also goes into the IDE's own log buffer, which the IDE
Logs tab shows, and with telemetry consent a line at INFO or above becomes a breadcrumb on the next
crash report sent to GlitchTip. A failure that a hide, a dry-run wipe or the disguise logged through
SLF4J would tell whoever reads that buffer or report that a hide or wipe ran.
