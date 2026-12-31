# Experiments

Features that aren't ready for every user ship off. The file `CodeOnTheGo.exp` in the device's `Download/` folder is the overall switch, and it lists which experiments are on or off. Without it, CoGo behaves as released.

## Turning experiments on

1. Create the file: `adb shell touch /storage/emulated/0/Download/CodeOnTheGo.exp`
2. Force-stop and reopen CoGo. Every experiment is now on, and the homepage title reads "Code on the Go." with a trailing dot.
3. To turn some off, tap the title, uncheck them, and tap OK. Then force-stop and reopen CoGo again.

Delete the file to turn everything off.

Flag files are read once per process, so force-stop CoGo after any change. Reopening it from Recents keeps the old value.

## Seeing what's on

Tap the homepage title. The checkboxes show what is saved in the file, so a change you have not restarted for already shows there.

## The file

JSON, one key per `Experiment` entry, each value `"on"` or `"off"`:

```json
{"QUICK_BUILD": "on", "PROFILER": "off"}
```

An experiment the file does not list is on, so an empty file turns on all of them, and a new experiment starts on for everyone who has the file. A listed value other than `"on"` is off. A malformed file turns on the overall switch and no experiments.

Edit the file by hand for an experiment that runs before the homepage, such as `CRASH_ON_ICON_LONG_PRESS`:

```bash
adb shell 'echo "{\"CRASH_ON_ICON_LONG_PRESS\": \"off\"}" > /storage/emulated/0/Download/CodeOnTheGo.exp'
```

CoGo can read the file only once it has storage access. On a fresh install, experiments stay off until onboarding grants it, so `CRASH_ON_ICON_LONG_PRESS` does nothing on the first onboarding screen.

## The list: `Experiment`

[`Experiment.kt`](common/src/main/java/org/appdevforall/codeonthego/utils/Experiment.kt) holds one entry per experimental feature. That enum is the complete list. An entry's name is its key in the file, so renaming one turns it on for everyone who has the file, even if they had turned it off.

| Field | Meaning |
|---|---|
| `label` | What the user sees in the list. |
| `jiraKey` | The open ticket that decides whether the feature graduates or goes. |

## Adding an experiment

1. Open a "Graduate or remove experiment: <feature>" ticket.
2. Add an entry: `MY_FEATURE("My feature", "ADFA-1234")`.
3. Gate the code with `Experiments.isOn(Experiment.MY_FEATURE)`.

Never read the flag directly. `FeatureFlags.isExperimentsEnabled` is `internal` to `:common`, so other modules can't. `Experiments.enabled` is the overall switch (the file exists, whatever it lists), and only permanent consumers of the switch itself use it:

- the title dot
- `IdeFeatureFlagService`
- zip templates that mark themselves `experimental`

## Graduating or removing an experiment

Delete its entry. The compiler then flags every remaining gate.

- **Graduate:** at each gate, keep the "on" branch and delete the "off" branch.
- **Remove:** delete the feature along with its gates.

Do it in one PR, then close the ticket.

## Nightly stale-experiment report

[`stale-experiments.yml`](.github/workflows/stale-experiments.yml) runs nightly and on demand. It reads each `jiraKey` from `Experiment.kt`, and in the run summary it lists every experiment whose ticket is Done: the decision is made, but the gate is still in the code. It only reports, so it never fails a build.

## Plugins

Plugins see only the overall switch, through `IdeFeatureFlagService.isExperimentsEnabled()`. Individual experiments aren't exposed: a plugin that depended on an entry would break when the entry is deleted.
