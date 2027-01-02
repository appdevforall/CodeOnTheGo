# The Quick Build pipeline, step by step

For anyone who knows which step of a Quick Build is misbehaving and needs the file that implements it. The [README](../README.md) has the summary, the terms and the one diagram; this page is the class-level map behind it, in pipeline order.

Every claim here was checked against the source on this branch. Where a class name, a callback name or a location differs from an older writeup, this page is the one that matches the code.

## The eight steps

| #   | Step                             | Module                                              | Open first                                                   |
| --- | -------------------------------- | --------------------------------------------------- | ------------------------------------------------------------ |
| 1   | Proxy app build                  | `:gradle-plugin`, inside the project's Gradle build | [QuickBuildPlugin.kt](../../gradle-plugin/src/main/java/org/appdevforall/codeonthego/gradle/QuickBuildPlugin.kt) |
| 2   | Session control and provisioning | `:quickbuild:core` `service/` + `:app` adapters     | [QuickBuildSessionManager.kt](../core/src/main/java/org/appdevforall/cotg/quickbuild/service/session/QuickBuildSessionManager.kt) |
| 3   | Watch and normalize              | `:quickbuild:core` `data/` + `domain/`              | [AndroidProjectWatcher.kt](../core/src/main/java/org/appdevforall/cotg/quickbuild/data/AndroidProjectWatcher.kt) |
| 4   | Live reload orchestration        | `:quickbuild:core` `domain/` + `service/`           | [LiveReloadOrchestrator.kt](../core/src/main/java/org/appdevforall/cotg/quickbuild/domain/reload/LiveReloadOrchestrator.kt) |
| 5   | Compile daemon                   | `:quickbuild:daemon`, a separate JVM child process  | [DaemonService.kt](../daemon/src/main/kotlin/org/appdevforall/cotg/quickbuild/daemon/DaemonService.kt) |
| 6   | Deploy and reload                | `:quickbuild:runtime`, inside the proxy app         | [QuickBuildRuntime.java](../runtime/src/main/java/org/appdevforall/codeonthego/quickbuild/runtime/QuickBuildRuntime.java) |
| 7   | Proxy app rebuild and recovery   | reducer recovery states + session control           | [ProxyAppBuildRunner.kt](../core/src/main/java/org/appdevforall/cotg/quickbuild/service/provision/ProxyAppBuildRunner.kt) |
| 8   | Observability                    | `domain/QuickBuildMetricsSink` port + `:app` sinks  | [CompositeQuickBuildMetricsSink.kt](../../app/src/main/java/org/appdevforall/codeonthego/quickbuild/CompositeQuickBuildMetricsSink.kt) |

Steps 1, 2 and 7 run once per baseline. Steps 3-6 are the per-save loop. Step 8 watches all of them.

## The four processes, and every hop between them

Quick Build spans four processes, and each boundary is a different transport: Gradle over the tooling API, the compile daemon over line-delimited JSON on stdin/stdout, the proxy app over uid-checked binder AIDL. Arrows prefixed **[cross-process]** leave CoGo; self-messages are work inside CoGo. Steps 1-6 happen once per baseline, the loop repeats per save.

```mermaid
sequenceDiagram
    autonumber
    actor Dev as You
    participant CoGo as CoGo process
    participant Daemon as Compile daemon process
    participant App as Proxy app process
    participant Gradle as Gradle process

    Note over CoGo,Gradle: Once per baseline - prebuild at project open, then the first tap provisions
    CoGo->>Gradle: [cross-process, tooling API] proxy app build (assemble + QuickBuildProxyAppReportTask)
    Gradle-->>CoGo: [cross-process] setup.json -> ProxyAppInfo
    CoGo->>CoGo: ProxyAppInstaller - install unless the APK sha256 matches the installed one
    CoGo->>Daemon: [cross-process, spawn + stdin JSON] configure (classpath, aapt2, d8.jar, android.jar)
    Daemon-->>CoGo: [cross-process, stdout JSON] ok + scratchFsType
    CoGo->>App: [cross-process, launch intent] ProxyAppLauncher (a tap only, a rebuild stays in the editor)
    App->>CoGo: [cross-process, binder] IQuickBuildHost.connect(target, packageName, runningGeneration)

    Note over Dev,Gradle: Per save - the warm loop
    Dev->>CoGo: file write (editor save, git pull, Termux script)
    CoGo->>CoGo: AndroidProjectWatcher - FileObserver + mtime poll, debounced into one batch
    CoGo->>CoGo: WatcherBatchReconciler -> ChangedFiles.Known
    CoGo->>CoGo: ChangeClassifier -> BuildRoute
    alt live-reload route (CodeOnly, ResourcesOnly, CodeAndResources, AssetsOnly)
        CoGo->>Daemon: [cross-process, stdin JSON] compile(allSources, changed, removed)
        Daemon->>Daemon: IncrementalCompiler (Kotlin Build Tools API), then JavaCompileStep (javac)
        Daemon-->>CoGo: [cross-process, stdout JSON] classesDir + classesChanged + timings
        CoGo->>Daemon: [cross-process, stdin JSON] dex(classesDirs)
        Daemon->>Daemon: FinalStripper, then DexTool (d8 through its own URLClassLoader)
        Daemon-->>CoGo: [cross-process, stdout JSON] classes.dex
        opt resources changed
            CoGo->>Daemon: [cross-process, stdin JSON] relink(resDirs, manifest, stable ids)
            Daemon-->>CoGo: [cross-process, stdout JSON] the relinked resource apk
        end
        CoGo->>CoGo: GenerationTracker allocates gen N, DeployPolicy picks Recreate or Restart
        CoGo->>App: [cross-process, binder + fds] IQuickBuildTarget.onPayload(gen N, dex, resources, assets, metadata)
        App->>App: PayloadPersistence write, PayloadStore.apply, ResourceStore.applyTable
        App->>App: ActivityTracker.topActivity().recreate() - or exit, for a Restart deploy
        App->>CoGo: [cross-process, binder] IQuickBuildHost.reportReloaded(gen N, reloadMillis)
    else compile error - no payload is produced
        CoGo->>App: [cross-process, binder] IQuickBuildTarget.onBuildStatus(build_failed)
        App->>App: StatusOverlay banner, the app keeps running the last good generation
    else FullGradleBuild route - the only fallback
        CoGo->>Daemon: [cross-process, stdin JSON] shutdown, before Gradle starts
        CoGo->>Gradle: [cross-process, tooling API] proxy app rebuild
        Gradle-->>CoGo: [cross-process] a fresh baseline, reinstall if the APK changed, then configure again
    end
```

A generation is allocated only after compile and dex succeed, which is why a compile error burns none. The daemon is shut down before a rebuild deliberately: Gradle's peak and a warm daemon should not share a low-spec device's memory, and the daemon's incremental state is stale after a rebuild anyway.

### The same loop, at the component level inside CoGo

The diagram above collapses CoGo into a single box. Here is the same one-save loop as the hops *between* `:quickbuild:core`'s own components - the watcher, the session manager, the classifier, the orchestrator and the deploy channel - tracing the hot-swap happy path with the compile-error and FullGradleBuild branches inline.

```mermaid
sequenceDiagram
    autonumber
    actor Dev as User / Editor
    participant W as FileWatcher<br/>(data)
    participant S as Session mgr<br/>(service/session)
    participant C as Classifier<br/>(domain/classify)
    participant O as Orchestrator<br/>(domain/reload)
    participant D as Compile daemon<br/>(child JVM)
    participant Ch as DeployChannel<br/>(service/deploy)
    participant App as Proxy app<br/>(runtime)

    Dev->>W: file write (save, git pull, Termux)
    Note over W: FileObserver + mtime poll,<br/>debounced into one batch
    W->>S: onWatcherBatch(raw batch)
    Note over S: WatcherBatchReconciler splits<br/>modified vs removed -> ChangedFiles
    S->>O: onFilesChanged(ChangedFiles)
    Note over O: union onto pending set,<br/>start only if none in flight
    O->>C: classify(pending)

    alt live-reload route (CodeOnly / ResourcesOnly / CodeAndResources / AssetsOnly)
        C-->>O: BuildRoute (live-reload)
        O->>S: BuildStarted, executor.execute(request)
        opt resources changed
            S->>D: relink(resDirs, manifest, --stable-ids, namespace)
            Note over D: Aapt2Link, then RClassGenerator<br/>regenerates the R the compile reads
            D-->>S: relinked resource apk
        end
        S->>D: compile(allSources, changed, removed)
        Note over D: IncrementalCompiler (Kotlin BTA),<br/>then JavaCompileStep (javac)
        D-->>S: classesDir + classesChanged
        S->>D: dex(classesDirs)
        Note over D: FinalStripper -> DexTool (d8)
        D-->>S: classes.dex
        Note over S: GenerationTracker.next() -> gen N<br/>(allocated ONLY after compile+dex succeed)
        Note over S: DeployPolicy.decide()<br/>keys on the app's declared components,<br/>not on what this build recompiled<br/>-> Recreate (hot swap)
        S->>Ch: deploy(gen N, dex, arsc?, assets?, meta)
        Note over Ch: subscribe to reports BEFORE the<br/>oneway call, open payloads as read-only fds
        Ch->>App: onPayload(gen N, dexFd, arscFd, assetsFd, meta)
        Note over App: accept only if strictly newer,<br/>persist -> apply -> recreate top activity
        App-->>Ch: reportReloaded(gen N, reloadMillis)
        Ch-->>S: DeployResult.Reloaded
        S-->>Dev: status: deployed gen N

    else compile error (no payload produced)
        C-->>O: BuildRoute (live-reload)
        O->>S: executor.execute(...)
        S->>D: compile(...)
        D-->>S: diagnostics (error)
        Note over S: no generation burned,<br/>app keeps last good gen
        S->>Ch: notifyBuildStatus(build_failed)
        Ch->>App: onBuildStatus(build_failed)
        Note over App: StatusOverlay banner

    else FullGradleBuild route (rebaseline)
        C-->>O: BuildRoute.FullGradleBuild(reason)
        O->>S: InvalidationRequired(reason)
        Note over S,App: session owns Gradle - daemon shut down first,<br/>proxy app rebuilt + reinstalled, baseline reset
    end
```

