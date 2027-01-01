# 0020. The Kotlin compiler sits behind two interfaces, in a module of its own

- **Status:** Proposed
- **Date:** 2026-12-19
- **Deciders:** Code On The Go team

## Context

The Kotlin LSP's compiler (`kt-android-stripped.jar`, the Analysis API with its IntelliJ core, plus ktfmt) is one of the largest things in the debug APK, and most users never open a Kotlin file. ADFA-5010 already starts the compiler only for projects that have Kotlin sources. ADFA-7712 goes further: ship the compiler in `assets-<arch>.zip` and load it on demand through its own class loader, so a smaller APK installs faster and a user without Kotlin never pays for it.

A class loader can only be put in front of code that nothing else names. Before this change `:lsp:kotlin` was one module: the app's `LspHandler`, the editor's action menu, `EditorActionsMenu`'s `ActionData` key, the snippet handler, the refactoring bottom sheet (a `Fragment` Android recreates by class name, ADR 0013) and the `@Subscribe` methods EventBus finds by reflection all reached classes that also held compiler types. Any of them loading first would pull the compiler into the app's class loader.

## Decision

**The Kotlin LSP is two modules.** `:lsp:kotlin-shim` holds everything the app, the editor, Android and the action menu touch: `KotlinLanguageServer`, `CompilerSession`, the code actions and their `prepare`/`postExec`, the refactoring plans and their UI, snippets and settings. It has no compiler, IntelliJ or ktfmt class on its classpath. `:lsp:kotlin` holds everything that needs them. Packages do not change; one package spans both modules.

**The shim reaches the compiler only through two interfaces.**

- `KotlinPayload`, one per process: `createBackend(...)`, `format(...)`, and the two lookups Add import and Null safety make on a diagnostic's own environment (below).
- `KotlinBackend`, one per project compiler: one method per request, file event and code action the server or an action used to make on `Compiler` or a compilation environment. Each returns the same fallback the old code returned when no environment covers the file.

