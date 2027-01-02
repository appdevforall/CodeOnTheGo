# :security

Instant Hide (ADFA-40): a single, eyes-free way to disguise the IDE for a user who may be in
danger. Any of three triggers swaps Code On The Go to a working offline cryptogram game ("Code
Breaker"), swaps the launcher name/icon, and masks the app in Recents. The disguise persists across
restarts and reboots until the user performs the exit gesture. Instant Hide is **off by default**;
the user arms it in Settings → Security.

**An error hides.** A user who armed Instant Hide or Instant Wipe may be in danger. A neutralized check
that fails counts as neutralized (`Neutralization`). A hidden flag that can't be read counts as hidden
while either feature is on, or when that can't be read either (`InstantHide.failClosed`), so a user who
armed neither is not locked out by it. An arm flag that can't be read counts as on, so a trigger still
hides or wipes. Locking the user in the disguise, or wiping their work, is the safer failure; there is
no retry or recovery. The neutralized check that fails locks out even a user who armed neither: the
tamper half of it, a `PackageManager` call, can't be told from a tamper, whose fingerprint is that
neither feature reads as armed. The failed answer lasts as long as the process that found it.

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
  completion list, a help tooltip) has no `Window` to hook, so `InstantHide` takes the popup itself from its
  root view, a hidden API too, and sets a touch interceptor on it, which sees each touch first (`PopupTouches`,
  ADFA-7797). It follows a floating window's rules, as it can belong to one. While Instant Hide is armed, a screen
  and a dialog also stop splitting a gesture with other windows (`FLAG_SPLIT_TOUCH`), as a popup does while either
  feature is armed. So three fingers count with one on the code and two on the completion list or the keyboard. The
  price: a key pressed while another finger still rests on the code does not type. Android 16 ignores the flag, so
  the fingers on the app's windows are also counted together (`SharedTap`); a finger on the keyboard, which is
  another app's window, does not count there. The two menus of the Add-ons
  Manager are Compose popups, which take no interceptor, so a tap on one does nothing; the Security page warns in bold
  red that an open menu may block the hide (`DialogsWarning`).
  The editor's error box and its parameter hints are views in the editor's own window (`BaseEditorWindow`), so both
  gestures work on them. The name badge of a peer in shared editing (`PeerCursorWindow`) takes no touches, so they
  reach the editor's window. A dialog built on a context that is not an activity belongs to no activity, so a tap
  on it does nothing. Should a future Android block these hidden APIs, neither gesture is seen on a dialog or a popup.
  Android closes a popup, and Android 9 a dialog too, as the first finger lands outside it, before the others
  land or the wipe circle is drawn. So while Instant Hide or Instant Wipe is armed, such a touch reaches it
  only as the last finger lifts, which is when later versions close a dialog, and not at all once a third
  finger lands with Instant Hide armed (`HeldTouch`). A popup open since before either was armed is watched
  from the next time it opens.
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
neither the tap on a floating window nor turning the phone face down hides. The wipe circle on
one is stricter, since a wipe can't be undone: it does nothing while any exempt screen is started, paused or
not (in split screen on Android 9 a paused practice screen still shows).

Any trigger calls `InstantHide.hide`: set the hidden-state flag (one that can't be saved does not
stop the hide), swap to the stealth launcher
alias, close the floating windows (the `onHide` hook), mask the notifications (`NeutralNotifications`),
then `InstantHide.showDisguise`: launch `CryptogramActivity` (`NEW_TASK | CLEAR_TASK`), remove the app's
other tasks, finish the IDE screen. The disguise has a task affinity of its own because disabling the
default alias makes Android remove the task that alias started, about a second later, with everything
in it.

While the flag is set, the install is neutralized by Instant Wipe (below), or the stealth icon is on, the
same lifecycle callbacks send every activity but the disguise to it as it is created or resumed, so no
entry point can surface IDE UI. The icon counts because it outlasts a flag that couldn't be saved; a
launcher that can't be read counts as showing it. Entry points whose `onCreate` does work —
`LauncherActivity`, `DeepLinkActivity`, `ExternalFileInstallActivity`, `CrashHandlerActivity` — also
call `InstantHide.redirectIfHidden` and return, so the work never starts. The redirect reuses a running
disguise (`CLEAR_TOP | SINGLE_TOP`), so a link or file opened while hidden does not reset the puzzle.
The redirect removes the entry point's own task too, so Recents keeps one card, the disguise's. The
exit gesture (slow double three-finger tap) clears the flag, restores the default alias, returns to
the IDE, and removes the disguise's task.

