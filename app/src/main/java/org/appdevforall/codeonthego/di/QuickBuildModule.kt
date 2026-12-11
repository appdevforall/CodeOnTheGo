package org.appdevforall.codeonthego.di

import android.os.Build
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.analytics.quickbuild.AnalyticsQuickBuildMetricsSink
import org.appdevforall.codeonthego.projects.IProjectManager
import org.appdevforall.codeonthego.projects.ProjectManagerImpl
import org.appdevforall.codeonthego.quickbuild.AndroidInstalledPackages
import org.appdevforall.codeonthego.quickbuild.AndroidProxyAppLauncher
import org.appdevforall.codeonthego.quickbuild.ApkSigningCert
import org.appdevforall.codeonthego.quickbuild.CompositeQuickBuildMetricsSink
import org.appdevforall.codeonthego.quickbuild.EnvironmentQuickBuildPaths
import org.appdevforall.codeonthego.quickbuild.GenerateSourcesDeferral
import org.appdevforall.codeonthego.quickbuild.GradleQuickBuildProvisioner
import org.appdevforall.codeonthego.quickbuild.InstallationEventFlow
import org.appdevforall.codeonthego.quickbuild.PreferencesQuickBuildHistoryStore
import org.appdevforall.codeonthego.quickbuild.QuickBuildBenchHooks
import org.appdevforall.codeonthego.quickbuild.QuickBuildOutputMetricsSink
import org.appdevforall.codeonthego.quickbuild.QuickBuildOutputNarrator
import org.appdevforall.codeonthego.utils.ApkInstaller
import org.appdevforall.cotg.quickbuild.data.DaemonProcessClient
import org.appdevforall.cotg.quickbuild.data.QuickBuildDaemon
import org.appdevforall.cotg.quickbuild.domain.telemetry.QuickBuildMetricsSink
import org.appdevforall.cotg.quickbuild.service.deploy.DeployChannel
import org.appdevforall.cotg.quickbuild.service.deploy.DeploySender
import org.appdevforall.cotg.quickbuild.service.deploy.ProxyAppConnections
import org.appdevforall.cotg.quickbuild.service.provision.InstallLaunchResult
import org.appdevforall.cotg.quickbuild.service.provision.InstalledPackages
import org.appdevforall.cotg.quickbuild.service.provision.ProxyAppInstaller
import org.appdevforall.cotg.quickbuild.service.provision.QuickBuildClobberCheck
import org.appdevforall.cotg.quickbuild.service.provision.QuickBuildProvisioner
import org.appdevforall.cotg.quickbuild.service.session.QuickBuildHistoryStore
import org.appdevforall.cotg.quickbuild.service.session.QuickBuildSessionManager
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.module
import java.util.concurrent.Executors

/**
 * Koin wiring for Quick Build (ADFA-4128). Everything is a lazy singleton, but "lazy" here
 * means only that nothing spawns a daemon process or binds the host service until the first
 * lightning-bolt tap. Resolving the session manager is itself substantial: its constructor
 * reads shared preferences and noBackupFilesDir, and its init block installs the daemon death
 * listener and five coroutines on the session executor. ProjectHandlerActivity resolves it from
 * onCreate whenever experiments are on, so the graph is built at project open - off the main
 * thread, since the construction does disk I/O, and through QuickBuildGraphWarmUp, which is the
 * only place that resolves it: main-thread code reads the built instance or null from there.
 */