`KotlinLanguageServer(payload)` takes the payload in its constructor. `LspHandler` passes `KotlinPayloadSource.payload()`: `KotlinPayloadImpl` itself in release, profileable and instrumentation builds, the class-loaded one in debug builds (below). Neither interface may name a compiler type, and `verifyNoKotlinCompiler` (wired into the shim's `check` and `preBuild`) fails the build if `:subprojects:kotlin-analysis-api`, a `kotlin-compiler*` artifact, ktfmt or google-java-format (the Maven artifact or the `build-deps` project) reaches the compile or runtime classpath of any of the shim's variants.

**What is resident, and why.** A class stays in the shim if something outside the Kotlin LSP names it, if Android or EventBus creates it by name, or if the action menu needs it before any compiler exists:

- `InlineVariableSheet` and its content: Android recreates a `Fragment` by class name after rotation or a font-scale change, through the app's class loader.
- The nine actions, their base class and `KotlinCodeActionsMenu`: the menu calls `prepare` on every cursor move. Only `execAction` touches the compiler, and it does so through the backend.
- `KotlinLanguageServer` and `CompilerSession`: the server's `@Subscribe` methods and the lazy session (ADFA-5010) must exist before any project is known to have Kotlin.
- The plan types (`ExtractionPlan`, `InlineVariablePlan` and the rest): they are what crosses the interface. ADR 0013's plain-data plan boundary is what makes this split possible; the sheet already held no PSI.

**Add import and Null safety go through the payload, not the backend.** Their diagnostic carries the environment that produced it (`KotlinDiagnosticExtra.env`, typed `Any` in the shim). Today they use that environment directly, so they work while a session rebuilds and a different backend is current. Routing them through `KotlinPayload.importCandidates(env, ...)` and `nullSafetyVariants(env, ...)` keeps that. The cast back to the compiler's environment type happens in `KotlinPayloadImpl` and nowhere else.

### Debug builds load the compiler from the assets zip (ADFA-7712)

Debug builds link only the shim. On the first Kotlin project they load `:lsp:kotlin`, the stripped compiler and ktfmt through one `DexClassLoader` whose parent is the app's class loader. Release, profileable and instrumentation builds keep linking `:lsp:kotlin`, by decision (ADFA-7712). Release and instrumentation carry their assets inside the APK, so the payload would ride there too and save nothing. Profileable exists to profile release's code, so it stays like release. Moving release or profileable would also need keep rules: R8 would drop app classes that only the loaded code uses.

**Two parts, because they change at different rates.**

- The **stable part**, `kotlin-payload-stable-<key>.jar`, is the stripped compiler and ktfmt, dexed by D8. It takes about a minute to dex and changes only when one of them is bumped, so it is an entry of `assets-<arch>.zip`, built by `:app:assembleV8Assets`/`assembleV7Assets` and never by `assembleV8Debug`.
- The **volatile part** is `:lsp:kotlin` plus whatever of its runtime classpath the app does not already have. It changes with every commit, so it ships in the debug APK under `assets/data/common/kotlin-payload/`, with the two keys.

**The keys decide whether a copy fits.** The stable key is the first 16 hex characters of a SHA-256 over the content of the stable inputs, the D8 version, the desugar configuration, the compileSdk level of the `android.jar` D8 desugars against (its level, not its bytes, so a developer on another platform revision keeps CI's key) and the D8 arguments; a jar counts by its entries' names and uncompressed bytes, not its file name or compression, so a relocated Gradle cache or another zlib does not change it. The volatile key is the hash of the built volatile jar itself, because its dex also depends on the app's classpath. The device keeps only the two files whose names carry the current keys under `files/kotlin-payload/`, read-only, and deletes every other copy before loading.

**Where the stable part comes from.** A copy in Download named for the current key wins (for a developer pushing one with adb); otherwise the entry in the assets zip. A zip with a stable part under another key reports a mismatch, which means the zip is older or newer than the app.

**Retry rule.** A missing file, a mismatched key or a failed copy is not remembered: the user copies the right zip and reopens the project, with no restart. Once a class loader exists, its outcome is final for the process: a load or linkage failure discards the installed files, reports to Sentry and shows one "Restart the app" banner, and never builds a second loader. Backends already built return their fallbacks from then on, since their loader's files are gone; only `close` still reaches them. Each kind of problem shows its banner once per process.

**The build checks the split.** `verifyKotlinPayload<Variant>` fails on a class in two of the stable part, the volatile part and the app, on a missing plugin XML, service file or entry point, and on a reference the volatile dex makes that neither the app nor the stable part satisfies (D8's TraceReferences). `traceKotlinPayloadReferences<Variant>`, run by hand, traces both dexed parts against the app's class jars and then looks up what is still missing in the built APK's dex, which covers the desugared library (`j$`); it fails on a missing class or member in the app's own packages or `j$`. TraceReferences reads only class files from its targets, so the APK cannot be one.

**Rollout.** A change to the stable key needs a new assets zip: run `generate_assets.yml`, as for any other asset in it. A debug APK built before the new zip is published reports a mismatch until the user downloads it. Building either part needs build-tools 36.0.0 (D8, zipalign), which flox/base and the CI workflows install.

## Consequences

**Positive**

- The compiler can move behind a class loader (ADFA-7712 PR C) by changing what `LspHandler` passes, with no other edit to the shim.
- The build, not a reviewer, catches a compiler type creeping into always-loaded code.
- The interface is the full list of what the IDE asks of the Kotlin compiler, which a reader previously had to collect from a dozen files.

**Negative**

- `KotlinDiagnosticExtra.env` is `Any`. A wrong cast fails at run time with a `ClassCastException`, not at compile time. Both casts are in `KotlinPayloadImpl`, and `KotlinPayloadImplTest` covers them.
- Every new request or code action that needs the compiler adds a method to `KotlinBackend` and an implementation in `KotlinBackendImpl`.
- Code in one package now spans two modules, so `internal` no longer reaches across it. `containsKotlinSource` and `isPlainIdentifier` became public only so tests that stay in `:lsp:kotlin` can call them.
- A debug build needs the assets zip whose stable key matches it; without it Kotlin analysis and Format Code do nothing, and a banner says which zip to fetch.
- Two class loaders hold Kotlin LSP classes in a debug build, so a shim class named by the loaded part must not be duplicated there. `verifyKotlinPayload` fails the build if it is.
- Debug and release load Kotlin differently for good: a bug in class loading or in the payload's packaging shows only in debug, and one in R8's keep rules for the compiler only in release and profileable. QA has to cover Kotlin in both.
- ADR 0013 still holds, but "the owning LSP module" for the Kotlin refactoring UI is now `:lsp:kotlin-shim`.

## Alternatives considered

- **Load the whole of `:lsp:kotlin` through the class loader** - rejected: Android recreates `InlineVariableSheet` through the app's class loader and would not find it, and the editor names `KotlinLanguageServer` directly.
- **A ServiceLoader or Koin binding instead of a constructor argument** - rejected: it adds a lookup mechanism for exactly one implementation, and still needs the two interfaces.
- **Load the payload in release, profileable and instrumentation builds too (ADFA-7712 PR D)** - rejected: release and instrumentation carry their assets in the APK, so the payload would save nothing there, and release and profileable would need keep rules generated from the loaded code and a check after R8. Revisit if the instrumented tests move to the instrumentation build (ADFA-7744) and should exercise the debug path.
- **Make the compiler optional as a CoGo plugin** - deferred: a plugin's `LanguageServerDefinition` starts an external stdio process, while the Kotlin LSP runs in-process and drives editor actions and a `Fragment` directly. A plugin carrying `:lsp:kotlin` would need a way to supply a `KotlinPayload`, which this split now makes possible.

## Related

- [ADR 0013](0013-refactoring-ui-lives-in-the-owning-lsp-module.md) - the plain-data plan boundary this split relies on.
- [ADR 0015](0015-one-pinned-ktfile-per-analysis.md) - unchanged; pinning happens behind `KotlinBackend`.
- [ADR 0016](0016-quick-build-compiles-outside-gradle.md) - another case of keeping a Kotlin compiler out of the APK.