The exit gesture is the only way out, and the game shows none, since that would give the disguise away. So
the switch does not turn on where the touchscreen can't report the gesture: `canReportThreeFingers`
wants the platform's five-point feature, the only one above two points, or three fingers seen at once on
any IDE screen since the app started, for a screen that tracks three or four points or under-declares.
Some phones have three-finger gestures of their own, such as a screenshot swipe or split screen, and take the touch
away from the app as the third finger lands (seen on an OPPO CPH2471, ColorOS). The app gets a cancel and never sees
the fingers lift, so the detector counts that cancel as the tap: hide, exit and the rehearsal work with the phone's
gestures on. It counts only while all three fingers are still down within 8 dp of where they landed, so a phone that takes
the touch only once a finger has moved farther than that does not hide by its own swipe (an itel A667L takes the touch
10 dp into the swipe). The price is that on a phone that takes the touch at once (the OPPO, and a OnePlus 6T with its
three-finger screenshot on), the phone's own three-finger gesture, made over the IDE, hides too, and made twice in a row
over the game, exits. A palm that the phone rejects while three parts of it rest on the screen hides as well.
A phone could also keep the third finger from the app altogether. No API tells, so Instant Hide turns on only once the
user has made both gestures in the rehearsal (Practice, below).
With touch exploration on (`isTouchExplorationOn`), as with TalkBack, the switch asks first: the screen
reader handles touches itself, so the app may not see the taps that hide and exit. One turned on after
arming gets no such question; Settings always says to turn it off before using the taps or the circle
(`ScreenReaderWarning`), which also gets a user stuck in the game out.

## The IDE ends behind the disguise

`CryptogramActivity` runs in a process of its own, `:disguise` (`DisguiseProcess`). Each time it comes
to the front it ends the IDE: SIGKILL to every other process of the app (`AppProcessKiller`: the IDE's,
the Gradle tooling server and daemons, the Termux shells and what they started), then it clears the
app's notifications. Nothing the IDE was doing gets the chance to save, clean up or show anything over
the disguise: a build, a Git job, the terminal sessions and unsaved edits all end, on every hide,
whatever triggered it. An IDE screen the stealth icon or a link opens while hidden starts the IDE's
process again to reach the disguise, which ends it once more. The wiper's process, `:wiper`, is spared:
loaded but not asked, it ends with the IDE's binding. The `Application` starts nothing of the IDE in
`:disguise` or `:wiper`, telemetry included, and a crash there ends it without the system's crash dialog,
which would name the IDE. While the IDE runs with Instant Hide or Instant Wipe on, it keeps `:disguise`
loaded (`DisguiseService`, bound by `DisguiseLink` as the IDE starts and as either feature is turned on
or off), so a hide shows the game without waiting for a process to start. The binding
(`BIND_NOT_PERCEPTIBLE`) ranks it below the IDE, in front or in the background with a project open, so a
phone short of memory reclaims it before the IDE (from Android 11; Android 10 only while the IDE is in
front, and Android 9 ranks the two alike once the IDE leaves the screen); Android starts it again after a
delay, a second at first and longer while memory is short or it keeps being reclaimed, and a hide in
between starts the game's process itself, about a second slower. A process keeps what it read of the
settings file and writes all of it back with any change, so Instant Hide's and Instant Wipe's settings
(`SecurityPreferences`) are read again from the file, if another process changed it, as each screen opens
and resumes (`InstantHide`; the game, whose process runs none of its callbacks, in `CryptogramActivity`)
and before each write: a `:disguise` loaded early, or left from an earlier game, acts on what the IDE
wrote since, and the exit does not undo it. Reads in between, such as the triggers' on every touch event,
come from memory. The hidden flag is written to disk before the hide goes on, since the IDE's process may
be killed before a queued write lands. The exit gesture writes it the same way, starts the IDE fresh, and
ends `:disguise`, which the IDE loads again fresh.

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
IDE ends either way. Had the game in fact started, it stays on screen: the kill spares the game's
process and the wiper's. A kill stops at once if the disguise ends meanwhile: the exit gesture starts the
IDE while the disguise may still be killing the old one.