Two divergences worth holding onto: a **compile error burns no generation** - the app keeps its last good code and shows a status banner - and a **`FullGradleBuild` route rebaselines** via Gradle (daemon down, proxy app rebuilt and reinstalled). A `Restart` deploy (a service/provider/custom-`Application` class was recompiled) is the happy path with one change: the proxy app persists the payload, acks, exits, and the relaunched process boots that generation.

## Step 1: Proxy app build (`:gradle-plugin`)

Turns the user's project into an installable proxy app whose manifest names never change, with all user code moved into a swappable payload dex.

```mermaid
flowchart TB
    gradleExt["Gradle + AGP<br/><i>merged manifest, variant classpath, stable ids</i>"]:::ext
    sources["User project<br/><i>sources, resources, manifest, deps</i>"]:::ext
    runtimeAar["quickbuild:runtime AAR<br/><i>compiled into the proxy app</i>"]:::ext
    provisioner["CoGo session control (step 2)<br/><i>decides when it runs, reads the outputs</i>"]:::ext

    subgraph plugin ["QuickBuildPlugin - generates the proxy app, once per baseline"]
        entry["Wire into the variant<br/><i>(QuickBuildPlugin) also detects Compose</i>"]
        manifest["Transform the manifest<br/><i>(QuickBuildManifestTransformer) rejects android:process</i>"]
        proxygen["Generate proxy sources<br/><i>(ProxySourceGenerator) one proxy per component</i>"]
        dextask["Build the payload dex<br/><i>(QuickBuildPayloadDexTask) bakes the gen-0 baseline</i>"]
        json[("setup.json<br/><i>(QuickBuildProxyAppReportTask) the CoGo handshake</i>")]
    end

    gradleExt -- "merged manifest" --> manifest
    sources -- "user sources" --> dextask
    manifest -- "proxied manifest" --> proxygen
    proxygen -- "proxy sources" --> dextask
    runtimeAar -- "runtime classes" --> dextask
    entry --> manifest
    entry --> json
    dextask -- "proxy app APK<br/>(libraries + resources + gen-0,<br/>NO loose user classes)" --> provisioner
    json -- "setup.json" --> provisioner

    classDef ext stroke-dasharray: 6 4,stroke-width:1.5px
```

- Applied by `AndroidIDEGradlePlugin` when the `PROPERTY_QUICK_BUILD_ENABLED` property is set and the module applies `com.android.application`, and only to **debuggable application variants** (`variant.debuggable`, read in `onVariants`).
- Fails the build immediately if `-Pcotg.quickbuild.runtimeAar` is missing or does not point at a file. The runtime AAR is added to the variant's **runtime** configuration only, never the compile classpath.
- Compose is detected in `finalizeDsl`, from either `buildFeatures.compose` or the `org.jetbrains.kotlin.plugin.compose` plugin, and reported to the daemon through `setup.json`.

Five `DefaultTask` classes, all in one file, [QuickBuildTasks.kt](../../gradle-plugin/src/main/java/org/appdevforall/codeonthego/gradle/quickbuild/QuickBuildTasks.kt):

| Task                             | What it produces                                             |
| -------------------------------- | ------------------------------------------------------------ |
| `QuickBuildGenerateSourcesTask`  | transforms AGP's `MERGED_MANIFEST` in place, and emits the proxy `.java` sources and the `manifest-info.json` intermediate (read by the later tasks, not shipped in the APK) from that one input |
| `QuickBuildPayloadTransformTask` | diverts every PROJECT-scope class out of the APK's classes pipeline into `payload-classes/`, handing the pipeline back a jar carrying only the R classes |
| `QuickBuildPayloadDexTask`       | javac's the proxy sources, then dexes proxies plus diverted classes into `assets/quickbuild/gen-0.dex` |
| `QuickBuildBaselineGenerationTask` | writes `assets/quickbuild/baseline-generation.txt`, the generation the host allocated for this baseline (`-Pcotg.quickbuild.baselineGeneration`; unset stamps 0). Its own task so the per-provision stamp never invalidates the dex work |
| `QuickBuildProxyAppReportTask`   | writes `build/quickbuild/<variant>/setup.json`, the handshake CoGo reads; wired as `finalizedBy` on `assemble<Variant>`. Variant-scoped because a flavored project registers one report task per debuggable variant, and CoGo runs `assemble<SelectedVariant>` and reads that variant's report |

Manifest and proxy-source detail, if the symptom is a wrong or missing proxy:

- [QuickBuildManifestTransformer](../../gradle-plugin/src/main/java/org/appdevforall/codeonthego/gradle/quickbuild/QuickBuildManifestTransformer.kt) names proxies `Proxy<N><Type>` (`proxySimpleName`), **fails the build** on any `android:process` and on a provider with `android:multiprocess="true"`, neutralizes `android:backupAgent`, and keeps everything else the merged manifest said.
- [ComponentProxiabilityResolver](../../gradle-plugin/src/main/java/org/appdevforall/codeonthego/gradle/quickbuild/ComponentProxiabilityResolver.kt) is the single authority on whether a component gets a proxy: a name list first, then the class file's `ACC_FINAL` flag read off the variant's dependency artifacts. A class it cannot find is assumed project-owned and proxiable.
- [ProxySourceGenerator](../../gradle-plugin/src/main/java/org/appdevforall/codeonthego/gradle/quickbuild/ProxySourceGenerator.kt) emits a subclass, not a delegate. Activity proxies add the `getClassLoader()` override; services, receivers and providers are empty; the Application entry gets no proxy at all.
- The payload dex's min API is the variant's real `minSdk`, the level AGP desugars the APK's libraries at, and d8 gets the compile classpath. Below API 24 that desugaring turns a library interface's default methods abstract, so a payload class implementing one needs the forwarding methods only a matching dex step writes; dexing at a higher level crashed such apps with `AbstractMethodError` on every save (ADFA-5425).

## Step 2: Session control and provisioning (`:quickbuild:core` `service/` + `:app`)

Owns the session lifecycle. A pure reducer decides transitions; the manager executes their effects.

[`SessionReducer`](../core/src/main/java/org/appdevforall/cotg/quickbuild/domain/session/SessionReducer.kt) is total - an unhandled (state, event) pair keeps the state and emits no effects - and [`QuickBuildSessionManager`](../core/src/main/java/org/appdevforall/cotg/quickbuild/service/session/QuickBuildSessionManager.kt) runs the effects on one single-threaded dispatcher. Edge labels read `event / effect`; `Ready` and `Deployed` share one reducer branch, so they answer the same events.

```mermaid
stateDiagram-v2
    [*] --> Idle
    Idle --> Prebuilding: PrebuildRequested / StartProxyAppPrebuild
    Idle --> Provisioning: QuickBuildTapped / StartProvisioning
    Prebuilding --> Prebuilding: QuickBuildTapped, sets tapQueued
    Prebuilding --> Provisioning: PrebuildFinished with tapQueued / StartProvisioning
    Prebuilding --> Idle: PrebuildFinished without a queued tap, or CancelRequested (tap queued only) / CancelProxyAppBuild
    Provisioning --> Ready: ProvisioningSucceeded / StartWarmCompile, plus SwitchToProxyApp if a tap asked
    Provisioning --> Idle: ProvisioningFailed / SurfaceProvisioningError, sets lastStartFailed
    Provisioning --> Idle: CancelRequested / CancelProxyAppBuild + TeardownSession
    Provisioning --> Invalidated: ProxyAppRebuildInstallNotConfirmed or ProxyAppRebuildDeferred, parks awaitingRetry
    Ready --> Building: BuildStarted
    Ready --> Building: WarmCompileStarted, sets warmingCompiler
    Deployed --> Building: BuildStarted
    Building --> Deployed: BuildSucceeded / SwitchToProxyApp if the tap asked
    Building --> Ready: BuildFailed, records lastFailure
    Building --> Ready: WarmCompileFinished, or CancelRequested (non-warm build only) / CancelLiveReload
    Ready --> Invalidated: InvalidationDetected / RunProxyAppRebuild
    Building --> Invalidated: InvalidationDetected / RunProxyAppRebuild
    Deployed --> Invalidated: InvalidationDetected / RunProxyAppRebuild
    Degraded --> Invalidated: InvalidationDetected / RunProxyAppRebuild
    Invalidated --> Invalidated: QuickBuildTapped or HostForegrounded while awaitingRetry / RunProxyAppRebuild
    Invalidated --> Provisioning: ProxyAppRebuildStarted, carrying installAutoRetries
    Ready --> Degraded: DaemonDied / RespawnDaemon
    Building --> Degraded: DaemonDied / RespawnDaemon
    Deployed --> Degraded: DaemonDied / RespawnDaemon
    Degraded --> Ready: DaemonRespawned

    note right of Ready
        A compile error is not a state change: Building goes
        back to Ready at the SAME generation with lastFailure
        set. That is never-stale in the state machine.
        A ProxyAppCrashed from Ready or Deployed lands the
        same way; during a non-warm Building it is dropped
        (the imminent deploy supersedes the crashed code), and
        during a warm compile it is carried as pendingCrash
        until WarmCompileFinished surfaces it.
    end note
    note right of Invalidated
        HostForegrounded auto-retries an unconfirmed reinstall
        up to MAX_INSTALL_AUTO_RETRIES (2); after that only an
        explicit tap retries, and the tap resets the budget.
        SessionRestartRequested, from any state but Idle, goes
        to Idle / TeardownSession - not drawn, it is universal.
    end note
    note left of Idle
        Idle.lastStartFailed keeps the ERROR tone on the bolt
        after a failed start. FileSaved or a teardown clears it
        without retrying (a retry stays a tap); a prebuild
        carries it through Prebuilding uncleared.
    end note
```

