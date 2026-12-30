package org.appdevforall.codeonthego.app

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.UserManager
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.work.WorkManager
import com.google.android.material.color.DynamicColors
import io.sentry.Sentry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.activities.CrashHandlerActivity
import org.appdevforall.codeonthego.activities.editor.IDELogcatReader
import org.appdevforall.codeonthego.api.BuildOutputProvider
import org.appdevforall.codeonthego.api.LogsProvider
import org.appdevforall.codeonthego.assets.addons.BundleSyncAtStart
import org.appdevforall.codeonthego.assets.addons.recordLoadFailures
import org.appdevforall.codeonthego.documentation.OffDeviceRequests
import org.appdevforall.codeonthego.editor.schemes.IDEColorSchemeProvider
import org.appdevforall.codeonthego.eventbus.events.plugin.PluginCrashedEvent
import org.appdevforall.codeonthego.eventbus.events.preferences.PreferenceChangeEvent
import org.appdevforall.codeonthego.lookup.Lookup
import org.appdevforall.codeonthego.lsp.PluginLanguageSupport
import org.appdevforall.codeonthego.managers.ToolsManager
import org.appdevforall.codeonthego.plugins.PluginLogger
import org.appdevforall.codeonthego.plugins.base.PluginFragmentHelper
import org.appdevforall.codeonthego.plugins.manager.core.PluginManager
import org.appdevforall.codeonthego.plugins.manager.services.DebuggerEndpointSource
import org.appdevforall.codeonthego.plugins.manager.services.IdeBuildServiceImpl
import org.appdevforall.codeonthego.plugins.manager.services.IdeLogServiceImpl
import org.appdevforall.codeonthego.plugins.manager.services.IdeTerminalServiceImpl
import org.appdevforall.codeonthego.plugins.manager.services.KeymapSource
import org.appdevforall.codeonthego.preferences.internal.DevOpsPreferences
import org.appdevforall.codeonthego.preferences.internal.GeneralPreferences
import org.appdevforall.codeonthego.preferences.internal.SecurityPreferences
import org.appdevforall.codeonthego.preferences.internal.StatPreferences
import org.appdevforall.codeonthego.preferences.internal.TelemetryConsent
import org.appdevforall.codeonthego.repositories.DebuggerEndpointRepository
import org.appdevforall.codeonthego.resources.localization.LocaleProvider
import org.appdevforall.codeonthego.security.DisguiseLink
import org.appdevforall.codeonthego.security.Neutralization
import org.appdevforall.codeonthego.security.SecureShredder
import org.appdevforall.codeonthego.security.WiperLink
import org.appdevforall.codeonthego.services.builder.BuildOutputLocation
import org.appdevforall.codeonthego.tooling.api.messages.result.TaskExecutionResult
import org.appdevforall.codeonthego.ui.themes.IDETheme
import org.appdevforall.codeonthego.ui.themes.IThemeManager
import org.appdevforall.codeonthego.utils.EditorDecorationBridge
import org.appdevforall.codeonthego.utils.Environment
import org.appdevforall.codeonthego.utils.FeatureFlags
import org.appdevforall.codeonthego.utils.FileUtil
import org.appdevforall.codeonthego.utils.VMUtils
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import org.slf4j.LoggerFactory
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/**
 * An [ApplicationLoader] which requires the credential protected storage
 * to be available initialization.
 *
 * Components that need to access the credential protected storage must be
 * initialized here.
 *
 * @author Akash Yadav
 */