Once the IDE is ended, nothing may start its process again while the disguise is up. The same thread
switches off every component of the app's that runs in the IDE's process (`IdeComponents`), so no
broadcast starts it (a restart's `BOOT_COMPLETED`), no other app opens a file with it, no app or
`adb shell am start` starts `LauncherActivity`, which the real icon opens and which is exported, and the
system file picker no longer lists the IDE's documents provider: that root, the terminal's home folder,
showed under the app's real name and icon, and anyone could browse it while the app was hidden. The
disguise's process and the wiper's keep their components, the stealth icon's `StealthSplashActivity`
among them, which runs in `:disguise`; the launcher aliases are `LauncherAliasManager`'s. The exit switches the components back to what the manifest declares before it
starts the IDE. Only WorkManager sets one of them at run time, its job service, which it switches on
again whenever it starts. Both run under one lock, and a switch-off that comes after the exit leaves the
components on.

## Telemetry

Turning Instant Hide or Instant Wipe on turns telemetry off (`TelemetryOff`): the consent is recorded as declined in
device-protected storage, which the IDE reads before the phone is unlocked, so Sentry (to GlitchTip)
and Firebase Analytics never start again; Sentry is closed, Firebase's own saved collection setting
is turned off, and the help pages go offline, as for any decline. The IDE does the same as it starts,
for an install that turned the feature on before this existed, and telemetry does not start while
either feature is on, whatever the recorded consent says, in case that record was never written. Nor
does it start before the first unlock after a boot, when the settings can't be read: a process started
then starts it once the phone is unlocked, if neither feature is on and consent allows. Nothing turns
telemetry back on: consent is asked only at setup. While either feature is on, a build does not upload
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
restores the real icon alone. That stealth icon still opens the game, which removes the IDE's screens,
unsaved edits included, but not its process: the app is not hidden, so the game ends nothing. The exit
gesture brings the IDE back.

## Screenshot / Recents masking

`FLAG_SECURE` is applied to each activity's window, and to each floating window, whenever Instant Hide is
armed — it blocks screenshots and masks the Recents thumbnail (a single flag; the two can't be separated).
A dialog or popup has a window of its own, which the flag does not cover. There is **no UI toggle**. The
only override is a QA escape hatch: if `/sdcard/Download/CodeOnTheGo.mfs` exists (`SecurityOverride`),
`FLAG_SECURE` is not applied and the app shows a one-time advisory, so QA can capture screenshots and bug
reports.

## Instant Wipe (ADFA-6510)

A separately-armed escalation (its own Settings toggle, off by default, behind a blocking destructive
warning). When armed, a single-finger **circular sweep** (`GestureDetectorHelper.CircleGestureDetector`:
most of the screen wide, a near-full turn or more, and round in any direction, so a swipe out and back is not
one; nor is a stroke that crosses its own middle, or one made of legs at right angles, below)
on any surface -- IDE, a dialog over it, a floating window, the disguise, or the terminal -- irreversibly destroys everything
the app keeps and leaves it the disguise for good. Instant, no dialog, no undo. The Security page of Settings and the
practice screens are `InstantHide.GesturesExempt`, so arming/practicing cannot wipe.

- **What counts as a circle**: under stress a user overshoots, stops short, shakes, or goes round again, since
  nothing happens until the finger lifts. So a circle may pass a full turn by any amount and end anywhere;
  a cap on the turn, or on the distance from end to start, misses those. A long pan or a wandering stroke
  can turn as far as a circle, and differs in two ways: it runs through the middle of its own box
  (`insideShare`), or along two directions at right angles (`squareness`, so a rectangle does not fire).
  `CircleGestureRatesTest` measures both sides on simulated strokes with a fixed seed; change a limit only
  with its rates in view. Of the wandering strokes, up to 1% still fire: those that close a rough triangle or
  loop round the middle.
- **The wiper is loaded before it is needed** (`WiperService`, a process of its own, `:wiper`): the IDE
  binds it as it starts with Instant Wipe on and as Instant Wipe is turned on (`WiperLink`), so a wipe
  does not wait on a process starting, which can fail or lag on a phone short of memory. Only when no
  wiper answers does it wait, up to two seconds, and then run in the disguise's process. The wiper reads
  nothing and waits, at the IDE's own priority, unlike the game's process: a phone short of memory treats it as
  it treats the IDE, since a wipe that waits matters more than a hide that does. The game's process is
  loaded too (`DisguiseLink`, above), so the wipe starts the game in a process already running under
  its own name. Turning Instant Wipe off unbinds it, and so does the IDE's process ending
  (a hide, or Android reclaiming it): with no wipe started or asked for, its process ends. A binding
  Android gave up, to the wiper or to the game's process, is replaced on the next bind.
- **Trigger** (`AppWipeService.trigger`): writes the `.pip` (filesDir) and `.pip2` (noBackupFilesDir)
  markers, sets the hidden flag, switches to the stealth icon, closes the floating windows and masks the
  notifications as a hide does, starts the disguise with the wipe asked for (`Wiper.intent`), then sends
  the wiper its message. It also schedules `WipeJob`, which runs in the wiper's process: it starts the
  wipe there when the wiper was not loaded or the message was lost, and keeps the wipe running once the
  game leaves the screen. A process with no screen in front is cached, and from Android 14 a cached
  process is frozen within seconds; while the system runs a job, its process is not cached, and nothing
  shows, where a foreground service would post a notification naming the app. The disguise, started for
  the wipe or on a wiped install, binds the wiper for the wipe too: that starts it if the message did
  not, keeps the wiper's process at the game's priority while the game is on screen, and has Android
  start it again should it die. A wiper that does not answer within two seconds leaves the wipe to the
  disguise's own process. Only if the disguise, the message and the job all fail does the wipe run in
  the IDE's process, behind the IDE screen left up.
- **Wipe** (`Wiper`, in `:wiper`, or in `:disguise` when the wiper does not answer): SIGKILLs every other
  process of the app first (`AppProcessKiller`: the IDE's, the tooling server and Gradle daemons, the
  Termux shells and what they started), and keeps killing any that starts again (a service Android
  restarts, the stealth icon tapped) until the wipe ends; when that thread can't start, as when memory
  runs out, the wipe still runs after the first kill, but a process that starts again during the wipe is
  not killed. The game's process and the wiper's spare each other. A process just forked bears zygote's
  name for some milliseconds before its own, so the killer waits for its name before it decides (for up
  to 2 s from when it first sees it, then kills it). The game's process is loaded before the wipe, so
  only a game whose process Android had ended is born during the kill. Nothing the IDE was running gets
  to save, clean up or write behind it: a clone, pull, push, build or unsaved edit just ends. Then
  `WipeManager`, in one pass: deletes every Keystore key
  the app holds (what they encrypted, the saved Git login, can never be read), empties the settings
  folders on both storages (the Git name and email, the last project and its open files, the plugins'
  settings: the delete that follows can take minutes), then at once, each on a thread of its own, deletes
  the projects folder, the crash log beside it (`idelog.txt`: stack traces name projects and files), the
  Recents DB and what the IDE was deleting outside the projects folder as it ended (`OutsideDeletes`,
  below), and empties all the app's own storage: its data folder (settings, the terminal's home and
  prefix, the code indexes, the build output, the plugins and their data, the caches), its
  device-protected storage, and its folders on shared storage (`Android/data`, `obb`, `media`). Only the
  two markers are kept, and the `OutsideDeletes` list while the folders it names are deleted, so a wipe
  cut short finds them again; after, it keeps only those that survived, for the next wipe. In the
  projects the user's files go first, the `build` and `.gradle` folders Gradle makes last
  (`SecureShredder`, `GradleCacheDirs`): from Android 11 each file on shared storage takes a round trip
  through Android's storage layer (FUSE), about 70 a second, so a large workspace takes minutes.
  MediaStore deletes what it indexes there several times faster, in one call, so the wipe asks it first
  for the user's files, then deletes the rest of them file by file (such as `.git`, which it does not
  index), then asks it for Gradle's output, then deletes the rest of that file by file, then asks it
  once more for everything: the app's own deletes skip MediaStore's database, and would leave the paths
  and names of the user's files in it (`MediaIndex`).
  Nothing is overwritten: on flash an overwrite lands on other blocks. What a delete leaves on the flash
  is still under Android's own storage encryption, but its keys are the phone's, not the app's: the wipe
  cannot delete them, so that data is only as safe as the phone itself, its screen lock included. An
  error on one step, an `Error` too, leaves the rest to run. No delete follows a symbolic link; each opens a folder its owner cannot list or change first
  (Go's module cache is read-only; a folder that holds a marker is opened too), since the app owns it,
  and changes no other: on shared storage each change is a round trip through FUSE. A real wipe logs
  nothing.
- **A wipe cut short is finished** (the game swiped away, the phone turned off): the disguise wipes again,
  unasked, each time it starts on an install that has the markers, and `WipeJob` outlives a restart, so
  the wipe goes on without anyone opening the game. It waits for the first unlock after the restart: until
  then Android keeps the files encrypted, and the wipe can't reach them. A wipe that has run to its end takes the job off, so nothing the user makes later is deleted by it; only the
  game, opened on a wiped install, wipes again. One real wipe runs per process: a
  wipe that fails in a wiper process that stays alive, as when its plan can't be made, runs again only
  once Android has ended that process, since until then the disguise hands each wipe to it, and it does
  nothing.
- **After the wipe** the app starts nothing of the IDE: `IDEApplication` and
  `CredentialProtectedApplicationLoader` stop at the markers, so no folder is made again; the first screen
  goes to the disguise. A crash there ends the app without a word
  (`CredentialProtectedApplicationLoader.endIfWiped`), and behind the disguise Sentry sends nothing
  (`DeviceProtectedApplicationLoader.dropBehindDisguise`). The game's own circle does nothing more: its
  process read the settings before the wipe deleted them, and a second trigger would write them back.
  A game started for a wipe, or on a wiped install, knows it at once, whichever process wipes
  (`Wiper.startIfAsked`). Otherwise that check (`Neutralization.isKnownWiped`) answers no when it fails,
  so an error there still wipes.
- **Only where the wipe deletes**: that is the projects folder and the app's own folders, the terminal's
  home among them, which the wipe empties (`AppWipeService.ownFolders`). While Instant Wipe is on no
  project can be opened, created or cloned anywhere else (`WipeProjectScope`; a new project's own folder
  is checked, so its name cannot lead out, and so is the folder a link names), and the editor closes one
  left open, without saving: unsaved edits there are lost. Turning it on stops a clone running anywhere
  else (`RunningClones`): what it has written is deleted at once, its HTTP transfer fails at its next
  read, even inside a large object (git-core's
  `StopOnRead`; JGit's own cancel waits for the end of an object), whatever it wrote since goes when it
  ends, even once its screen is gone. Settings says at once which clone stopped and why
  (`StoppedClonesNotice`), and the clone screen says it too once the delete has ended. It also offers to
  delete, after two confirmations, the projects Recents lists elsewhere (`OutsideProjectsOffer`; one
  offer is up at a time, and one the screen loses before it is answered shows again; a project that is a
  symbolic link is shown and deleted as the folder it names, and the link goes too). What the terminal
  writes elsewhere on shared storage is the user's to manage. Each delete outside the projects folder, a
  stopped clone's or the offer's, is listed on disk while it runs (`OutsideDeletes`, separated by NUL,
  since a folder's name may hold a line break): a hide or a wipe that ends the IDE midway leaves the
  rest to the next wipe. Once it ends, MediaStore drops what it indexed under each folder, as for the
  wipe (`MediaIndex`; a folder that is a symbolic link is left alone, as every delete leaves one), and a
  folder still there stays listed, so the next wipe tries it again. A stopped clone into a folder that
  was there already, empty, deletes what it wrote and leaves the folder, the user's, with its MediaStore
  entry; the stop's delete leaves the folder listed while the clone may write on, and whichever of the
  two deletes ends last, once the clone has, takes it off. A folder is listed once, and comes off only
  when no other delete in the IDE still runs on it (a stopped clone's has two, the stop's and the
  clone's own). Each write goes aside in a new file, renamed over the list. A list that cannot be read
  is left as it is by a delete, which would otherwise drop what it names on one failed read, and is
  deleted when Instant Wipe is turned off or a wipe ends, as the wipe cannot use it. So the list can
  outlive a wipe, naming in the disguise's storage a folder that survived it, until a later wipe deletes
  the folder. Turning Instant Wipe off clears the list.
- **Turning it on** also turns telemetry off and stops build scans, as Instant Hide does (see Telemetry),
  and erases the crash log; while it is on no crash is written there.
- **Neutralize** (`NeutralizationMarker`): every activity, not only the launcher, goes to the disguise
  whenever a marker is present (`HideState.neutralized`, read by `InstantHide.redirectIfHidden`), and the
  exit gesture does nothing. **Tamper**: clearing app data strips the markers but the launcher stealth
  alias survives, so blank prefs + a stealth icon in place of the real one (any stealth alias enabled,
  the real icon disabled) + no marker is treated as tamper and also neutralizes. The real icon beside a
  stealth one is not: only a restore that failed halfway leaves that, on an install that was never wiped.
  It **does not re-wipe** -- the signature cannot tell a prior wipe from a plain Instant Hide whose data
  was cleared, so re-wiping would risk destroying work never meant for it. The check runs once per
  process, on a thread of its own started with the `Application`, and its answer is kept in memory
  (`Neutralization`, ADFA-7585): a screen that asks before it finishes waits for it, and a wipe in the
  running process marks the answer at once. An answer found before the user unlocked the phone after a
  restart (Direct Boot), when neither the markers nor the prefs can be read, is checked again after
  unlock. A check that fails is not run again in the process, and counts as neutralized. Until that
  unlock the security features do nothing: `SecurityPreferences` reads every flag as false and drops
  writes, and the tamper check answers no. After it they read the real settings, even in a process
  started before the unlock, whose shared `prefManager` stays on the empty device-protected storage.
- **Module boundary**: the engine (`Wiper`, `WipeManager`, `SecureShredder`, `CircleGestureDetector`) and
  the markers live in `:security`; the `:app` side (`AppWipeService`, which knows the projects folder and
  the Room DB) implements the `WipeService` interface and is reached from `:security` via
  `WipeServiceProvider` on the `Application`.
- **Splash**: the stealth aliases route through `StealthSplashActivity` with a logo-free splash
  (`AppTheme.Splash.Stealth`) so launching the disguise never flashes the Code On The Go logo. It is
  not exported, so no other app can start it and, through `showDisguise`, close the IDE.
- **`CodeOnTheGo.nowipe`** (`SecurityOverride.isWipeDryRun`): a **debug-only** dev/QA override -- the wipe
  enumerates and logs its targets but deletes nothing (honored only in `BuildConfig.DEBUG`). It still
  kills the app's other processes, the IDE's included. The steps a real wipe shares with a hide (concealing the launcher shortcuts, the
  icon switch, closing the floating windows, masking the notifications, removing the other tasks) stay quiet
  when they fail. The disguise it then shows still logs a failure to read or repair its launcher icon
  (`LauncherAliasManager.stealthIcon`, `reconcile`), as it does after a hide; neither line mentions a wipe.
- **Practice**: turning either switch on opens a safe, full-screen gesture rehearsal
  (`WipePracticeOverlayView` / `HidePracticeOverlayView`) that recognises the real gestures but never
  hides or wipes. The feature turns on only when the rehearsal is finished (`Rehearsal`, in `:app`), so nothing
  that turning it on does (telemetry, clones, the offer to delete outside projects) happens before. A user who
  leaves the rehearsal finds the switch off, and Settings says why; one whose app is killed there finds it off.
  The second half of the Instant Hide rehearsal, the way back, is practiced on a picture of the game
  (`puzzle_game.webp`, one for light and one for dark). Once Instant Hide is on, `StealthIconActivity` shows the icon
  and the name to look for, of this phone's stealth alias: while hidden, only the user's memory has the way back.
  That page is `InstantHide.GesturesExempt` too: a user may try the taps there, and a hide would lose unsaved changes.
  As on the Security page, nothing hides or wipes until the user leaves the page.
  After a change to the game's screen, take the two pictures again. The home screens of an OPPO CPH2471, a moto g 5G
  (2024) and a Samsung SM-G781U put the stealth icon where the real one was, and the real one back there after the exit.
- **The phone's own three-finger gestures** (`PhoneGestures`): on a phone that takes the touch as the third finger
  lands, each of them hides too. A row on the Security page says what is known about this phone, in this order: what
  the last rehearsed or checked three-finger tap showed (did it end in a cancel?), whether a maker's own setting says
  the gesture is on, and whether the maker is known for such gestures. The row, or the button in it, opens
  `PhoneGesturesActivity`: what the problem is, a test with the real detector, and the steps for this maker. Each of
  its pages asks for one thing, and each place in the phone's settings (`PhoneGestures.Fix`) is a page of its own,
  since the settings cover the app and the user must remember the steps. Back from there the app reads the maker's
  switches again and says whether the step is done; it stores no progress, and asks where it cannot read them. The
  test at the end has the last word. "I cannot find the switch" leads to a search of the settings, and from there
  to the next step. After a rehearsal in which the phone took the tap, the page with the icon leads here.
  Tested phones that take the touch: OPPO CPH2471 (ColorOS 12.1, on by default there) and OnePlus 6T (OxygenOS 11, off
  as found). An itel A667L waits for the swipe, so it has no problem. The other makers' steps come from help
  pages and are marked as not tried. The pictures were taken on the two tested phones, without the
  drawing above OPPO's switches so that the switches fit on the screen. Below them the page shows how to come back
  (`BackButton`): a drawing of the bottom bar with Back marked, on the side where the maker has the button, or of the
  swipe on a phone without such a bar. The side is a guess from the brand, since no API tells it;
  add a maker with its places in `PhoneGestures.Maker`. Each of OPPO's three settings was seen to follow its
  switch on the CPH2471, where the split screen gesture alone also takes the touch.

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
- **Gate**: `InstantHide.isConcealed` (hidden, or neutralized by a wipe). A hidden flag that can't be
  read counts as hidden while Instant Hide or Instant Wipe is on, or when that can't be read either; a
  wiped check that fails counts as wiped. While it is true the publisher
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

## Testing on a device

`adb shell input` cannot make the hide, exit or wipe gestures. [`tools/inject-gestures`](tools/inject-gestures/README.md)
injects them from a computer: a three-finger tap, the slow double tap and the circle.

## Known limits

The app's own name, `<application android:label>`, is fixed at install; only the launcher entry's name
and icon can be swapped, because each alias has its own label. Android shows the app's name wherever
it lists the app, so these still say "Code on the Go" while hidden:

- The App info page, in Settings → Apps and two taps from the disguise: tap the title of its Recents
  card, then App info.
- A screen reader's label for that Recents card: the Pixel launcher reads the app's name before the
  task's title when the two differ, so TalkBack says "Code on the Go Code Breaker" aloud.

Renaming the app would rename it everywhere, hidden or not, and tie the disguise's name to the IDE.
The warning shown as Instant Wipe is turned on says so: the game is still Code on the Go, its App info
names it, and a competent investigator can find it.

A process SIGKILLed by the wipe can still finish the system call it is in; `AppProcessKiller` waits up
to 2 s for each to exit, so one stuck longer, such as a write on stalled storage, is not waited for. A
child process that made itself non-dumpable is hidden from the app by `/proc`'s hidepid mount, so it is
not killed. A file whose name is not valid UTF-8 cannot be reached through Java and survives the wipe,
with the folders holding it. In each of these cases the wipe deletes anyway and reports nothing:
waiting longer leaves the work on a phone that may be taken, and a report could tell an observer that a
wipe ran.

A clone over a transport other than HTTP(S), such as `git://`, has no read to fail, so it stops only
at the end of an object; what it writes until then is deleted when it ends.

After the wipe the components stay off: the wipe deletes the hidden flag with the settings, and a wiped
install counts as hidden (`DisguiseProcess.hidden`). So nothing starts the IDE's process, and the
libraries that start before `Application.onCreate` (Firebase, the profile installer) write nothing
again. Android makes the empty `Android/data` and `Android/obb` folders named for the package whenever
the app asks for them, as the wipe does.

Android stops a job after about ten minutes. A wipe still running then goes on while the game is in
front; behind it, the process can freeze until the job runs again, which Android does after a pause.

Android writes its list of jobs to disk about two seconds after a change. A phone that loses power within
two seconds of the circle forgets `WipeJob`, and the wipe goes on only once the game is opened; one that
loses power within two seconds of the wipe's end wipes once more after the restart. Force stop, in the
app's App info, also takes the job off, and so does clearing the app's data.

If the disguise, the wiper's message and `WipeJob` all fail, the wipe runs in the IDE's process: the
IDE's own threads can write behind it, and a crash ends it, until the disguise next starts and wipes
again. A wiper that answers the game late wipes beside the game's own wipe: both delete the same files,
which is slower, not wrong.

The CPU profiler, an experiment that is off unless `CodeOnTheGo.exp` is present, runs `simpleperf` as the
shell user through Shizuku. A hide or a wipe cannot end it: a profile being recorded goes on, and its
file in `/data/local/tmp` stays.

A hide ends the IDE wherever it is. A Git operation cut short can leave a `.lock` file in the project's
`.git` folder, and Git then refuses that repository until the file is deleted; a clone into the projects
folder leaves the folder it was writing, which a new clone into it refuses as not empty.

Apps the user built and installed stay in view while hidden, and installed after a wipe: each is an
app of its own, and Android lets one app uninstall another only once the user confirms, in a dialog
that would name the wipe. Settings says so below the switches, under a heading that names both
features (`SecurityWarnings`, which numbers its rows), and to uninstall them (`BuiltAppsNotice`); it also says that the app
stays, as the game. The projects folder, `/sdcard/CodeOnTheGoProjects`, keeps its name in
shared storage, where any Files app shows it; Settings says so too (`ProjectsFolderNotice`). Instant Hide's own summary says that open files close unsaved; a wipe deletes
them anyway. Each switch shows all the lines of its summary at any font size: the standard row stops at
ten.

The tamper check needs a stealth icon in place of the real one. If the wipe's own switch to the
disguise fails partway, leaving no stealth icon, or if someone with root enables the real icon
again, clearing the app's data afterwards leaves no tamper signature: the markers, which a data clear
removes, were the only record of the wipe.

A build copied to the Download folder keeps its own name there, where neither the disguise nor a wipe
reaches, so Export asks first while Instant Hide or Instant Wipe is on, saying which: Copy anyway, or
Cancel (`BuildExport.copyOutWarning`). Sharing a build sends it wherever the user picks, and asks nothing.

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

With touch exploration on, as with TalkBack, Android turns a one-finger drag into hover events, so the
circle, the only way to wipe, is not seen and nothing is deleted, in the game too. The warning shown as
Instant Wipe is turned on says so first if a screen reader is on then; one turned on later gets only the
Settings text (`ScreenReaderWarning`). Hover events are not read for a circle.

A wipe circle on a floating window has only to start on its content: Android sends that finger's whole
stroke to the window, past its edges too. Started on the title bar of a window that is not maximized, it
moves the window instead.

A phone setting for three-finger gestures turned on after Instant Hide could still take the exit gesture from the
game, if that phone keeps the third finger from the app altogether. Turning that setting off again gives the gesture back.

The three-finger tap and the wipe circle are not seen on the two menus of the Add-ons Manager, which are
Compose popups, nor on the on-screen keyboard, which is another app's window. Up to Android 15, a three-finger tap that starts
beside the keyboard still counts (see Three-finger tap above). The screen-off and face-down triggers still hide over them; nothing else wipes. The Security page tells the user in
bold red to close a menu or a list first with Back, or to turn the phone face down to hide (`DialogsWarning`).

While either feature is armed, a tap beside an open popup closes the popup as the finger lifts, not as it lands. A
popup that leaves the touches beside it to the window behind, such as the completion list, still closes as the finger
lands, and that window sees the tap.

## Pieces

| File | Role |
|---|---|
| `GestureDetectorHelper.kt` | Three-finger tap + slow-double-three-finger-tap (hide) and single-finger circle-sweep (wipe) detectors (unit-tested). |
| `InstantHide.kt` | Mounts a controller on every activity, runs the screen-off and face-down triggers, hides, and redirects to the disguise while hidden. |
| `HideTouchFilter.kt` | Keeps a three-finger tap from clicking what is under the fingers. One per window. |
| `HeldTouch.kt` | Keeps a gesture that starts outside a dialog or popup from closing it too soon. |
| `SharedTap.kt` | Sees a three-finger tap whose fingers land on more than one window (unit-tested). |
| `PopupTouches.kt` | Finds the popup of a root view and shows its touches to the triggers (unit-tested). |
| `FaceDownDetector.kt` | When a gravity reading completes a flip to face down (unit-tested). |
| `NeutralNotifications.kt` | Removes or neutralises the app's notifications while hidden (unit-tested). |
| `HideState.kt` | The armed and hidden flags, behind an interface tests can replace. |
| `PhoneGestures.kt` | What is known about this phone's own three-finger gestures: makers, settings, last tap (unit-tested). |
| `BackButton.kt` | Whether this phone has a Back button and on which side, for the picture on those pages (unit-tested). |
| `PhoneGesturesActivity.kt` | The pages that test this phone for them and show how to turn them off (unit-tested). |
| `StealthIconActivity.kt` | Shows the icon to look for while hidden, once Instant Hide is turned on (unit-tested). |
| `LauncherAliasManager.kt` | Picks one of five stealth aliases per device (FNV-1a hash); enables/disables aliases. |
| `SecurityController.kt` | One activity's three-finger tap, wipe circle and `FLAG_SECURE`. |
| `SecurityOverride.kt` | The `CodeOnTheGo.mfs` (FLAG_SECURE) and `CodeOnTheGo.nowipe` (debug-only wipe dry-run) magic-file checks. |
| `CryptogramActivity.kt` + `FlowLayout.kt` + `res/layout/activity_cryptogram.xml` | The disguise game. |
| `DisguiseProcess.kt` | The disguise's own process, which ends the IDE's as it comes to the front (unit-tested). |
| `IdeComponents.kt` | Switches the IDE's components off while the disguise is up, and back on at the exit (unit-tested). |
| `Wiper.kt` | Runs the wipe, killing the app's other processes before and during it but the game's and the wiper's (unit-tested). |
| `DisguiseService.kt` + `DisguiseLink.kt` | The game's process, loaded while Instant Hide or Instant Wipe is on (unit-tested). |
| `WiperService.kt` + `WiperLink.kt` | The wiper's process, loaded while Instant Wipe is on, and the IDE's and the game's side of it: bind, message, hand-off (unit-tested). |
| `WipeJob.kt` | Keeps the wiper's process from being cached and frozen once the game leaves the screen, starts the wipe if the message did not, and finishes one after a restart (unit-tested). |
| `WipeManager.kt` + `SecureShredder.kt` | Instant Wipe engine: deletes the user's work, caches last, while the app's storage is emptied but the markers (unit-tested). |
| `MediaIndex.kt` | Deletes through MediaStore what it indexes under the projects folder: the user's files before their file-by-file delete, Gradle's output before its own, and everything once more after (unit-tested). |
| `GradleCacheDirs.kt` | Which folders in a project are Gradle's, deleted after the user's files (unit-tested). |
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

`PhoneGesturesActivity` and `StealthIconActivity` are Views for the same reasons: the first feeds raw `MotionEvent`s to
the same detector, the second is one page of text with a button, and nothing else in this module needs Compose.

## REVIEW.md exception (`android.util.Log`, not SLF4J)

REVIEW.md §6 asks for SLF4J. This module and `AppWipeService` use `android.util.Log` on purpose: it
reaches logcat only. In the IDE, an SLF4J line also goes into the IDE's own log buffer, which the IDE
Logs tab shows, and with telemetry consent a line at INFO or above becomes a breadcrumb on the next
crash report sent to GlitchTip. A failure that a hide, a dry-run wipe or the disguise logged through
SLF4J would tell whoever reads that buffer or report that a hide or wipe ran.
