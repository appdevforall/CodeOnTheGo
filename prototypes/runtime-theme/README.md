# Runtime theme prototype

Throwaway. Question: can CoGo apply a theme's colors while it runs, on Android 9 (API 28) and up,
when its XML refers to compiled color resources? Not part of the CoGo build; delete once answered.

## Run

Needs JDK 17+ and an Android SDK with platform 36. Uses the repo root's Gradle wrapper.

```sh
# from the repository root
./gradlew -p prototypes/runtime-theme :app:installDebug
```

Pick a method (the app restarts), then apply Ocean, Night and Built-in in turn. The report under
the buttons compares seven ways of reading a color with the chosen theme. Also open the dialog.

## Methods

Each builds a resource table holding only the new colors (`ColorTable.kt`).

| Method | API | Expected on a device |
|---|---|---|
| 1. `addAssetPath`, same config | 28+ | Android 9/10: no change. The first of two equal configs wins |
| 2. `addAssetPath`, `-v28` config | 28+ | Applies once; later changes need a restart |
| 3. Replace our package, `-v28` config | 28+ | Repeated changes and reset work |
| 4. `ResourcesLoader` | 30+ | Works; the supported API |

**Device results: none yet.** The expectations come from reading AOSP `AssetManager2::FindEntry`
and `ResTable_config::isBetterThan` (android-9.0.0_r61, android-10.0.0_r47).

## Checked so far

- Builds; `aapt2 dump resources` reads the generated table.
- Robolectric (API 28): methods 1-3 run, and method 3 survives repeated changes. This is not
  evidence about real Android: it passes method 1, which the Android 9 source says should fail.
- Method 4 has not run: Robolectric stops on an internal assertion.

## Findings

- Compose and the editor take colors as plain values; only XML resources need the override.
- Material's table writer is package-private and broke a second theme change here, hence our own.
- Putting our package ahead of the app's crashes layout inflation (string lookups go by position).
- `quickbuild/runtime/.../LegacyResourceSwap.java` says the last-added package wins. The AOSP source
  says otherwise for equal configs. Not reproduced on a device.

## Cost if method 3 holds

- Hidden API on 28-29 (`ApkAssets`, `setApkAssets`); reachable because targetSdk is 28.
- Every activity applies the table before inflating, then is recreated on a change.
- Colors only. Fonts, images and sounds need their own route.
- Colors written as literals in XML or code are not reached.