internal object CredentialProtectedApplicationLoader :
	ApplicationLoader,
	KoinComponent {
	private val logger = LoggerFactory.getLogger(CredentialProtectedApplicationLoader::class.java)

	private val _isLoaded = AtomicBoolean(false)
	private lateinit var application: IDEApplication

	var ideLogcatReader: IDELogcatReader? = null
		private set

	var pluginManager: PluginManager? = null
		private set

	val isLoaded: Boolean
		get() = _isLoaded.get()

	override suspend fun load(app: IDEApplication) {
		if (isLoaded) {
			logger.warn("Attempt to perform multiple loads of the application. Ignoring.")
			return
		}

		// A wiped install (ADFA-6510) whose process started before the user unlocked: nothing of the IDE
		// starts on it, as IDEApplication does when it starts after.
		if (Neutralization.isNeutralized(app)) return

		logger.info("Loading credential protected storage context components...")

		if (!isCredentialStorageReady(app)) {
			logger.error("Credential protected storage is not ready. Skipping credential protected initialization.")
			return
		}

		// Storage is confirmed accessible here, so it's safe to warm IDEApplication.cachedFilesDir
		// now for devices that were still locked (Direct Boot) when onCreate() ran its own warmup.
		// by lazy caches the value, not a failure, so swallowing errors here just means the first
		// real read pays the syscall - it never poisons the cache or blocks the retry.
		runCatching { withContext(Dispatchers.IO) { IDEApplication.cachedFilesDir } }
			.onFailure { logger.warn("Failed to warm cachedFilesDir; first read will hit disk", it) }

		if (!_isLoaded.compareAndSet(false, true)) {
			// Another call already claimed initialization (e.g. a concurrent retry after
			// user unlock); avoid running the rest of this method twice.
			logger.warn("Attempt to perform multiple loads of the application. Ignoring.")
			return
		}

		application = app

		try {
			initializeWorkManagerSafely(app)

			Environment.init(app)

			// refresh, not initialize: the device-protected phase already read the flags,
			// but in direct boot mode it could not see external storage and read every flag
			// as absent. This phase runs with credential-protected storage available, so it
			// is the first read that can be trusted.
			FeatureFlags.refresh()
			LeakCanaryConfig.applyFromFeatureFlags()

			if (!EventBus.getDefault().isRegistered(this)) {
				EventBus.getDefault().register(this)
			}

			greetDebuggedApps(app)

			// Also for an install that turned Instant Hide on before it turned telemetry off; settings are
			// readable from here on. A process started before the unlock starts telemetry now, if it may.
			TelemetryOff.whenReadable { DeviceProtectedApplicationLoader.initTelemetryIfConsented(app) }
			// And one that turned Instant Wipe on before it erased the crash log.
			if (crashLogOff) eraseCrashLog()
			// The wiper, loaded while Instant Wipe is on, so a wipe never waits on a process starting.
			if (runCatching { SecurityPreferences.instantWipeEnabled }.getOrDefault(false)) WiperLink.bind(app)
			// And the game's process, while either feature is on, so a hide or a wipe shows it at once.
			DisguiseLink.update(app)

			// Before plugins load, since they can open WebViews. Not in the device protected phase:
			// this starts the WebView engine, whose data is in credential protected storage.
			val offline = StatPreferences.telemetryConsent != TelemetryConsent.GRANTED
			withContext(Dispatchers.Main) { OffDeviceRequests.setOffline(offline) }

			// Load termux application
			TermuxApplicationLoader.load(app)

			if (DevOpsPreferences.dumpLogs) {
				startLogcatReader()
			}

			withContext(Dispatchers.Main) {
				AppCompatDelegate.setDefaultNightMode(GeneralPreferences.uiMode)

				if (IThemeManager.getInstance().getCurrentTheme() == IDETheme.MATERIAL_YOU) {
					DynamicColors.applyToActivitiesIfAvailable(app)
				}
			}

			initializePluginSystem()
			installPluginCrashLooperGuard()

			app.coroutineScope.launch(Dispatchers.IO) {
				// color schemes are stored in files
				// initialize scheme provider on the IO dispatcher
				IDEColorSchemeProvider.init()
			}

			app.coroutineScope.launch(Dispatchers.IO) {
				// ADFA-4930: relocated build output of projects deleted, moved or renamed outside
				// the IDE.
				val removed = BuildOutputLocation.sweep(app.noBackupFilesDir)
				if (removed > 0) logger.info("Swept {} orphaned build output tree(s)", removed)
			}

			if (!VMUtils.isJvm || VMUtils.isInstrumentedTest) {
				ToolsManager.init(app, null)
			}
		} catch (e: Throwable) {
			// Un-claim the load on failure/cancellation so a later retry (e.g. after user
			// unlock) can attempt initialization again instead of being stuck "loaded" with
			// some components never actually initialized.
			_isLoaded.set(false)
			throw e
		}
	}

	/**
	 * Early in [load]: an app stopped at an SQL breakpoint may be counting down the seconds until it is ended. Waits
	 * for a screen, since a broadcast can start this process with no user to resume what an app pauses.
	 */
	private fun greetDebuggedApps(app: IDEApplication) {
		app.coroutineScope.launch(Dispatchers.Default) {
			try {
				app.foregroundActivityState.first { it != null }
				get<DebuggerEndpointRepository>().greetReportedApps()
			} catch (e: CancellationException) {
				throw e
			} catch (e: Exception) {
				logger.error("Could not greet the apps with a database debugger", e)
			}
		}
	}

	private fun isCredentialStorageReady(app: IDEApplication): Boolean {
		val userManager = app.getSystemService(UserManager::class.java)

		if (!userManager.isUserUnlocked) return false

		val filesDir = app.filesDir
		val noBackupDir = app.noBackupFilesDir

		if (!filesDir.exists()) filesDir.mkdirs()
		if (!noBackupDir.exists()) noBackupDir.mkdirs()

		return filesDir.exists() &&
			filesDir.isDirectory &&
			noBackupDir.exists() &&
			noBackupDir.isDirectory
	}

	private fun initializeWorkManagerSafely(app: IDEApplication) {
		try {
			WorkManager.getInstance(app)
		} catch (error: IllegalStateException) {
			// WorkManager.getInstance throws IllegalStateException if WorkManager is not
			// initialized properly (e.g. WorkManagerInitializer disabled/misconfigured).
			logger.error("Failed to get WorkManager instance after storage validation", error)
			Sentry.captureException(error)
		}
	}

	fun handleUncaughtException(
		thread: Thread,
		exception: Throwable,
	) {
		endIfWiped()
		if (logCrashInUnitTest(thread, exception)) return

		val pluginManager = PluginManager.getInstance()
		val pluginId =
			runCatching {
				pluginManager?.let { pm ->
					pm.crashTracker.findPluginForStackTrace(
						exception,
						pm.getLoadedPluginIds(),
					) { pm.getClassLoaderForPluginId(it) }
				}
			}.getOrNull()

		if (pluginId != null) {
			handlePluginCrash(pluginId, exception)
			return
		}

		writeException(exception)
		Sentry.captureException(exception)

		runCatching {
			val intent = Intent()
			intent.action = CrashHandlerActivity.REPORT_ACTION
			intent.putExtra(
				CrashHandlerActivity.TRACE_KEY,
				exception.stackTraceToString(),
			)
			intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
			IDEApplication.instance.startActivity(intent)
		}.onFailure { error ->
			Sentry.captureException(error)
			logger.error("Unable to start crash handler activity", error)
		}

		IDEApplication.instance.uncaughtExceptionHandler?.uncaughtException(thread, exception)

		exitProcess(EXIT_CODE_CRASH)
	}

	/**
	 * On a wiped install a crash tells no one: no log, no report, no crash screen over the disguise (its
	 * trace names the user's files). The app ends without a word: a screen whose launch threw would never
	 * draw, and a touch would bring up "isn't responding", which names the app. The wipe runs in the
	 * disguise's process ([org.appdevforall.codeonthego.security.Wiper]), which this does not touch.
	 */
	fun endIfWiped() {
		if (Neutralization.isNeutralized(BaseApplication.baseInstance)) endSilently()
	}

	/** Ends the app without a word. A test replaces it. */
	@VisibleForTesting
	internal var endSilently: () -> Unit = { exitProcess(EXIT_CODE_CRASH) }

	private fun handlePluginCrash(
		pluginId: String,
		exception: Throwable,
	) {
		runCatching {
			writeException(exception)

			Sentry.withScope { scope ->
				scope.setTag("plugin_crash", "true")
				scope.setTag("plugin_id", pluginId)
				Sentry.captureException(exception)
			}

			val pluginManager = PluginManager.getInstance() ?: return
			val result = pluginManager.recordPluginCrash(pluginId)

			val wasDisabled = result is PluginManager.CrashResult.Disabled
			val crashCount =
				when (result) {
					is PluginManager.CrashResult.Recorded -> result.crashCount
					is PluginManager.CrashResult.Disabled -> pluginManager.crashTracker.getCrashCount(pluginId)
				}

			EventBus.getDefault().post(
				PluginCrashedEvent(pluginId, result.pluginName, crashCount, wasDisabled, exception.stackTraceToString()),
			)
			logger.warn("Plugin crash handled without killing process: {} (disabled={})", pluginId, wasDisabled)
		}.onFailure { e ->
			logger.error("Failed to handle plugin crash gracefully for: {}", pluginId, e)
		}
	}

	private var lastPluginCrashTime = 0L

	private fun installPluginCrashLooperGuard() {
		Handler(Looper.getMainLooper()).post {
			while (true) {
				try {
					Looper.loop()
					break
				} catch (e: Throwable) {
					// On a wiped install, as any crash there: never returns.
					endIfWiped()
					val pluginId =
						runCatching {
							PluginManager.getInstance()?.let { pm ->
								pm.crashTracker.findPluginForStackTrace(
									e,
									pm.getLoadedPluginIds(),
								) { pm.getClassLoaderForPluginId(it) }
							}
						}.getOrNull()

					if (pluginId != null) {
						lastPluginCrashTime = System.currentTimeMillis()
						handlePluginCrash(pluginId, e)
					} else if (System.currentTimeMillis() - lastPluginCrashTime < COLLATERAL_CRASH_WINDOW_MS) {
						logger.warn("Suppressing collateral crash after recent plugin crash: {}", e.message)
					} else {
						handleUncaughtException(Thread.currentThread(), e)
						break
					}
				}
			}
		}
		logger.info("Plugin crash Looper guard installed on main thread")
	}

	private const val COLLATERAL_CRASH_WINDOW_MS = 3000L

	/** Where a crash's stack trace is written, beside the projects folder. A wipe shreds it. */
	internal fun crashLog(): File = File(FileUtil.getExternalStorageDir(), "idelog.txt")

	/**
	 * While Instant Wipe is on no crash is written: its stack trace names the user's projects and files,
	 * on shared storage any app with storage access can read. Settings that can't be read count as on.
	 */
	private val crashLogOff: Boolean
		get() = runCatching { !SecurityPreferences.readable || SecurityPreferences.instantWipeEnabled }.getOrDefault(true)

	/** Overwrites and deletes the crash log, as Instant Wipe is turned on (ADFA-6510). Off the main thread. */
	fun eraseCrashLog() {
		Thread({ runCatching { SecureShredder.shredFile(crashLog()) } }, "EraseCrashLog").start()
	}

	private fun writeException(throwable: Throwable?) =
		runCatching {
			if (crashLogOff) return@runCatching
			// ignore errors
			crashLog()
				.writer()
				.buffered()
				.use { outputStream ->
					outputStream.write(throwable?.stackTraceToString() ?: "")
				}
		}

	private fun startLogcatReader() {
		if (ideLogcatReader != null) {
			// already started
			return
		}

		logger.info("Starting logcat reader...")
		ideLogcatReader = IDELogcatReader().also { it.start() }
	}

	private fun stopLogcatReader() {
		logger.info("Stopping logcat reader...")
		ideLogcatReader?.stop()
		ideLogcatReader = null
	}

	/** [context], [endpointSource] and [keymapSource] are parameters only so a test can start the plugin system without the app. */
	@VisibleForTesting
	@OptIn(DelicateCoroutinesApi::class)
	internal fun initializePluginSystem(
		context: Context = application,
		// Before endpointSource, so a caller's trailing lambda still means the endpoint source.
		keymapSource: () -> KeymapSource = { get() },
		endpointSource: () -> DebuggerEndpointSource = { get() },
	) {
		try {
			logger.info("Initializing plugin system...")

			// Create a plugin logger adapter
			val pluginLogger =
				object : PluginLogger {
					override val pluginId = "system"

					override fun debug(message: String) = logger.debug(message)

					override fun debug(
						message: String,
						error: Throwable,
					) = logger.debug(message, error)

					override fun info(message: String) = logger.info(message)

					override fun info(
						message: String,
						error: Throwable,
					) = logger.info(message, error)

					override fun warn(message: String) = logger.warn(message)

					override fun warn(
						message: String,
						error: Throwable,
					) = logger.warn(message, error)

					override fun error(message: String) = logger.error(message)

					override fun error(
						message: String,
						error: Throwable,
					) = logger.error(message, error)
				}

			pluginManager =
				PluginManager.getInstance(
					context = context,
					eventBus = EventBus.getDefault(),
					logger = pluginLogger,
				)

			pluginManager?.setLanguageContributionsListener(PluginLanguageSupport::refresh)

			// Set up plugin service providers
			setupPluginServices(endpointSource, keymapSource)
			setupPluginInflationErrorHandler()

			// Load plugins asynchronously. The build's bundled add-ons are applied first, so the
			// synced set loads once (ADFA-7239).
			BundleSyncAtStart.begin()
			GlobalScope.launch {
				try {
					val manager = pluginManager
					if (manager != null) {
						// Under the load lock, as Add-ons Manager installs are: the sync replaces plugin files.
						manager.whileNotLoading { withContext(Dispatchers.IO) { BundleSyncAtStart.run(context, manager) } }
						BundleSyncAtStart.loading()
						// Every plugin that failed, bundled or not, for the error bar, read under the load
						// lock so another load can't change the list (ADFA-7383).
						manager.loadPlugins { recordLoadFailures(context, manager) }
					}
					EditorDecorationBridge.init()
					logger.info("Plugin system initialized successfully")
				} catch (e: Exception) {
					logger.error("Failed to load plugins", e)
				} finally {
					BundleSyncAtStart.end()
				}
			}
		} catch (e: Exception) {
			Sentry.captureException(e)
			logger.error("Failed to initialize plugin system", e)
			// No start-up coroutine will end the bundle check, so the screen in front must not wait for it.
			BundleSyncAtStart.end()
		}
	}

	/**
	 * Sets up the plugin service providers to integrate with AndroidIDE's actual systems.
	 */
	private fun setupPluginServices(
		endpointSource: () -> DebuggerEndpointSource,
		keymapSource: () -> KeymapSource,
	) {
		pluginManager?.let { manager ->
			manager.setActivityProvider { application.foregroundActivity }
			setupBuildServiceProviders()
			setupProjectManipulationProviders()
			IdeLogServiceImpl.getInstance().setLogReader(LogsProvider::read)
			installDebuggerEndpointSource(manager, endpointSource)
			installKeymapSource(manager, keymapSource)
			IdeTerminalServiceImpl.setSessionLauncher(PluginTerminalLauncher { application.foregroundActivity })
			logger.info("Plugin services configured successfully")
		}
	}

	/**
	 * Installs where every plugin's DebuggerEndpointService reads the SQLite debugger endpoints. The
	 * SQLite debugger is optional, so an Exception or LinkageError here, such as a binding that cannot
	 * be built or a different source already installed, is reported and the plugin system starts anyway:
	 * plugins load, and getEndpoints() throws IllegalStateException saying the endpoints are unavailable.
	 * Like the other host and plugin-system calls, this catches nothing else: a VirtualMachineError such
	 * as OutOfMemoryError propagates out of [initializePluginSystem].
	 */
	private fun installDebuggerEndpointSource(
		manager: PluginManager,
		endpointSource: () -> DebuggerEndpointSource,
	) {
		try {
			manager.installDebuggerEndpointSource(endpointSource())
		} catch (e: Exception) {
			reportEndpointSourceFailure(e)
		} catch (e: LinkageError) {
			reportEndpointSourceFailure(e)
		}
	}

	/**
	 * Installs where every plugin's IdeKeymapService reads and writes the keymap. Handled like
	 * [installDebuggerEndpointSource]: a failure is reported and plugins load anyway, and the
	 * service's calls then throw IllegalStateException saying the keymap is unavailable.
	 */
	private fun installKeymapSource(
		manager: PluginManager,
		keymapSource: () -> KeymapSource,
	) {
		try {
			manager.installKeymapSource(keymapSource())
		} catch (e: Exception) {
			reportKeymapSourceFailure(e)
		} catch (e: LinkageError) {
			reportKeymapSourceFailure(e)
		}
	}

	private fun reportKeymapSourceFailure(e: Throwable) {
		Sentry.captureException(e)
		logger.error("Could not set up the keymap for plugins; plugins load without it", e)
	}

	private fun reportEndpointSourceFailure(e: Throwable) {
		Sentry.captureException(e)
		logger.error("Could not set up the SQLite debugger endpoints for plugins; plugins load without them", e)
	}

	@OptIn(DelicateCoroutinesApi::class)
	private fun setupBuildServiceProviders() {
		val buildServiceImpl = IdeBuildServiceImpl.getInstance()

		// Provide runApp functionality
		buildServiceImpl.setRunAppProvider { callback ->
			logger.info("runApp provider called")
			PluginRunAppCoordinator.runApp(application.foregroundActivity, callback)
		}

		buildServiceImpl.setQuickBuildProvider(PluginQuickBuildCoordinator { application.foregroundActivity })

		// Provide gradle sync functionality
		buildServiceImpl.setGradleSyncProvider { callback ->
			GlobalScope.launch(Dispatchers.IO) {
				try {
					val buildService =
						Lookup
							.getDefault()
							.lookup(
								org.appdevforall.codeonthego.projects.builder.BuildService.KEY_BUILD_SERVICE,
							)
					if (buildService == null) {
						callback.onComplete(false, "Build service not available")
						return@launch
					}

					logger.info("Triggering Gradle sync via generateDebugSources task")
					val result = buildService.executeTasks(listOf("generateDebugSources")).get()

					if (result == null || !result.isSuccessful) {
						val errorMsg =
							when (val failure = result?.failure) {
								null -> "Unknown error"
								TaskExecutionResult.Failure.BUILD_IN_PROGRESS -> IdeBuildServiceImpl.BUILD_IN_PROGRESS_REASON
								else -> failure.toString()
							}
						logger.error("Gradle sync failed: {}", errorMsg)
						callback.onComplete(false, "Gradle sync failed: $errorMsg")
					} else {
						logger.info("Gradle sync completed successfully")
						callback.onComplete(true, "Gradle sync completed")
					}
				} catch (e: Exception) {
					logger.error("Failed to sync gradle", e)
					callback.onComplete(false, "Error: ${e.message}")
				}
			}
		}

		// Provide build output: the real log, or null when there is none. No status text -- the
		// consumer cannot tell a message from a log, so anything non-empty reads as build output.
		// No BuildService lookup either: the session file outlives the tooling server, and reading it
		// after a crashed build is precisely when the log is needed.
		buildServiceImpl.setBuildOutputProvider {
			try {
				BuildOutputProvider.getBuildOutputContent()
			} catch (e: Exception) {
				logger.error("Failed to read build output", e)
				null
			}
		}
	}

	private fun setupProjectManipulationProviders() {
		val manipulationServiceImpl =
			org.appdevforall.codeonthego.plugins.manager.services.IdeProjectManipulationServiceImpl
				.getInstance()

		// Provide dependency addition
		manipulationServiceImpl.setAddDependencyProvider { dependencyString, buildFilePath ->
			try {
				val buildFile = java.io.File(buildFilePath)
				if (!buildFile.exists() || !buildFile.isFile) {
					logger.warn("Build file not found: {}", buildFilePath)
					return@setAddDependencyProvider false
				}

				// Read the current file
				val content = buildFile.readText()

				// Check if dependency already exists
				if (content.contains(dependencyString, ignoreCase = false)) {
					logger.info("Dependency already present: {}", dependencyString)
					return@setAddDependencyProvider true
				}

				// Find the dependencies block and add the new dependency
				// Format: implementation("...") or api("...") etc.
				val lines = content.split("\n").toMutableList()
				var dependenciesBlockIndex = -1
				var insertIndex = -1

				// Find the dependencies { block
				for (i in lines.indices) {
					if (lines[i].contains("dependencies")) {
						dependenciesBlockIndex = i
						// Find the closing brace
						for (j in i + 1 until lines.size) {
							if (lines[j].trim().startsWith("}") && !lines[j].trim().startsWith("}")) {
								continue
							}
							if (lines[j].trim() == "}" || lines[j].trim().startsWith("}")) {
								insertIndex = j
								break
							}
						}
						break
					}
				}

				if (dependenciesBlockIndex >= 0 && insertIndex > dependenciesBlockIndex) {
					// Insert the new dependency before the closing brace
					val indentation = "    "
					val depLine = "${indentation}implementation(\"$dependencyString\")"
					lines.add(insertIndex, depLine)

					// Write back
					buildFile.writeText(lines.joinToString("\n"))
					logger.info("Successfully added dependency: {}", dependencyString)
					return@setAddDependencyProvider true
				} else {
					logger.warn("Could not find dependencies block in build file")
					return@setAddDependencyProvider false
				}
			} catch (e: Exception) {
				logger.error("Error adding dependency", e)
				false
			}
		}

		// Provide string resource addition
		manipulationServiceImpl.setAddStringResourceProvider { name, value ->
			// TODO: Implement string resource addition
			false
		}

		// Provide file deletion
		manipulationServiceImpl.setDeleteFileProvider { path ->
			// TODO: Implement file deletion
			false
		}
	}

	private fun setupPluginInflationErrorHandler() {
		PluginFragmentHelper.onPluginInflationError = { pluginId, error ->
			logger.error("Plugin layout inflation failed for: {}", pluginId, error)
			runCatching {
				val pm = PluginManager.getInstance() ?: return@runCatching
				val result = pm.recordPluginCrash(pluginId)
				val wasDisabled = result is PluginManager.CrashResult.Disabled
				val crashCount =
					when (result) {
						is PluginManager.CrashResult.Recorded -> result.crashCount
						is PluginManager.CrashResult.Disabled -> pm.crashTracker.getCrashCount(pluginId)
					}
				EventBus.getDefault().post(
					PluginCrashedEvent(pluginId, result.pluginName, crashCount, wasDisabled, error.stackTraceToString()),
				)
			}
		}
	}

	@Suppress("unused")
	@Subscribe(threadMode = ThreadMode.MAIN)
	fun onPrefChanged(event: PreferenceChangeEvent) {
		val enabled = event.value as? Boolean?
		if (event.key == DevOpsPreferences.KEY_DEVOPTS_DEBUGGING_DUMPLOGS) {
			if (enabled == true) {
				startLogcatReader()
			} else {
				stopLogcatReader()
			}
		} else if (event.key == GeneralPreferences.UI_MODE && GeneralPreferences.uiMode != AppCompatDelegate.getDefaultNightMode()) {
			AppCompatDelegate.setDefaultNightMode(GeneralPreferences.uiMode)
			EditorDecorationBridge.refresh()
		} else if (event.key == GeneralPreferences.SELECTED_LOCALE) {
			// Use empty locale list if the locale has been reset to 'System Default'
			val selectedLocale = GeneralPreferences.selectedLocale
			val localeListCompat =
				selectedLocale?.let {
					LocaleListCompat.create(LocaleProvider.getLocale(selectedLocale))
				} ?: LocaleListCompat.getEmptyLocaleList()

			AppCompatDelegate.setApplicationLocales(localeListCompat)
		}
	}
}
