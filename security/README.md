# :security

Instant Hide (ADFA-40): a single, eyes-free way to disguise the IDE for a user who may be in
danger. Any of four triggers swaps Code On The Go to a working offline cryptogram game ("Code
Breaker"), swaps the launcher name/icon, and masks the app in Recents. The disguise persists across
restarts and reboots until the user performs the exit gesture. Instant Hide is **off by default**;
the user arms it in Settings → Security.

**An error hides.** A user who armed Instant Hide or Instant Wipe may be in danger. A neutralized check
that fails counts as neutralized (`Neutralization`). A hidden flag that can't be read counts as hidden
while either feature is on, or when that can't be read either (`InstantHide.failClosed`), so a user who
armed neither is not locked out by it. An arm flag that can't be read counts as on, so a trigger still
hides or wipes. Locking the user in the disguise, or wiping their work, is the safer failure; there is
no retry or recovery.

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

## Telemetry

Turning Instant Hide on turns telemetry off (`TelemetryOff`): the consent is recorded as declined in
device-protected storage, which the IDE reads before the phone is unlocked, so Sentry (to GlitchTip)
and Firebase Analytics never start again; Sentry is closed, Firebase's own saved collection setting
is turned off, and the help pages go offline, as for any decline. The IDE does the same as it starts,
for an install that turned the feature on before this existed. Nothing turns telemetry back on:
consent is asked only at setup. While the feature is on, a build does not upload a Gradle build scan
(`--scan` sends the build's details, project names included), whatever the build setting says.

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
`StealthSplashActivity`. The disguise's Recents entry uses this device's stealth alias icon
(`LauncherAliasManager.stealthIcon`).

A swap disables the default alias first, so if a `PackageManager` call throws midway the launcher
shows no icon rather than the real one beside the disguise (ADFA-6507).
`LauncherAliasManager.reconcile` repairs a swap left half done: the disguise and `LauncherActivity`
each check, as they start, that the launcher shows only their own icon, and redo the swap if it
shows both icons or neither. The disguise does this only when it reads that it is hidden or
neutralized, or can't tell (see above). A stealth icon tapped beside the real one on an
install that is neither is left from a failed restore, and making it the only icon would look like the
tamper fingerprint once both features are off. The exit gesture, or the next start of the IDE,
restores the real icon alone.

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
A wipe clears the hidden flag with the other settings, so `InstantHide.isHidden` also asks `Neutralization`:
a file whose save was under way does not float over the disguise, nor does a build notification show.
The Settings and practice screens are `InstantHide.GesturesExempt`, so arming/practicing cannot wipe.

- **Destroy** (`WipeManager` + `SecureShredder`): cancel the build, stop Termux, kill the app's other
  processes (`AppProcessKiller`: the tooling server, the Gradle daemons, the Termux shells and what they
  started) and wait, up to 2 s, until they have exited, close the project and the Recents DB, then
  overwrite-then-delete the source and DB files and the crash log (`idelog.txt` beside the projects
  folder: stack traces name projects and files), and fast-delete the bulk caches: the `build` and
  `.gradle` folders Gradle makes in the projects (`GradleCacheDirs`: beside a build or settings script,
  so a source package, project or module of that name is still overwritten), the terminal's home folder
  (shell history, SSH keys, git config, anything cloned there, and the IDE and Gradle homes and SDK
  inside it: a wiped install never runs the IDE again), in `noBackupFilesDir` the relocated build output
  (`gradle-build`, ADFA-4930) and Quick Build's `quickbuild-scratch`, the plugins (`filesDir/plugins`:
  each plugin's files, data and secrets; deleted, not overwritten, as the plugins still loaded run code
  mapped from it, and overwriting that would crash the app partway through the wipe), the databases
  folder, after the shred of the Recents DB in it (the code indexes name the user's classes and
  projects), install staging (`filesDir/temp`: a plugin built from the user's project; an install may
  still be reading it), the plugins' state, crash counts, icons and native libraries, which name them,
  the cache (the build's log), and last, as it is large and almost all packages, the terminal's prefix
  (`$PREFIX`: the system git config in `etc` and anything left in `tmp`). An error on one target, or on
  one file in it, leaves the rest of the wipe to run; a file whose name is not valid UTF-8 cannot be
  reached through Java and survives, with the folders holding it. Once the other processes are gone and
  the project is closed, before the shred, `AppWipeService.clearAccounts` removes the saved Git login,
  the settings that name a project, a file or the Git author, every other settings file (Quick Build's
  history, the plugins' settings and secrets), and every Keystore key the app holds, each on disk at
  once and with no line in logcat; it runs again after the shred, for settings that code still running
  wrote back. Settings are removed from the real ones, not only from `prefManager`'s, which a process
  started before the first unlock keeps over device-protected storage. The main settings file keeps the
  IDE's other settings; what a plugin writes into it, into device-protected storage or under a name of
  its own in the app's storage survives, as does a plugin an install under way when the wipe starts
  copies in after it. A clone, pull or push running in the app stops (its JGit monitor asks
  `Neutralization`); once a wipe has started none shows its outcome over the disguise, saves a login or
  logs, and the editor does not write its open tabs back. Behind a wipe, finished or stopped, a clone in
  the projects folder is left to the wipe's shred, and one outside it is shredded by the clone itself,
  even once its screen is gone, without a link in it leading the shred out; JGit itself deletes, without
  overwriting it, a clone stopped during the fetch. A crash once a wipe has started tells no one: the
  app logs nothing and shows no crash screen (`CredentialProtectedApplicationLoader.droppedByWipe`), and
  behind the disguise Sentry sends no event, transaction or log line and builds no attachment
  (`DeviceProtectedApplicationLoader.dropBehindDisguise`), though the system itself logs, in logcat's
  crash buffer, a crash that reaches the top of its thread (on the main thread, only one outside the
  plugin crash guard). While the wipe started in this process runs, the main thread is never ended: it
  goes back to its messages, so the disguise stays up and the wipe is not stopped partway, and on
  Android 10 and later the system logs a generic line ("Loop again would have the queued messages be
  executed before this one completed") that names nothing; once it has ended, or on an install hidden or
  wiped earlier, the app ends without a word, as it does when the wipe ends after such a crash, even if
  the disguise kept drawing; that stops a shred a clone outside the projects folder, or the offer to
  delete the projects outside it, may still be running. A screen whose launch threw during the wipe
  stays up until it ends, and a touch on it can bring up "isn't responding". A log line captured just
  before the wipe can still leave with Sentry's batch, sent up to 5 s later. Another thread that crashes
  ends alone.
  The wipe deletes projects only in the projects folder, so while Instant Wipe is on no project can be
  opened, created or cloned anywhere else (`WipeProjectScope`; a new project's own folder is checked, so
  its name cannot lead out), the editor closes one left open, and
  turning it on offers to delete, after two confirmations, the projects Recents lists elsewhere
  (`OutsideProjectsOffer`; one offer is up at a time, and one the screen loses before it is answered
  shows again). Neither the shred nor the fast delete follows a symbolic link: a link is
  removed, never what it points to, which may be outside the wipe. The overwrite is
  **best-effort only** -- not a guaranteed erase on flash -- so strings say "delete", not "securely
  erase"; device at-rest encryption is the real protection. The deletes run twice: a write from a
  thread of the app's own process, or from a process that outlasted the 2 s wait, can put a file back
  behind the first pass. One wipe runs at a time (`WipeGate` in `AppWipeService`); a dry run lets the
  next one start when it ends.
- **Neutralize** (`NeutralizationMarker`): a wipe writes `.pip` (filesDir) and `.pip2` (noBackupFilesDir)
  markers before its teardown, so a process death after they are written still leaves the install wiped,
  and blanks the prefs last. A death before then, while the wipe is being planned, leaves a hidden
  install with its work in place, which the exit gesture restores. Every activity, not only the launcher, then goes to the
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
  markers nor the prefs can be read, is checked again after unlock. A check that fails is not run
  again in the process, and counts as neutralized. Until that unlock the security
  features do nothing: `SecurityPreferences` reads every flag as false and drops writes, and the
  tamper check answers no. After it they read the real settings, even in a process started before
  the unlock, whose shared `prefManager` stays on the empty device-protected storage.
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
  a hide (the icon switch, closing the floating windows, masking the notifications, removing the other
  tasks) stay quiet when they fail. The disguise it then shows still logs a failure to read or repair
  its launcher icon (`LauncherAliasManager.stealthIcon`, `reconcile`), as it does after a hide; neither
  line mentions a wipe.
- **Practice**: arming either feature opens a safe, full-screen gesture rehearsal
  (`WipePracticeOverlayView` / `HidePracticeOverlayView`) that recognises the real gestures but never
  hides or wipes.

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
| `DisguiseProcess.kt` | The disguise's own process, which ends the IDE's as it comes to the front (unit-tested). |
| `WipeManager.kt` + `SecureShredder.kt` | Instant Wipe engine: teardown orchestration + overwrite-then-delete, twice (unit-tested). |
| `GradleCacheDirs.kt` | Which folders in a project are Gradle's, fast-deleted rather than overwritten (unit-tested). |
| `AppProcessKiller.kt` | Kills the app's other processes and waits for them to exit (unit-tested). |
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
