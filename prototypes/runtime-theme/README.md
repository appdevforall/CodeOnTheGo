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

The expectations came from reading AOSP `AssetManager2::FindEntry` and
`ResTable_config::isBetterThan` (android-9.0.0_r61, android-10.0.0_r47).

## Device results

Round 1 (d3b2018; no hidden-API bypass, no cache flush). API 28, 30 and 37; no API 29 phone.

- 1: no effect.
- 2: partly applies once; fully applies after an app restart.
- 3: blocked everywhere (`NoSuchMethodException` for `loadFromPath` and `setApkAssets`). Apps
  targeting API 28+ cannot reach these without a bypass.
- 4: all reads pass on API 30 and 37. On API 37 some buttons kept their old color.

Round 2 (ff43b94; bypass as in `IDEApplication`, plus a cache flush). Same phones.

- 3: all reads pass on API 28, 30 and 37, through 15 changes in one process and a rotation.
- 4: all reads pass on API 30 and 37.
- 2: the first apply is now complete on API 28.
- Fixed, was API 37 only: `MaterialButton`s often showed an earlier theme under methods 3 and 4. The
  seven reads do not catch it. Likely cause: AndroidX's `ResourcesCompat` caches color lists by
  theme, and from Android 13 a recreated theme equals the old one. A JVM test (Robolectric, SDK 34)
  showed the stale color and that emptying that cache fixes it.
- CoGo's cost: emptying it takes reflection on a private AndroidX field.

Round 3 (2a84011): API 37, 32 screenshots under methods 3 and 4, no stale button. API 28 and 30,
method 3 rerun: all reads pass and screenshots match.

Robolectric passed methods 1-3, so it is no evidence here.

## Findings

- Compose and the editor take colors as plain values; only XML resources need the override.
- Material's table writer is package-private and broke a second theme change here, hence our own.
- Putting our package ahead of the app's crashes layout inflation (string lookups go by position).
- `quickbuild/runtime/.../LegacyResourceSwap.java` says the last-added package wins. The AOSP source
  says otherwise for equal configs. Not reproduced on a device.

## Cost if method 3 holds

- Hidden API on 28-29 (`ApkAssets`, `setApkAssets`); needs HiddenApiBypass, which CoGo already uses.
- Every activity applies the table before inflating, then is recreated on a change.
- Colors only. Fonts, images and sounds need their own route.
- Colors written as literals in XML or code are not reached.