What each recovery state carries, the nine `InvalidationReason` values and the retry budget: [step 7](#step-7-proxy-app-rebuild-and-recovery-reducer-states--session-control).

```mermaid
flowchart TB
    ui["Editor toolbar<br/><i>(QuickBuildAction) lightning tap starts/stops</i>"]:::ext
    buildExt["Proxy app build (step 1)<br/><i>proxy app APK + setup.json</i>"]:::ext
    pkginst["Android PackageInstaller<br/><i>may require a user confirm dialog</i>"]:::ext
    proxyapp["Proxy app process"]:::ext
    daemonExt["quickbuild:daemon process (step 5)"]:::ext

    subgraph mgr ["Session control - turns reducer decisions into real work"]
        reducer["Decide state transitions<br/><i>(SessionReducer) pure; off-ramps Invalidated/Degraded</i>"]
        manager["Dispatch reducer effects<br/><i>(QuickBuildSessionManager) owns the live session</i>"]
        factory["Assemble the live session<br/><i>(LiveSessionFactory) wires executor + orchestrator + watcher</i>"]
        prov["Run the proxy app build<br/><i>(GradleQuickBuildProvisioner) returns ProxyAppInfo</i>"]
        scratch["Manage the scratch tree<br/><i>(QuickBuildScratch) app-private f2fs; free-space guard</i>"]
        clobber["Check the installed slot<br/><i>(QuickBuildClobberCheck) refuses foreign signatures</i>"]
        installer["Install the proxy app<br/><i>(ProxyAppInstaller) fail-fast if no dialog can show</i>"]
        launcher["Launch the proxy app<br/><i>(ProxyAppLauncher) fires the launcher proxy activity</i>"]
        conns["Track live AIDL sessions<br/><i>(ProxyAppConnections) keyed by package + uid</i>"]
        daemonCtl["Own the daemon lifecycle<br/><i>(QuickBuildDaemonController) spawn, epoch, respawn, shrink</i>"]
        warm["Fire the warm compile<br/><i>(LiveReloadOrchestrator) deploys nothing, lowest priority</i>"]
    end

    ui -- "start/stop tap" --> manager
    manager <-- "events / effects" --> reducer
    manager --> prov
    prov -- "build invocation" --> buildExt
    buildExt -- "APK + setup.json" --> prov
    manager --> scratch
    prov --> factory
    prov --> clobber
    clobber --> installer
    installer -- "install session" --> pkginst
    pkginst -- "SUCCESS / PENDING_USER_ACTION /<br/>ABORTED / FAILURE" --> installer
    manager --> launcher
    launcher -- "launch intent" --> proxyapp
    proxyapp -- "outbound AIDL bind" --> conns
    manager --> daemonCtl
    daemonCtl -- "configure request" --> daemonExt
    manager --> warm

    classDef ext stroke-dasharray: 6 4,stroke-width:1.5px
```

- [SessionReducer](../core/src/main/java/org/appdevforall/cotg/quickbuild/domain/session/SessionReducer.kt) is **total** - an unknown (state, event) pair keeps the current state and produces no effects, so a late or duplicate event cannot corrupt a session.
- [QuickBuildSessionManager](../core/src/main/java/org/appdevforall/cotg/quickbuild/service/session/QuickBuildSessionManager.kt) holds the reducer and the live session. Everything stateful runs on one dispatcher, which **must** be single-threaded; effects are `launch`ed rather than run inline so a dispatch never re-enters itself.
- The eight states (`Idle`, `Prebuilding`, `Provisioning`, `Ready`, `Building`, `Deployed`, `Invalidated`, `Degraded`) and the three `SessionFailure` kinds (`CompileError`, `DeployError`, `ProxyAppCrash`) live in [QuickBuildSessionState.kt](../core/src/main/java/org/appdevforall/cotg/quickbuild/domain/session/QuickBuildSessionState.kt), alongside every `SessionEvent`.

Who starts what:

| Trigger                  | Path                                                         |
| ------------------------ | ------------------------------------------------------------ |
| project open             | `ProjectHandlerActivity` calls `QuickBuildSessionManager.prebuild()` -> `SessionEvent.PrebuildRequested` -> `SessionEffect.StartProxyAppPrebuild` |
| lightning-bolt tap       | [QuickBuildAction](../../app/src/main/java/org/appdevforall/codeonthego/actions/build/QuickBuildAction.kt) -> `QuickBuildTapped` / `CancelRequested` |
| build finished elsewhere | a completed Standard Run build raises `InvalidationDetected(EXTERNAL_FULL_BUILD)`, which refreshes a live baseline (step 7) |

Provisioning, in the order it happens. [ProxyAppBuildRunner](../core/src/main/java/org/appdevforall/cotg/quickbuild/service/provision/ProxyAppBuildRunner.kt) runs the build -> install -> launch as a stateless verdict; the daemon is torn down before Gradle so the two never share a low-spec device's memory:

```mermaid
flowchart TB
    trig["Provision trigger<br/><i>first tap, or Invalidated rebuild</i>"]:::ext
    gradle["Gradle proxy app build (step 1)<br/><i>APK + setup.json</i>"]:::ext
    pkg["Android PackageInstaller"]:::ext
    daemonE["Compile daemon"]:::ext
    proxyE["Proxy app process"]:::ext

    subgraph prov["ProxyAppBuildRunner (stateless)"]
        disk{"free space ok?<br/><i>(QuickBuildScratch)</i>"}
        down["shut daemon DOWN first<br/><i>(free memory for Gradle peak)</i>"]
        build["provisioner.provision / rebuildProxyApp<br/><i>-> ProxyAppInfo from setup.json</i>"]
        clob["QuickBuildClobberCheck<br/><i>installed appComponentFactory -> refuse foreign / confirm clobber</i>"]
        inst["ProxyAppInstaller.ensureInstalled"]
        skip{"installed APK sha256<br/>== candidate?"}
        wait["await PackageInstaller broadcast<br/><i>SUCCESS / PENDING_USER_ACTION / ABORTED / FAILURE</i>"]
        sess["beginSession(uid); daemonController.start(config)"]
        launch["ProxyAppLauncher: fire launcher proxy activity"]
    end

    ok["ProvisionResult.Succeeded<br/><i>(session assembled, inert)</i>"]:::out
    park["InstallNotConfirmed / Failed / Superseded"]:::out

    trig --> disk
    disk -- "short" --> park
    disk -- "ok" --> down --> build
    build --> gradle
    gradle --> clob --> inst --> skip
    skip -- "match" --> sess
    skip -- "differ" --> wait
    wait --> pkg
    wait -- "confirmed" --> sess
    wait -- "unconfirmed" --> park
    sess --> daemonE
    sess --> launch --> proxyE
    launch --> ok
    proxyE -. "binds back (connect, step 6)" .-> ok

    classDef ext stroke-dasharray: 6 4,stroke-width:1.5px
    classDef out fill:#eef,stroke-width:1.5px
```

Step 7's rebuild fallback re-enters the same runner through `rebuildProxyApp`.

1. [QuickBuildArtifactStager](../../app/src/main/java/org/appdevforall/codeonthego/quickbuild/QuickBuildArtifactStager.kt) extracts the runtime AAR and the daemon zip from CoGo's APK assets into `<ANDROIDIDE_HOME>/quickbuild/`. The zip leaves out the nine jars the on-device Gradle distribution already carries, the Kotlin compiler among them; the stager reads their names from `dist-linked-jars.txt` and symlinks the distribution's copies in beside the daemon jar, copying instead if the filesystem refuses a symlink. It re-extracts when the installed APK changed, which a stamp file beside the daemon jar records.
2. [GradleQuickBuildProvisioner](../../app/src/main/java/org/appdevforall/codeonthego/quickbuild/GradleQuickBuildProvisioner.kt) runs the proxy app build through CoGo's existing `BuildService.executeTasks`, then parses `setup.json` into [ProxyAppInfo](../core/src/main/java/org/appdevforall/cotg/quickbuild/data/ProxyAppInfo.kt).
3. [QuickBuildScratch](../core/src/main/java/org/appdevforall/cotg/quickbuild/data/QuickBuildScratch.kt) creates `noBackupFilesDir/quickbuild-scratch/<projectKey>/{work,out}` and enforces the free-space floor. It must stay on app-private storage - see the README's "Build Scratch Lives in Faster Private Storage".
4. [QuickBuildClobberCheck](../core/src/main/java/org/appdevforall/cotg/quickbuild/service/provision/QuickBuildClobberCheck.kt) plus [RealIdInstall](../core/src/main/java/org/appdevforall/cotg/quickbuild/domain/reload/RealIdInstall.kt) read the installed package's `android:appComponentFactory` to decide whether the tap clobbers a Standard Run install. Stateless: an install or uninstall outside CoGo cannot leave it stale.
5. [ProxyAppInstaller](../core/src/main/java/org/appdevforall/cotg/quickbuild/service/provision/ProxyAppInstaller.kt) sha256's the built APK against the installed one and **skips the install entirely when the bytes match**. That is what keeps rebuilds free of reinstall prompts. Verdicts arrive as real PackageInstaller broadcasts (`InstallBroadcast`), not uid polling; a failure broadcast with no package name is accepted as ours.
6. [QuickBuildDaemonController](../core/src/main/java/org/appdevforall/cotg/quickbuild/service/session/QuickBuildDaemonController.kt) spawns the daemon and owns the epoch rule. `start` and `shutdown` deliberately do **not** bump the epoch; `markIntentionalTransition` does.
7. [LiveSessionFactory](../core/src/main/java/org/appdevforall/cotg/quickbuild/service/session/LiveSessionFactory.kt) assembles a [LiveSession](../core/src/main/java/org/appdevforall/cotg/quickbuild/service/session/LiveSession.kt), whose `executor` and `annotationImpact` are switchable delegates so a rebuild can move to a new baseline without discarding the orchestrator's pending set.

The proxy app binds back to CoGo on launch; [ProxyAppConnections](../core/src/main/java/org/appdevforall/cotg/quickbuild/service/deploy/ProxyAppConnections.kt) is the registry both the Android-instantiated host service and the session pipeline meet at. [ProxyAppLauncher](../core/src/main/java/org/appdevforall/cotg/quickbuild/service/provision/ProxyAppLauncher.kt) is only the relaunch primitive - a `fun interface` implemented in `:app` - and a null launcher activity is expected for `<activity-alias>` launchers, where the implementation falls back to the default launch intent.

## Step 3: Watch and normalize (`:quickbuild:core` `data/` + `domain/`)

Turns raw filesystem events into one deduped changed-file set per save burst. It decides no routes.

```mermaid
flowchart TB
    editor["CodeOnTheGo<br/><i>editor saves</i>"]:::ext
    git["git"]:::ext
    termux["Termux process"]:::ext
    plugin["Plugin file I/O"]:::ext
    fs["Project folder"]:::ext
    orch["Build orchestration (step 4)<br/><i>the only consumer; it owns the classifier</i>"]:::ext

    subgraph watch ["Watch and normalize - one truthful changed-file set per burst"]
        watcher["Capture file changes<br/><i>(ProjectWatcher port, AndroidProjectWatcher impl) inotify + poll</i>"]
        filter["Drop never-build files<br/><i>(WatchFilter) build outputs, temp files</i>"]
        coalesce["Debounce, then reconcile<br/><i>(ChangeCoalescing, then WatcherBatchReconciler)</i>"]
        shape["Recognize file shapes<br/><i>(ChangeClassifier.hasRecognizedShape) reconcile, not route</i>"]
    end

    editor -- "saved files" --> fs
    git -- "pulled files" --> fs
    termux -- "written files" --> fs
    plugin -- "updated files" --> fs
    fs -- "inotify events + poll" --> watcher
    watcher -- "raw file events" --> filter
    filter -- "filtered file events" --> coalesce
    coalesce <--> shape
    coalesce -- "changed-file batch<br/>(no route decided)" --> orch

    classDef ext stroke-dasharray: 6 4,stroke-width:1.5px
```

- [ProjectWatcher](../core/src/main/java/org/appdevforall/cotg/quickbuild/data/ProjectWatcher.kt) is the port; [AndroidProjectWatcher](../core/src/main/java/org/appdevforall/cotg/quickbuild/data/AndroidProjectWatcher.kt) is the only implementation. It is a hybrid by necessity: `FileObserver` for latency, plus an mtime+size poll sweep because the project sits on FUSE, which drops inotify events under load.
- Triggering is on file change from **any** source - the editor, a Termux script, a plugin write, a `git pull` - never on an editor save event.
- Watched files outside the watched roots (the gradle config files and kin) are covered by the poll only; no inotify watch is registered on their parents.
- [WatchFilter](../core/src/main/java/org/appdevforall/cotg/quickbuild/domain/watch/WatchFilter.kt) drops build intermediates and recognized rename-tool temp names. An unrecognized temp name (`sed`'s `sedXXXXXX`) survives this filter by design and is dropped later.
- [ChangeCoalescing.kt](../core/src/main/java/org/appdevforall/cotg/quickbuild/domain/watch/ChangeCoalescing.kt) holds the `WatchEvent` type and the debounce. Deletions are a separate event kind because a standalone delete fires no create-or-modify event.

**The reconciler does not run inside the watcher.** [WatcherBatchReconciler](../core/src/main/java/org/appdevforall/cotg/quickbuild/domain/watch/WatcherBatchReconciler.kt) is called from `QuickBuildSessionManager.onWatcherBatch`, with `File::isFile` as the existence probe. It re-splits modified against removed:

- a vanished path with a recognized shape becomes a deletion,
- a vanished path without one is dropped as noise, which is what stops a stray temp file from pushing the whole batch to `FullGradleBuild`,
- a path that still exists but cannot be classified stays modified and keeps its Gradle fallback.

`ChangedFiles.Known` versus `Unknown` ([ChangedFiles.kt](../core/src/main/java/org/appdevforall/cotg/quickbuild/domain/ChangedFiles.kt)) is load-bearing: an empty `Known` set means "nothing changed" and must not recompile, while `Unknown` means "we cannot tell" and makes the next build treat every source as dirty. `plus` reconciles per path with the newer batch winning, so modify-then-delete ends up as a removal.

**Two unrelated things are called coalescing.** This step's is the watcher debounce (many events, one batch). Step 4's is the orchestrator's pending set (many batches merged while a build is in flight). If a save seems lost, this step is the wrong place to look unless no build was running.

## Step 4: Live reload orchestration (`:quickbuild:core` `domain/` + `service/`)

The batch arrives, the classifier picks a route, and the live-reload routes are sequenced and run. This is the never-stale contract: a wrong route means stale code.

```mermaid
flowchart TB
    changesIn["Changed-file batch (step 3)<br/><i>truthful, deduped, no route decided</i>"]:::ext
    sessionExt["Session control (steps 2 / 7)<br/><i>only it can run Gradle, so FullGradleBuild goes UP</i>"]:::ext
    daemonExt["quickbuild:daemon (step 5)<br/><i>compile / dex / relink over stdio JSON</i>"]:::ext
    deployExt["Deploy and reload (step 6)"]:::ext
    metricsExt["Observability (step 8)"]:::ext
    scratchExt[("Scratch tree (app-private f2fs)<br/><i>work/ + out/ per project</i>")]:::ext

    subgraph build ["LiveReloadOrchestrator - decides the route, then sequences the build"]
        classifier["Classify the change<br/><i>(ChangeClassifier) the never-stale contract</i>"]
        annot["Judge annotation impact<br/><i>(AnnotationImpact port) kapt/KSP input -> FullGradleBuild</i>"]
        orch["Serialize builds; hold pending<br/><i>one build in flight; results build-id tagged</i>"]
        exec["Run the live reload route<br/><i>(LiveReloadExecutorImpl) route -> daemon ops + deploy</i>"]
        client["Talk to the daemon<br/><i>(DaemonProcessClient) one request in flight</i>"]
        assets["Package changed assets<br/><i>(AssetPackager) staged in the scratch work dir</i>"]
        policy["Decide hot swap vs restart<br/><i>(DeployPolicy) service/provider/Application -> restart,<br/>except the components CoGo injects</i>"]
        deployer["Hand the payload over<br/><i>(PayloadDeployer) hot swap, restart, retry once</i>"]
        gen[("Generation counter<br/><i>(GenerationTracker + FileGenerationStore) monotone</i>")]
        timeline["Stamp host spans<br/><i>(E2eTimelineRecorder) residual = untimed work</i>"]
    end

    changesIn -- "changed-file batch" --> classifier
    annot -- "annotation impact" --> classifier
    classifier -. "FullGradleBuild route:<br/>needs proxy app rebuild" .-> sessionExt
    classifier -- "live reload route + batch" --> orch
    orch -- "one batch, in order" --> exec
    exec -- "compile / dex / relink ops" --> client
    client <--> daemonExt
    exec --> assets
    assets -- "staged asset zip" --> scratchExt
    client -- "changed classes" --> policy
    policy -- "hot swap or restart" --> deployer
    exec --> gen
    deployer -- "payload (gen N+1)<br/>+ metadata (reason, restart)" --> deployExt
    orch --> timeline
    timeline -- "span timings" --> metricsExt

    classDef ext stroke-dasharray: 6 4,stroke-width:1.5px
```

[LiveReloadOrchestrator](../core/src/main/java/org/appdevforall/cotg/quickbuild/domain/reload/LiveReloadOrchestrator.kt) runs the live-reload path only. A `FullGradleBuild` verdict is escalated as `OrchestratorEvent.InvalidationRequired` and never executed here, because session control owns Gradle, the install prompts and the device's single Gradle slot. What it guarantees:

- at most one build in flight; new work never cancels a running compile, it waits and coalesces,
- starting a build **moves** the pending set into it; the set clears only on success and a failed batch is unioned back,
- every result carries its build id, so a superseded build's result is discarded,
- after a failure it rebuilds immediately only if new saves arrived mid-build, since an unchanged batch would fail identically,
- event **order** holds only when the public API and the scope share one single-threaded dispatcher. Wire it that way.

The single-flight scheduler, and the hot-swap-vs-restart decision inside the executed build:

```mermaid
flowchart TB
    ev["onFilesChanged / onLiveReloadRequested /<br/>onWarmCompileRequested"]:::ext
    exec["LiveReloadExecutor<br/><i>runs one build: daemon ops + deploy</i>"]:::ext

    subgraph orch["LiveReloadOrchestrator"]
        pend[("pending set + pendingForced<br/><i>coalesces; never lost</i>")]
        gate{"nothing in flight<br/>AND not mid-rebuild?"}
        route["classifier.classify(pending)"]
        full["FullGradleBuild -><br/>emit InvalidationRequired (once)"]
        start["move pending INTO build;<br/>emit BuildStarted; launch"]
        fin["onBuildFinished(buildId)"]
        superseded{"buildId still current?"}
        tally["recordFailureLocked<br/><i>2 identical pipeline faults -> rebuild</i>"]
    end

    subgraph decide["Deploy decision (inside the executed build)"]
        gen["GenerationTracker.next()<br/><i>persist-before-return; gaps ok, reuse never</i>"]
        pol["DeployPolicy.decide()<br/><i>keys on declared components; the recompiled<br/>set only picks the pre-v2 fallback</i>"]
        rec["Recreate (hot swap)"]:::out
        res["Restart (service/provider/Application<br/>in supertype closure)"]:::out
        reb["RebuildProxyApp (pre-v2 baseline)"]:::out
    end

    ev --> pend --> gate
    gate -- "no" --> pend
    gate -- "yes" --> route
    route -- "FullGradleBuild" --> full
    route -- "live-reload" --> start
    start --> exec
    exec --> gen --> pol
    pol --> rec
    pol --> res
    pol --> reb
    exec --> fin --> superseded
    superseded -- "no (baseline reset raced it)" --> pend
    superseded -- "yes, failed" --> tally
    tally -- "escalate" --> full

    classDef ext stroke-dasharray: 6 4,stroke-width:1.5px
    classDef out fill:#eef,stroke-width:1.5px
```

A repeated *pipeline* fault (not a compile error) escalates to a proxy-app rebuild once (`ESCALATE_AFTER_IDENTICAL_FAILURES = 2`), then the latch stays spent so it cannot loop. `DeployPolicy` ignores the recompiled set entirely - the payload is the whole class set either way - and restarts whenever the app *declares* a service, provider or custom `Application`, excluding the components CoGo injects (see [live-reload-alternatives.md](live-reload-alternatives.md)).

Routing. The classifier picks the cheapest still-correct route from the coalesced set by path shape; the first path that demands a full build wins for the whole set:

```mermaid
flowchart TB
    inp["ChangedFiles<br/><i>coalesced batch (Known or Unknown)</i>"]:::ext
    aimpact["AnnotationImpact<br/><i>KSP/kapt content check (domain/annotations)</i>"]:::ext

    subgraph cls["ChangeClassifier.classify"]
        unk{"Unknown?"}
        empty{"Known set empty?"}
        loop["for each path: kindOf() by shape<br/><i>gradle-config / manifest / code / resource / asset / unsupported</i>"]
        scope{"under fastPathRoots?<br/><i>(app module scope; empty = disabled)</i>"}
        annot{"code changed +<br/>processor input touched?"}
        combine["combine code/resource/asset flags"]
    end

    full["FullGradleBuild(reason)"]:::out
    live["CodeOnly / CodeAndResources /<br/>ResourcesOnly / AssetsOnly / NoOp"]:::out

    inp --> unk
    unk -- "yes + processor active" --> full
    unk -- "yes, no processor" --> live
    unk -- "no" --> empty
    empty -- "yes" --> live
    empty -- "no" --> loop
    loop --> scope
    scope -- "no (other module)" --> full
    scope -- "yes" --> annot
    aimpact --> annot
    annot -- "yes" --> full
    annot -- "no" --> combine
    combine --> live
    loop -. "gradle-config / manifest / unsupported<br/>short-circuit" .-> full

    classDef ext stroke-dasharray: 6 4,stroke-width:1.5px
    classDef out fill:#eef,stroke-width:1.5px
```

- [ChangeClassifier](../core/src/main/java/org/appdevforall/cotg/quickbuild/domain/classify/ChangeClassifier.kt) classifies by **path shape**, not content. Recognition is one private `kindOf()` - literal filenames, `src/`+`res/` and `src/`+`assets/` predicates, and the two hardcoded extensions `.kt` and `.java`. It is not an appendable list.
- The same `kindOf()` backs the public `hasRecognizedShape`, which step 3's reconciler uses. Changing one changes deletion-noise semantics too.
- `fastPathRoots` is the app module's scope. A change under any other Gradle module routes to `NON_APP_MODULE_SOURCE_CHANGED`. Empty disables the boundary, which is what single-module projects and pure-shape unit tests use.
- [AnnotationImpact](../core/src/main/java/org/appdevforall/cotg/quickbuild/domain/annotations/AnnotationImpact.kt) is the port; the analyzer that implements it lives in the same file. The rule set is split between [AnnotationProcessorProfile](../core/src/main/java/org/appdevforall/cotg/quickbuild/domain/annotations/AnnotationProcessorProfile.kt) (which annotations count as processor input, given the processors `setup.json` reported) and [SourceAnnotationScanner](../core/src/main/java/org/appdevforall/cotg/quickbuild/domain/annotations/SourceAnnotationScanner.kt) (what the changed file carries). Both are over-inclusive on purpose: anything unparseable returns null, which the analyzer reads as "rebuild".

Executing:

| Concern                                         | Class                                                        |
| ----------------------------------------------- | ------------------------------------------------------------ |
| route -> daemon ops -> deploy                   | [LiveReloadExecutorImpl](../core/src/main/java/org/appdevforall/cotg/quickbuild/service/session/LiveReloadExecutorImpl.kt) |
| daemon child process and its wire protocol      | [DaemonProcessClient](../core/src/main/java/org/appdevforall/cotg/quickbuild/data/DaemonProcessClient.kt) |
| changed assets zipped into the scratch work dir | [AssetPackager](../core/src/main/java/org/appdevforall/cotg/quickbuild/data/AssetPackager.kt) |
| hot swap versus process restart                 | [DeployPolicy](../core/src/main/java/org/appdevforall/cotg/quickbuild/domain/reload/DeployPolicy.kt) |
| everything downstream of that decision          | [PayloadDeployer](../core/src/main/java/org/appdevforall/cotg/quickbuild/service/deploy/PayloadDeployer.kt) |
| the monotone counter                            | [GenerationTracker](../core/src/main/java/org/appdevforall/cotg/quickbuild/domain/reload/GenerationTracker.kt) + [FileGenerationStore](../core/src/main/java/org/appdevforall/cotg/quickbuild/data/FileGenerationStore.kt) |
| span timings and the residual                   | [E2eTimeline](../core/src/main/java/org/appdevforall/cotg/quickbuild/domain/telemetry/E2eTimeline.kt) + [E2eTimelineRecorder](../core/src/main/java/org/appdevforall/cotg/quickbuild/service/telemetry/E2eTimelineRecorder.kt) |
| orchestrator events -> session events           | [OrchestratorEventRouter](../core/src/main/java/org/appdevforall/cotg/quickbuild/service/session/OrchestratorEventRouter.kt) |

**A generation is allocated only after the build steps succeed**, inside `PayloadDeployer`, so a compile error burns none and the proxy app stays where it was. `DaemonProcessClient` holds one request in flight; a process exit without a preceding `shutdown` fails every pending request and fires the death listener, which becomes the `Degraded` flow.

Adding a file type or a route touches more than the classifier: `WatchFilter` (a file outside the watched roots is never seen), `LiveReloadExecutorImpl` (a new `BuildRoute` is a compile error there, which is the good kind), `AssetPackager` for asset-like types, and `Aapt2Link` for resource-like ones. Assets never reach the daemon.

## Step 5: Compile daemon (`:quickbuild:daemon`)

A warm, pure-JVM child process on the bundled JDK. It holds the incremental caches between builds, which is the biggest latency lever.

```mermaid
flowchart TB
    cogo["CoGo DaemonProcessClient (step 4)<br/><i>the only caller; one request at a time</i>"]:::ext
    jdk["Bundled JDK + build-tools<br/><i>kotlinc via BTA, javac, d8.jar, aapt2</i>"]:::ext
    scratchExt[("Scratch out dir (app-private f2fs)<br/><i>class trees, dex, relinked resource apk</i>")]:::ext
    proj["Project sources + variant classpath<br/><i>from setup.json via configure</i>"]:::ext

    subgraph daemon ["quickbuild:daemon - warm compile, dex and relink"]
        router["Route stdio requests<br/><i>(DaemonMain + RequestRouter) pins protocolVersion</i>"]
        tooldisc["Check the toolchain<br/><i>(DaemonService.configure) never guesses, fails by name</i>"]
        ic["Compile Kotlin incrementally<br/><i>(IncrementalCompiler) BTA with an explicit changed set</i>"]
        javac["Compile Java in-process<br/><i>(JavaCompileStep + JavaSourceAbi) all .java</i>"]
        strip["Clear ACC_FINAL on classes<br/><i>(FinalStripper) so proxies can extend user classes</i>"]
        dex["Dex to one classes.dex<br/><i>(DexTool) d8 at the app minSdk, desugars against the classpath</i>"]
        aapt["Relink the resource apk<br/><i>(Aapt2Link) full relink with --stable-ids</i>"]
        diag["Parse compiler diagnostics<br/><i>(KotlincDiagnosticsParser) file / line / column</i>"]
        stats["Collect per-op statistics<br/><i>millis + counts, compileOrdinal, scratchFsType</i>"]
    end

    cogo -- "requests (line JSON)" --> router
    router -- "responses ok/diagnostics" --> cogo
    router --> tooldisc
    tooldisc -- "tool paths" --> jdk
    router --> ic
    ic -- "kotlin classes" --> javac
    javac -- "merged class tree" --> strip
    strip -- "final-cleared classes" --> dex
    router --> aapt
    ic -- "compiler output" --> diag
    diag -- "structured diagnostics" --> router
    proj -- "sources + classpath" --> ic
    ic -- "class trees" --> scratchExt
    dex -- "classes.dex" --> scratchExt
    aapt -- "resource apk" --> scratchExt
    router --> stats
    stats -- "counters merged into the response" --> router

    classDef ext stroke-dasharray: 6 4,stroke-width:1.5px
```

- [DaemonMain](../daemon/src/main/kotlin/org/appdevforall/cotg/quickbuild/daemon/DaemonMain.kt) owns the serve loop, the stdout/stderr split and the exit contract. Those are wire behavior, so they are stated once in [the protocol reference](../protocol/README.md#transport-rules) rather than here.
- [DaemonService](../daemon/src/main/kotlin/org/appdevforall/cotg/quickbuild/daemon/DaemonService.kt) holds the warm state - `configure` builds the session, `compile` / `dex` / `relink` reuse it. [RequestRouter](../daemon/src/main/kotlin/org/appdevforall/cotg/quickbuild/daemon/protocol/RequestRouter.kt) is the backstop that turns an escaped exception into an `ok:false` response.
- The wire types live in `:quickbuild:protocol` ([DaemonProtocol.kt](../protocol/src/main/kotlin/org/appdevforall/cotg/quickbuild/protocol/DaemonProtocol.kt)) so client and daemon cannot drift; [ProtocolCodec](../daemon/src/main/kotlin/org/appdevforall/cotg/quickbuild/daemon/protocol/ProtocolCodec.kt) is pure string functions.
- The caller supplies every tool path. `configure` requires aapt2, `d8.jar` and `android.jar`, and fails naming each one it was not given - the daemon never discovers or guesses a toolchain, because a guessed `android.jar` compiles against the wrong SDK and only surfaces on device. The authoritative field list is [`DaemonProtocol.kt`](../protocol/src/main/kotlin/org/appdevforall/cotg/quickbuild/protocol/DaemonProtocol.kt) (`ConfigureRequest`); [protocol/README's Requests section](../protocol/README.md#requests) covers the semantics.

The compile chain:

- [IncrementalCompiler](../daemon/src/main/kotlin/org/appdevforall/cotg/quickbuild/daemon/compile/IncrementalCompiler.kt) drives the Kotlin Build Tools API. Four constraints are invisible from the call sites and each degrades silently: changes must be `SourcesChanges.Known`; the shrunk snapshot path is derived from `setRootProjectDir` and must be exactly `<rootProjectDir>/shrunk-classpath-snapshot.bin`; the first compile must pass all sources as changed to seed the caches; `assureNoClasspathSnapshotsChanges(true)` is only safe once that snapshot exists.
- Java takes two passes - kotlinc reads `.java` for symbol resolution only, then [JavaCompileStep](../daemon/src/main/kotlin/org/appdevforall/cotg/quickbuild/daemon/compile/JavaCompileStep.kt) runs javac in-process against the same classpath plus the Kotlin output. javac's pass is not incremental.
- [JavaSourceAbi](../daemon/src/main/kotlin/org/appdevforall/cotg/quickbuild/daemon/compile/JavaSourceAbi.kt) decides when a `.java` edit forces a Kotlin recompile, by fingerprinting declarations only. Constant-field initializers and annotations stay in the fingerprint although they look like implementation. Unparseable yields null, which callers must read as "the ABI changed".
- [FinalStripper](../daemon/src/main/kotlin/org/appdevforall/cotg/quickbuild/daemon/dex/FinalStripper.kt) clears `ACC_FINAL` on every hot recompile, mirroring the plugin's `ClassOpener`. Kotlin classes are final by default, so this is not an optimization - without it a generated proxy cannot extend its user class and the dex verifier rejects the load.
- [DexTool](../daemon/src/main/kotlin/org/appdevforall/cotg/quickbuild/daemon/dex/DexTool.kt) loads the device's `lib/d8.jar` through its own `URLClassLoader` and calls it reflectively, so the daemon carries no AGP or r8 build dependency and works against whatever build-tools the device ships.
- [KotlincDiagnosticsParser](../daemon/src/main/kotlin/org/appdevforall/cotg/quickbuild/daemon/compile/KotlincDiagnosticsParser.kt) parses rendered kotlinc text leniently; anything unrecognized degrades to a location-less diagnostic rather than being dropped. javac needs no parsing - its structured diagnostics map onto the protocol shape directly.

Resources are relinked by [Aapt2Link](../daemon/src/main/kotlin/org/appdevforall/cotg/quickbuild/daemon/res/Aapt2Link.kt), which recompiles and relinks everything on every call. Its KDoc is the reference; the three rules that make a partial relink safe are `--stable-ids` (mandatory - without it a missing resource type shifts every later type's id and the manifest's numeric `android:icon` resolves wrong), carrying **both** of AGP's library-resource mechanisms, and passing the fresh project resources as the last `-R` argument.

A relink that names the variant's namespace also regenerates `R`. The running app reads ids from its own APK's `R` (AGP builds with non-final ids), which lacks anything added mid-session, so code can only use a new resource through a constant inlined at compile time. [RClassGenerator](../daemon/src/main/kotlin/org/appdevforall/cotg/quickbuild/daemon/res/RClassGenerator.kt) writes `R` classes from aapt2's `--output-text-symbols` table into a directory first on the compile classpath, which is why the executor relinks before it compiles. Only a symbol the proxy build's `R` lacks gets a `static final` id; one the build's `R` declares keeps that `R`'s modifiers, so Quick Build rejects a `const val` or `case` on a non-final id just as the Gradle build does. A symbol only a library's `R` declares is left out, since under `nonTransitiveRClass` the Gradle build rejects it on the app's `R`. The proxy build's `stableIds.txt` and `R` are copied at the first relink against that build and read from the copies after, because the deferred `generateSources` rewrites both in place. Each regeneration is written beside the directory and swapped in by rename, so a daemon killed mid-write never leaves a partial `R`. Inlined ids must never move or be reused, so each relink's `--emit-ids` output is merged into the next relink's `--stable-ids` (the proxy build's ids win); aapt2 emits every stable id it was given, even for a deleted resource, so the set only grows. A link writes its ids beside the carried ones and replaces them only once it succeeds. `configure` drops the generated `R`, those ids and the copies, failing if it cannot, since a new proxy build may assign different ids, except on a daemon respawn, which runs against the same proxy build, keeps all three, and finishes any swap the dead daemon was killed in. The compiler leaves the generated `R` out of its classpath fingerprint, so that respawn also keeps the incremental caches.

### Shrinking the daemon: what works, and what breaks it

ADFA-4931 moved `kotlin-compiler-embeddable` and eight other jars out of the daemon zip; the daemon links the on-device Gradle distribution's copies instead. The findings below are from the ADFA-4128 shrink spike, kept here because the build task that implemented them has been removed as an unexecuted follow-up. They now target a jar inside that distribution, which CoGo downloads rather than builds - so reclaiming the space means repackaging the distribution, and it still needs a green corpus run.

- **R8 is ruled out.** `R8 --classfile` shrank the compiler to 37 MB and produced a non-functional daemon: every Kotlin compile died with a `NoClassDefFoundError` initializing a core CLI diagnostics class, because tree-shaking cut a static-init dependency reached only reflectively. A compiler is exactly the kind of code R8 cannot reason about.
- **Dropping whole never-loaded backend subtrees does work**, and is a different operation - plain jar surgery, not tree-shaking. Every class that survives is byte-identical, so nothing that remains can break on a reflective lookup. It removed **~5.7 MB from the compressed daemon zip**.
- The severable entry prefixes, all under `org/jetbrains/kotlin/`: `backend/wasm/`, `ir/backend/js/`, `backend/konan/`, `cli/js/`, `cli/metadata/`, `wasm/`, `js/`, `serialization/js/`, `konan/`, `library/`, `native/`. They are alternative-target codegen backends that a JVM-only incremental compile never loads - [IncrementalCompiler](../daemon/src/main/kotlin/org/appdevforall/cotg/quickbuild/daemon/compile/IncrementalCompiler.kt) always drives `K2JVMCompiler`, and Compose is JVM-IR, so it is covered too.
- **Verified severable by the full host corpus matrix** - 13 apps / 48 edits, output-equivalence PASS on all of them, including `compose-kotlin`, `mixed-lang` and the real `sora-editor-lib` slice. That matrix is the regression gate for any future attempt.

## Step 6: Deploy and reload (`:quickbuild:runtime`)

The Java-only AAR inside the proxy app. It receives payload file descriptors over uid-checked AIDL and makes the new generation the running code.

```mermaid
flowchart TB
    host["CoGo QuickBuildHostService + DeployChannel<br/><i>payload fds, gated on the proxy app's uid</i>"]:::ext
    framework["Android framework<br/><i>pins Context#getClassLoader to the base APK loader</i>"]:::ext
    usercode["User classes + proxies<br/><i>exist ONLY in the payload dex</i>"]:::ext

    subgraph rt ["quickbuild:runtime - makes gen N+1 the running code"]
        runtime["Bind outbound to CoGo<br/><i>(QuickBuildRuntime) only the proxy app can re-establish it</i>"]
        clientRt["Receive deploys<br/><i>(QuickBuildClient) payload fds + DeployMetadata</i>"]
        store[("Payload store<br/><i>(PayloadStore + Generations) current gen's dex + arsc</i>")]
        persist[("Persisted payloads<br/><i>(PayloadPersistence) fingerprint-keyed to the baseline</i>")]
        factory["Instantiate components<br/><i>(QuickBuildAppComponentFactory) from the current gen</i>"]
        loaders["Route by-name class loads<br/><i>(QuickBuildClassLoaders + LoaderRouter) getClassLoader()</i>"]
        res["Swap the resource table<br/><i>(ResourceSwapStrategy) ResourcesLoader on 30+, shim on 28/29</i>"]
        tracker["Recreate live components<br/><i>(ActivityTracker) the activity stack</i>"]
        overlay["Show build status<br/><i>(StatusOverlay) still on the last good generation</i>"]
    end

    host -- "payload fds + metadata,<br/>build status JSON" --> clientRt
    runtime -- "outbound bind" --> host
    clientRt -- "payload (dex + resource apk)" --> store
    clientRt -- "accepted deploy" --> persist
    store -- "current gen loader" --> factory
    factory --> usercode
    store -- "payload loader" --> loaders
    clientRt -- "new resource apk" --> res
    clientRt -- "hot-swap deploy" --> tracker
    clientRt -- "restart deploy:<br/>persist, ack, exit" --> persist
    framework -.-> loaders
    clientRt -- "build_failed status" --> overlay

    classDef ext stroke-dasharray: 6 4,stroke-width:1.5px
```

The lifecycle around that wiring - boot order, then what one deploy decides:

```mermaid
flowchart TB
    subgraph boot["Process start, before any deploy"]
        f["QuickBuildAppComponentFactory<br/>declared android:appComponentFactory; the earliest hook an AAR gets"]
        r["QuickBuildRuntime.install<br/>ActivityTracker, crash guard - no Context yet"]
        b["PayloadStore.ensureBaseline<br/>the baked baseline dex at its stamped generation,<br/>then a strictly newer persisted generation"]
        c["first activity: QuickBuildClient.bind + attachPersistence<br/>BIND_AUTO_CREATE, so a CoGo restart reconnects"]
        k["IQuickBuildHost.connect(target, packageName, runningGeneration)"]
        f --> r --> b --> c --> k
    end
    subgraph deploy["One deploy - onPayload, on a binder thread"]
        p["IQuickBuildTarget.onPayload(gen N, dex?, resource apk?, assets zip?, metadata)"]
        g{"Generations.accepts(running, N)?"}
        drop["dropped, unreported - acking a refused payload would mislead CoGo"]
        per["PayloadPersistence - temp-then-rename, meta.json last"]
        rq{"metadata.restart?"}
        ex["reportReloaded, then exitForRestart<br/>the fresh process boots the persisted generation"]
        ap["PayloadStore.apply - InMemoryDexClassLoader, APK loader as parent"]
        rs["ResourceStore.applyTable / applyAssets"]
        mainthread["main thread: topActivity().recreate();<br/>no live activity: nothing launched, next launch boots gen N"]
        okk["foreground: onActivityResumed -> IQuickBuildHost.reportReloaded<br/>backgrounded: already acked at apply time (recreate defers)"]
        bad["failReload -> PayloadStore.restore(previous) + IQuickBuildHost.reportCrash"]
        p --> g
        g -- "no, not strictly newer" --> drop
        g -- "yes" --> per --> rq
        rq -- "yes: a service, provider or Application class changed" --> ex
        rq -- "no" --> ap --> rs --> mainthread
        mainthread -- "rendered" --> okk
        mainthread -- "threw" --> bad
    end
```

A reload that throws restores the previous payload and reports the crash, so the app keeps running the last working code and says so.


CoGo's side of the channel. Payload files cross as read-only fds - the kernel dups them, no byte copy - and the verdict returns over the reverse callback; every wait is bounded:

```mermaid
sequenceDiagram
    autonumber
    participant Ex as Executor<br/>(PayloadDeployer)
    participant Ch as DeployChannel<br/>(DeploySender)
    participant Reg as ProxyAppConnections<br/>(registry: target + reports)
    participant Host as QuickBuildHostService<br/>(exported binder)
    participant App as Proxy app<br/>(IQuickBuildTarget)

    Note over App,Host: at launch: connect(target, pkg, runningGen)<br/>uid gate = expectedUid from PackageManager
    App->>Host: connect(...)
    Host->>Reg: onConnected(ConnectedTarget)

    Ex->>Ch: deploy(gen N, dex, arsc?, assets?, meta)
    Ch->>Reg: target.value (null -> NotConnected)
    Note over Ch: subscribe to reports (UNDISPATCHED)<br/>BEFORE the oneway call
    Ch->>Ch: open each payload as read-only fd
    Ch->>App: onPayload(gen N, dexFd, arscFd, assetsFd, meta) [oneway]
    Note over Ch: close our fd ends, proxy keeps its dups
    App->>Host: reportReloaded(gen N, reloadMillis)
    Host->>Host: enforceCaller(uid)
    Host->>Reg: report(TargetReport.Reloaded)
    Reg-->>Ch: first { report.generation == N }
    Ch-->>Ex: DeployResult.Reloaded(reloadMillis)

    Note over Ch,App: crash -> reportCrash -> DeployResult.Crashed<br/>disconnect / no verdict -> Disconnected / TimedOut(15s)
```

- Subscribe-before-oneway (via `CoroutineStart.UNDISPATCHED`) closes the race where a fast report arrives before the collector is listening; reports are matched by `generation`, so a superseded build's report is never mistaken for the current one.
- Payloads are all nullable per the AIDL: dex omitted for a resources/assets-only deploy, arsc omitted when resources didn't move, assets omitted when none changed.

- [QuickBuildHostService](../core/src/main/java/org/appdevforall/cotg/quickbuild/service/deploy/QuickBuildHostService.kt) is **exported**, so the uid gate is the whole trust boundary: every inbound call must come from the uid PackageManager reported for the installed proxy app at session start.
- [DeployChannel](../core/src/main/java/org/appdevforall/cotg/quickbuild/service/deploy/DeployChannel.kt) is an interface so the executor stays JVM-testable.
- [BuildStatusJson](../core/src/main/java/org/appdevforall/cotg/quickbuild/service/deploy/BuildStatusJson.kt) encodes `onBuildStatus`; the schema, its string-only rule and its defaults are in [the protocol reference](../protocol/README.md#build-status-json-iquickbuildtargetonbuildstatus).
- The AIDL lives with the runtime: `quickbuild/runtime/src/main/aidl/org/appdevforall/codeonthego/quickbuild/{IQuickBuildHost,IQuickBuildTarget}.aidl`.

Inside the app:

| Concern                                                    | Class                                                        |
| ---------------------------------------------------------- | ------------------------------------------------------------ |
| coordinator; installed at Application instantiation        | [QuickBuildRuntime](../runtime/src/main/java/org/appdevforall/codeonthego/quickbuild/runtime/QuickBuildRuntime.java) |
| the bind back to CoGo                                      | [QuickBuildClient](../runtime/src/main/java/org/appdevforall/codeonthego/quickbuild/runtime/QuickBuildClient.java) |
| instantiate every component from the current generation    | [QuickBuildAppComponentFactory](../runtime/src/main/java/org/appdevforall/codeonthego/quickbuild/runtime/QuickBuildAppComponentFactory.java) + [LoaderRouter](../runtime/src/main/java/org/appdevforall/codeonthego/quickbuild/runtime/LoaderRouter.java) |
| the loader proxy activities return from `getClassLoader()` | [QuickBuildClassLoaders](../runtime/src/main/java/org/appdevforall/codeonthego/quickbuild/runtime/QuickBuildClassLoaders.java) |
| current generation + its loader, process-wide              | [PayloadStore](../runtime/src/main/java/org/appdevforall/codeonthego/quickbuild/runtime/PayloadStore.java) |
| newest generation on disk                                  | [PayloadPersistence](../runtime/src/main/java/org/appdevforall/codeonthego/quickbuild/runtime/PayloadPersistence.java) |
| resource and asset overrides                               | [ResourceStore](../runtime/src/main/java/org/appdevforall/codeonthego/quickbuild/runtime/ResourceStore.java) + [ResourceSwapStrategy](../runtime/src/main/java/org/appdevforall/codeonthego/quickbuild/runtime/ResourceSwapStrategy.java) |
| which activity to recreate                                 | [ActivityTracker](../runtime/src/main/java/org/appdevforall/codeonthego/quickbuild/runtime/ActivityTracker.java) |
| the error banner                                           | [StatusOverlay](../runtime/src/main/java/org/appdevforall/codeonthego/quickbuild/runtime/StatusOverlay.java) |
| the generation acceptance rule, stated once                | [Generations](../runtime/src/main/java/org/appdevforall/codeonthego/quickbuild/runtime/Generations.java) |

Behavior worth knowing before changing any of it:

- `QuickBuildRuntime` is installed by the component factory at Application instantiation, the earliest hook a library gets without a ContentProvider. Context work (binding to CoGo, cache dirs) waits for the first activity, because the Application has no base context yet.
- Failure policy: a reload failure calls `reportCrash` and **rolls back to the old generation**, so the app keeps running the last working code and says so.
- `PayloadStore` loads the dex through `InMemoryDexClassLoader` with the APK loader as parent. Framework and androidx resolve from the APK, user classes exist only in the payload, so parent-first delegation cannot serve a stale user class. At boot it loads the baked baseline dex at the generation stamped beside it (`baseline-generation.txt`; a missing or malformed stamp reads 0, so an old-plugin APK behaves as before), then swaps in a persisted generation only if it is strictly newer than the stamp.
- `PayloadPersistence` writes `payload.dex`, `resources.arsc`, `assets.zip` and `meta.json` temp-then-rename, with `meta.json` last, so a crash mid-persist leaves the store claiming an **older** generation than it serves. That is the safe direction. It discards the store when the stored baseline fingerprint no longer matches the running baseline.
- `BIND_AUTO_CREATE` keeps the binding alive across a CoGo service restart; `onServiceConnected` re-runs connect with the current running generation, which is how a relaunched proxy app catches up.
- Resource swap by API level: 30+ swaps one long-lived `ResourcesLoader`'s provider, loaded with `loadFromApk` because `loadFromTable` does not serve file-based resources; 28/29 take the [LegacyResourceSwap](../runtime/src/main/java/org/appdevforall/codeonthego/quickbuild/runtime/LegacyResourceSwap.java) `addAssetPath` shim; below 28 resource payloads are ignored, which is unreachable in practice.
- Assets have no in-memory API, so the changed-assets zip is merged into one cumulative cache dir (`AssetExtractor.extractCumulative`) and served through a `DirectoryAssetsProvider` on the same `ResourcesLoader` (API 30+), so plain `AssetManager.open()` sees new and modified assets after the recreate. The dir is keyed to the baseline fingerprint and cleared on mismatch - the same trigger that discards a persisted payload - so assets never outlive their baseline. The overlay can add and replace but not hide: a deleted asset stays readable until the next proxy app build. Below API 30 there is no loader to hang the provider on, so the classifier routes any asset-bearing changed set to a full Gradle build rather than deploying assets nothing would read.

## Step 7: Proxy app rebuild and recovery (reducer states + session control)

The only fallback. Every state that cannot be trusted ends in a fresh proxy app build.

```mermaid
flowchart TB
    triggers["Invalidation triggers<br/><i>manifest / gradle / dep / processor-input edit, daemon death</i>"]:::ext
    buildExt["Proxy app build (step 1)"]:::ext
    pkginst["Android PackageInstaller<br/><i>reinstall confirm dialog</i>"]:::ext
    user["User / lifecycle events<br/><i>lightning tap, HostForegrounded</i>"]:::ext
    proxyapp["Proxy app process"]:::ext

    subgraph rebase ["Proxy app rebuild and recovery - run by session control"]
        inval["Park awaiting retry<br/><i>(Invalidated) saves accumulate; foreground retry MAX 2</i>"]
        degraded["Respawn after daemon death<br/><i>(Degraded) respawn + background warm compile</i>"]
        runner["Re-run the proxy app build<br/><i>(ProxyAppBuildRunner) daemon down for the Gradle peak</i>"]
        hash["Decide reinstall vs reuse<br/><i>reinstall ONLY if the app's bytes changed</i>"]
        confirm["Handle the confirm dialog<br/><i>(ProxyAppInstaller) no showable dialog -> fail fast</i>"]
        discard["Reset payloads + scratch<br/><i>persisted payloads discarded; generation store survives</i>"]
        handback["Refresh from Standard Run<br/><i>a completed Standard Run build refreshes the baseline</i>"]
    end

    triggers --> inval
    triggers --> degraded
    inval -- "retry trigger (tap /<br/>bounded foreground)" --> runner
    user --> inval
    runner --> buildExt
    buildExt -- "new baseline" --> hash
    hash -- "bytes changed" --> confirm
    confirm <--> pkginst
    runner --> discard
    confirm -- "confirmed install" --> proxyapp
    handback --> runner
    degraded -- "respawn + warm compile request" --> runner

    classDef ext stroke-dasharray: 6 4,stroke-width:1.5px
```

There is **no rebuild-orchestrator class**. The reducer's `Invalidated` state decides when, and session control executes it:

1. [ProxyAppBuildRunner.rebuildProxyApp](../core/src/main/java/org/appdevforall/cotg/quickbuild/service/provision/ProxyAppBuildRunner.kt) shuts the daemon down **first**, to free its memory for the Gradle peak - on a 3-4 GB device the two must not coexist. Nothing is lost: the daemon's incremental state is stale after a rebuild anyway, and a survivor would keep serving the old configure's classpath.
2. It runs the provisioner, then probes the `superseded` closure - the manager's epoch check, which the runner never sees directly.
3. `ProxyAppInstaller` decides reinstall versus reuse from the APK's sha256 (step 2), so a rebuild that changed nothing installable shows no dialog.
4. On success it restarts the daemon against the new config. A daemon that refuses the new configuration is its own result, `DaemonRestartFailed`.
5. Then it relaunches the reinstalled app through the same `ProxyAppLauncher` machinery the restart deploy uses - same null-launcher-activity alias handling, same two-attempt swallowed-start retry - and waits for the runtime's reconnect. Best-effort: a relaunch failure never fails the rebuild; it is reported through the rebuild metric's `relaunchOk`/`toRunningMillis` fields (see [debugging.md](debugging.md)'s event table).

The runner is stateless: it never reads the live session, touches the epoch or dispatches. The manager does all of that with the returned result.

Handover to and from the orchestrator uses three callbacks - `onProxyAppRebuildStarted`, `onBaselineReset`, `onProxyAppRebuildFailed` (older writeups say `onRebaselineStarted` / `onRebaselineFailed`; those names no longer exist). Only changes that existed when the rebuild started count as absorbed; a save landing mid-rebuild stays pending, and [OrchestratorEventRouter](../core/src/main/java/org/appdevforall/cotg/quickbuild/service/session/OrchestratorEventRouter.kt) re-pends it so it is rebuilt as soon as the baseline resets.

The two recovery states:

- **`Invalidated`** carries the `InvalidationReason`, the deployed generation, and an `awaitingRetry` flag with an `installAutoRetries` counter. The nine reasons are every way a baseline stops being trustworthy: `MANIFEST_CHANGED`, `GRADLE_CONFIG_CHANGED`, `UNSUPPORTED_FILE_CHANGED`, `NON_APP_MODULE_SOURCE_CHANGED`, `EXTERNAL_FULL_BUILD`, `ANNOTATION_PROCESSOR_INPUT_CHANGED`, `OUTDATED_BASELINE`, `RELOAD_PIPELINE_FAILED`, `INSTALL_NOT_CONFIRMED` ([BuildRoute.kt](../core/src/main/java/org/appdevforall/cotg/quickbuild/domain/classify/BuildRoute.kt)). A rebuild whose reinstall is never confirmed parks here rather than killing the session; `HostForegrounded` retries it up to `SessionReducer.MAX_INSTALL_AUTO_RETRIES` (2), after which only an explicit tap retries, and the tap resets the budget.
- **`Degraded`** is daemon death: respawn plus a background warm compile, while the proxy app keeps running its generation untouched.

Persisted payloads are **not** cleared by session control. The runtime discards them itself when the stored baseline fingerprint stops matching the running baseline (step 6). The generation counter survives teardown because it lives outside the scratch tree - path and the trap that goes with it in [debugging.md](debugging.md#4-where-quick-builds-files-live-on-device).

Handback works in both directions: a completed Standard Run build raises `InvalidationDetected(EXTERNAL_FULL_BUILD)` against a live session, which routes into the same rebuild path.

## Step 8: Observability (`domain/QuickBuildMetricsSink` + `:app` sinks)

One port, several guarded listeners. Instrumentation must never affect a build, so every call site guards and every sink swallows.

```mermaid
flowchart TB
    pipeline["Quick Build pipeline (steps 2-7)<br/><i>session, build and timing callbacks</i>"]:::ext
    firebase["Firebase Analytics<br/><i>25-param cap, enforced by a unit test</i>"]:::ext
    harness["Benchmark harness (adb)<br/><i>tails the events file; flag-gated</i>"]:::ext
    flags["Flag files in Download/<br/><i>.exp gates the feature, .qbbench the interface</i>"]:::ext

    subgraph obs ["Observability - measure without perturbing a build"]
        port["Accept per-build metrics<br/><i>(QuickBuildMetricsSink) the domain port</i>"]
        composite["Fan out to listeners<br/><i>(CompositeQuickBuildMetricsSink) each delegate guarded</i>"]
        analytics["Ship analytics events<br/><i>(AnalyticsQuickBuildMetricsSink) timing partition + residual</i>"]
        bench["Mirror to the bench log<br/><i>(BenchQuickBuildMetricsSink + BenchStateRecorder) jsonl</i>"]
        benchact["Open project + fire first tap<br/><i>(QuickBuildBenchActivity) exported, flag-gated</i>"]
    end

    pipeline -- "per-build callbacks" --> port
    port --> composite
    composite --> analytics
    analytics -- "capped events" --> firebase
    composite --> bench
    bench -- "bench-events.jsonl" --> harness
    harness -- "BENCH_OPEN_PROJECT intent" --> benchact
    flags -.-> bench
    flags -.-> benchact

    classDef ext stroke-dasharray: 6 4,stroke-width:1.5px
```

| Sink                 | When it runs                   | File                                                         |
| -------------------- | ------------------------------ | ------------------------------------------------------------ |
| fan-out              | always                         | [CompositeQuickBuildMetricsSink](../../app/src/main/java/org/appdevforall/codeonthego/quickbuild/CompositeQuickBuildMetricsSink.kt) |
| Firebase analytics   | always (shipping)              | [AnalyticsQuickBuildMetricsSink](../../app/src/main/java/org/appdevforall/codeonthego/analytics/quickbuild/AnalyticsQuickBuildMetricsSink.kt) + [QuickBuildMetrics](../../app/src/main/java/org/appdevforall/codeonthego/analytics/quickbuild/QuickBuildMetrics.kt) |
| benchmark JSON lines | behind the `qbbench` flag file | [BenchQuickBuildMetricsSink](../../app/src/debug/java/org/appdevforall/codeonthego/quickbuild/BenchQuickBuildMetricsSink.kt) + [BenchEventsFile](../../app/src/debug/java/org/appdevforall/codeonthego/quickbuild/BenchEventsFile.kt) |
| session-state mirror | behind the same flag           | [BenchStateRecorder](../../app/src/debug/java/org/appdevforall/codeonthego/quickbuild/BenchStateRecorder.kt) |

- The composite overrides **every** method, including the interface's defaulted ones, so a defaulted event still reaches the delegates that implement it.
- `QuickBuildMetrics.MAX_EVENT_PARAMS = 25` is Firebase's hard cap, pinned by the unit test `the reload-timing bundle stays within Firebase's per-event parameter cap` in `AnalyticsQuickBuildMetricsSinkTest`. What it costs a new stat: [the protocol reference](../protocol/README.md#adding-a-numeric-stat-touches-five-places-and-the-codec-is-not-one-of-them).
- `reload_timeline` is the load-bearing bench event. Its fields and its residual arithmetic are in [debugging.md](debugging.md#reload_timeline-and-why-the-residual-is-the-point).
- [QuickBuildBenchActivity](../../app/src/debug/java/org/appdevforall/codeonthego/quickbuild/QuickBuildBenchActivity.kt) replaces the human's first tap for unattended runs. It is exported by necessity and double-gated on the experiments and bench flags; it accepts only an existing directory inside `Environment.PROJECTS_DIR`.