val quickBuildModule =
	module {
		// The Android-instantiated QuickBuildHostService writes into the same
		// process-wide registry, so the graph must bind exactly that instance.
		single { ProxyAppConnections.INSTANCE }

		single { EnvironmentQuickBuildPaths(androidContext()) }

		single<QuickBuildDaemon> {
			DaemonProcessClient(
				paths = get<EnvironmentQuickBuildPaths>(),
				scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
			)
		}

		single<DeploySender> { DeployChannel(get()) }

		single<InstalledPackages> { AndroidInstalledPackages(androidContext()) }

		single<QuickBuildHistoryStore> {
			PreferencesQuickBuildHistoryStore(
				context = androidContext(),
				projectPath = { runCatching { IProjectManager.getInstance().projectDirPath }.getOrNull() },
			)
		}

		// Confirm-on-switch check: reads which build (Quick Build proxy app vs Standard Run)
		// currently occupies the real applicationId, so the UI can warn before a clobber.
		single { QuickBuildClobberCheck(get<InstalledPackages>()) }

		single {
			val context = androidContext()
			lateinit var installer: ProxyAppInstaller
			installer =
				ProxyAppInstaller(
					packages = get(),
					// Register before any install: the receiver's EventBus events become the
					// installer's completion signal.
					broadcasts = InstallationEventFlow().also { it.register() }.broadcasts,
					// Whether the install-confirm dialog can be launched right now. The
					// dialog-owning subscriber (BaseEditorActivity -> InstallationResultHandler)
					// is EventBus lifecycle-bound - registered onStart, unregistered onStop -
					// so it can show the dialog exactly while the process is STARTED. Racy
					// reads err toward waiting (the installer's timeout is the backstop).
					canShowConfirmDialog = {
						ProcessLifecycleOwner
							.get()
							.lifecycle.currentState
							.isAtLeast(Lifecycle.State.STARTED)
					},
					// The exact call the Run button's install flow bottoms out in:
					// same PackageInstaller session params, same InstallationResultReceiver,
					// same MIUI intent fallback. Post-install launch is suppressed: the session
					// switches to the proxy app itself on provisioning success, so the generic
					// launch-after-install must not fire a duplicate launch on every install.
					launchInstallSession = { apk ->
						val result =
							withContext(Dispatchers.Main) {
								ApkInstaller.installApkSession(
									context = context,
									apk = apk,
									suppressPostInstallLaunch = true,
								)
							}
						when (result) {
							is ApkInstaller.SessionLaunchResult.Started -> InstallLaunchResult.Started(result.sessionId)
							ApkInstaller.SessionLaunchResult.TooManySessions -> InstallLaunchResult.TooManySessions
							ApkInstaller.SessionLaunchResult.Failed -> InstallLaunchResult.Failed
						}
					},
					abandonSession = { sessionId -> ApkInstaller.abandonSession(context, sessionId) },
					sweepStaleSessions = {
						ApkInstaller.abandonMySessions(
							context = context,
							onBeforeAbandon = installer::recordAbandonedSession,
						)
					},
				)
			installer
		}

		single<QuickBuildProvisioner> {
			val context = androidContext()
			GradleQuickBuildProvisioner(
				context = context,
				paths = get<EnvironmentQuickBuildPaths>(),
				installer = get<ProxyAppInstaller>(),
				packages = get(),
				apkCertSha256 = { apk -> ApkSigningCert.sha256(context, apk) },
				// Quotes Gradle into Build Output when the proxy app build fails, and reports
				// tasks as they run so a ~90 s provision reads as progress rather than a hang.
				narrator = get<QuickBuildOutputNarrator>(),
			)
		}

		// Session-scoped Build Output narration (ADFA-4128): outlives the editor activity
		// on purpose, so a build the user backgrounded CoGo to watch is still logged.
		// Delivery ends in a view, hence Main.
		single {
			QuickBuildOutputNarrator(CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate))
		}

		// Defers the resource-save generateSources() Gradle run while a Quick Build session is
		// live (see GenerateSourcesDeferral). Deliberately dependency-free: the save call sites
		// resolve it on every resource save, and pulling the session manager here would spawn
		// the whole Quick Build graph on a save that never touched the lightning bolt.
		single {
			GenerateSourcesDeferral(
				scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
				runBuild = { ProjectManagerImpl.getInstance().generateSources() },
			)
		}

		single<QuickBuildMetricsSink> {
			val analytics =
				AnalyticsQuickBuildMetricsSink(
					analytics = get(),
					projectPath = { IProjectManager.getInstance().projectDirPath },
					// Forwarded as a plain count so multi-module reads as moduleCount > 1
					// without a new event (ADFA-4128). Counts ALL Gradle subprojects via the public
					// IProjectManager.workspace (an app module plus a pure-JVM library IS
					// multi-module); null - omitted, never 0 - until the workspace syncs.
					moduleCount = {
						IProjectManager
							.getInstance()
							.workspace
							?.subProjects
							?.size
					},
				)
			// The narration sink ships: per-build stage timings are what makes a slow save
			// readable in the Build Output pane.
			val narration = QuickBuildOutputMetricsSink(get<QuickBuildOutputNarrator>())
			// A debug build under the bench flag fans a JSON-lines file in too, so an
			// external run reads timings over adb; null in every other build.
			val sinks = listOfNotNull(analytics, narration, QuickBuildBenchHooks.metricsSink())
			CompositeQuickBuildMetricsSink(*sinks.toTypedArray())
		}

		single {
			QuickBuildSessionManager(
				daemon = get(),
				deploy = get(),
				provisioner = get(),
				connections = get(),
				paths = get<EnvironmentQuickBuildPaths>(),
				historyStore = get(),
				// The orchestrator's ordering guarantee requires a single-threaded
				// dispatcher (see LiveReloadOrchestrator KDoc); a dedicated thread keeps
				// session work off Main and off the shared pools.
				dispatcher =
					Executors
						.newSingleThreadExecutor { runnable ->
							Thread(runnable, "QuickBuildSession")
						}.asCoroutineDispatcher(),
				metrics = get(),
				// Restart deploys (service/provider/Application code changed): the
				// runtime exits after persisting; this relaunches the launcher proxy.
				launcher = AndroidProxyAppLauncher(androidContext()),
				// Monotonic device clock for the e2e timing line (ADFA-4128); the module
				// default is JVM currentTimeMillis for unit tests.
				nowMillis = SystemClock::elapsedRealtime,
				// Bench A/B seam: CodeOnTheGo.qbnoseed suppresses the post-provisioning
				// background warm compile, but only in a debug build under the bench flag -
				// a release build always warm-compiles.
				warmCompileEnabled = QuickBuildBenchHooks::warmCompileEnabled,
				// The proxy app runtime serves deployed assets through a ResourcesLoader
				// AssetsProvider, which is API 30+. Below that an asset edit would be
				// extracted and never read, so those edits rebaseline instead.
				assetsLiveReloadable = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R,
				sweepInstallSessions = {
					val installer = get<ProxyAppInstaller>()
					ApkInstaller.abandonMySessions(
						context = androidContext(),
						onBeforeAbandon = installer::recordAbandonedSession,
					)
				},
			).also { manager ->
				// Narration must be scoped to the session, not to an activity on screen:
				// an activity-scoped collector misses every generation produced while the
				// editor is not up.
				get<QuickBuildOutputNarrator>().attach(manager.status)
				// The resource-save deferral keys off the same state stream the status surfaces
				// read; attach is idempotent, so re-running this block cannot double-collect.
				get<GenerateSourcesDeferral>().attach(manager.state)
				// A resource file created or deleted from the file tree fires generateSources
				// from the project manager, not from a save call site; without this it lands
				// an undeferred build under the live session and the hand-back marks the
				// baseline untrusted.
				ProjectManagerImpl.getInstance().resourceChangeBuild = { GenerateSourcesDeferral.notifyResourceSaved() }
				// ADFA-4128 harness (debug + bench flag only): a second, read-only collector
				// on the existing state stream, writing one JSON line per state change. The
				// UI's own collector is untouched.
				QuickBuildBenchHooks.attachStateRecorder(manager.state)
			}
		}
	}
