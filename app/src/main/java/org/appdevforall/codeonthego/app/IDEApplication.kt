/*
 * This file is part of AndroidIDE.
 *
 * AndroidIDE is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * AndroidIDE is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 *
 */

package org.appdevforall.codeonthego.app

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.work.Configuration
import com.itsaky.androidide.treesitter.TreeSitter
import com.topjohnwu.superuser.Shell
import io.sentry.Sentry
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.BuildConfig
import org.appdevforall.codeonthego.commands.CommandRegistry
import org.appdevforall.codeonthego.commands.IdeCommands
import org.appdevforall.codeonthego.deeplink.PendingDeepLinkOpen
import org.appdevforall.codeonthego.di.coreModule
import org.appdevforall.codeonthego.di.pluginModule
import org.appdevforall.codeonthego.di.quickBuildModule
import org.appdevforall.codeonthego.di.templateModule
import org.appdevforall.codeonthego.editor.floating.registerInstantHide
import org.appdevforall.codeonthego.handlers.GlitchTipDiagnosticsContext
import org.appdevforall.codeonthego.launchershortcuts.AppShortcutPublisher
import org.appdevforall.codeonthego.launchershortcuts.LauncherShortcutHooks
import org.appdevforall.codeonthego.plugins.manager.core.PluginManager
import org.appdevforall.codeonthego.security.DisguiseProcess
import org.appdevforall.codeonthego.security.InstantHide
import org.appdevforall.codeonthego.security.Neutralization
import org.appdevforall.codeonthego.security.WipeService
import org.appdevforall.codeonthego.security.WipeServiceProvider
import org.appdevforall.codeonthego.utils.RecyclableObjectPool
import org.appdevforall.codeonthego.utils.VMUtils
import org.appdevforall.codeonthego.utils.isAtLeastR
import org.appdevforall.codeonthego.utils.isTestMode
import org.appdevforall.codeonthego.utils.isUnitTestMode
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.lsposed.hiddenapibypass.HiddenApiBypass
import org.slf4j.LoggerFactory
import java.io.File
import java.lang.Thread.UncaughtExceptionHandler
import kotlin.system.exitProcess

const val EXIT_CODE_CRASH = 1

/**
 * In a JVM unit test, logs [exception] and returns true, and the caller must then neither pass
 * the crash on nor exit. Robolectric creates many [IDEApplication] instances in one process, so
 * the saved previous handler can be another instance's, which loops until StackOverflowError,
 * and exitProcess would end every remaining test (ADFA-7339). A plain JVM only logs a
 * background thread's crash too. Always false on a device, including instrumented tests.
 */
internal fun logCrashInUnitTest(
	thread: Thread,
	exception: Throwable,
): Boolean {
	if (!isUnitTestMode()) return false
	LoggerFactory
		.getLogger(IDEApplication::class.java)
		.error("Uncaught exception on thread {} in a unit test", thread.name, exception)
	return true
}

class IDEApplication :
	BaseApplication(),
	Configuration.Provider,
	WipeServiceProvider,
	Application.ActivityLifecycleCallbacks by ActivityLifecycleCallbacksDelegate() {
	val coroutineScope = MainScope() + CoroutineName("ApplicationScope")

	/** Instant Wipe (ADFA-6510) entry point; resolved from `:security` surfaces via this Application. */
	override val wipeService: WipeService by lazy { AppWipeService(this) }

	internal var uncaughtExceptionHandler: UncaughtExceptionHandler? = null
	private var _foregroundActivity = MutableStateFlow<Activity?>(null)

	/**
	 * A [StateFlow] to publish updates about foreground activities in the IDE.
	 */
	val foregroundActivityState = _foregroundActivity.asStateFlow()

	/**
	 * The currently visible (foreground) activity.
	 */
	override val foregroundActivity: Activity?
		get() = foregroundActivityState.value

	private val deviceUnlockReceiver =
		object : BroadcastReceiver() {
			override fun onReceive(
				context: Context?,
				intent: Intent?,
			) {
				if (intent?.action == Intent.ACTION_USER_UNLOCKED) {
					runCatching { unregisterReceiver(this) }
					// Stamp the unlock time so GlitchTip's boot_mode context reflects the
					// live state and can report the direct-boot locked duration.
					GlitchTipDiagnosticsContext.onUserUnlocked()
					coroutineScope.launch(Dispatchers.Default) {
						logger.info("Device unlocked! Loading all components...")
						CredentialProtectedApplicationLoader.load(this@IDEApplication)
						startAppShortcuts()
					}
				}
			}
		}

	companion object {
		private val logger = LoggerFactory.getLogger(IDEApplication::class.java)

		const val GLITCHTIP_ENV_DEV = "development"
		const val GLITCHTIP_ENV_PROD = "production"

		@JvmStatic
		@SuppressLint("StaticFieldLeak")
		lateinit var instance: IDEApplication
			private set

		init {
			@Suppress("Deprecation")
			Shell.setDefaultBuilder(
				Shell.Builder
					.create()
					.setFlags(Shell.FLAG_REDIRECT_STDERR),
			)

			if (!VMUtils.isJvm && !isTestMode()) {
				// HiddenApiBypass.<clinit> reflectively resolves
				// sun.misc.Unsafe.getUnsafe(); under Robolectric the Android
				// shadow of Unsafe does not expose that method, so the call
				// throws NoSuchMethodException and poisons IDEApplication
				// static init for every unit test in this module.  The call
				// is only meaningful on a real Android device anyway.
				HiddenApiBypass.setHiddenApiExemptions("")

				try {
					if (isAtLeastR()) {
						System.loadLibrary("adb")
					}

					TreeSitter.loadLibrary()
				} catch (e: UnsatisfiedLinkError) {
					Sentry.captureException(e)
					logger.warn("Failed to load native libraries", e)
				}
			}

			RecyclableObjectPool.DEBUG = BuildConfig.DEBUG
		}

		@JvmStatic
		fun getPluginManager(): PluginManager? = CredentialProtectedApplicationLoader.pluginManager

		/**
		 * [Context.getFilesDir] does a real disk check (`File.exists()`) on every call, not just
		 * the first - callers on the main thread (e.g. Koin's [pluginModule] resolving on first
		 * navigation to the Add-ons Manager) trip StrictMode's DiskReadViolation. Cache it once,
		 * off-main, before Koin starts (see the `onCreate()` warmup) so later reads are a plain
		 * field access instead of a syscall, and pluginModule/templateModule can never be the
		 * first to trigger the underlying disk read.
		 */
		@JvmStatic
		val cachedFilesDir: File by lazy { instance.filesDir }
	}

	/**
	 * Only a *finishing* activity releases the reference here. A plain pause leaves the activity
	 * alive - backgrounded, or something drawn on top of it - and callers like FlashbarUtils'
	 * `withActivity` still need it; [onActivityDestroyed] covers the rest.
	 */
	override fun onActivityPaused(activity: Activity) {
		if (foregroundActivity == activity && activity.isFinishing) {
			logger.debug("foregroundActivity = null")
			_foregroundActivity.update { null }
		}
	}

	override fun onActivityResumed(activity: Activity) {
		logger.debug("foregroundActivity = {}", activity.javaClass)
		_foregroundActivity.update { activity }
	}

	/**
	 * [onActivityPaused] only clears the reference for *finishing* activities, so a rotation
	 * or a system kill would leave the destroyed activity retained by this global [StateFlow].
	 * The compare-and-set keeps an already-resumed successor (e.g. A finishes into B) in place.
	 */
	override fun onActivityDestroyed(activity: Activity) {
		if (_foregroundActivity.compareAndSet(activity, null)) {
			logger.debug("foregroundActivity = null (destroyed {})", activity.javaClass)
		}
	}

	@OptIn(DelicateCoroutinesApi::class)
	override fun onCreate() {
		instance = this
		if (DisguiseProcess.isApart(this)) {
			// The disguise's own process (ADFA-40) runs the game, and the wiper's (ADFA-6510) waits for a
			// wipe: nothing of the IDE, no components, no telemetry. A crash there ends it without a word:
			// the system's crash dialog would name the IDE.
			Thread.setDefaultUncaughtExceptionHandler { _, _ -> exitProcess(EXIT_CODE_CRASH) }
			super.onCreate()
			return
		}
		uncaughtExceptionHandler = Thread.getDefaultUncaughtExceptionHandler()
		Thread.setDefaultUncaughtExceptionHandler(::handleUncaughtException)

		super.onCreate()
		if (isUserUnlocked && Neutralization.isNeutralized(this)) {
			// A wiped install (ADFA-6510) runs nothing of the IDE, which would make folders again, the
			// projects folder among them: its first screen goes to the disguise, which finishes the wipe if
			// it was cut short, and ends this process.
			InstantHide.register(this) { _, _ -> }
			return
		}
		// Before any activity exists, so Samsung's shared clipboard manager
		// holds the Application (ADFA-7464).
		SamsungClipboardLeakFix.apply(this)
		registerActivityLifecycleCallbacks(this)
		// The launcher shortcuts go with every hide and wipe and come back when a hide ends (ADFA-7375); a
		// project switch the editor holds is dropped, so it cannot open as the editor closes.
		val shortcutHooks =
			LauncherShortcutHooks(
				publisher = { GlobalContext.get().get<AppShortcutPublisher>() },
				pendingOpen = { GlobalContext.get().get<PendingDeepLinkOpen>() },
			)
		// Instant Hide (ADFA-40) on every activity and floating window.
		registerInstantHide(
			this,
			coroutineScope,
			onConceal = { _, quiet -> shortcutHooks.conceal(quiet) },
			onReveal = { shortcutHooks.reveal() },
		)

		// @devs: looking to initialize a component at application startup?
		// first, decide whether the component you want to initialize can be
		// run in direct boot mode or not. If it can run in direct boot mode,
		// you can do the initialization in DeviceProtectedApplicationLoader.
		// Otherwise, you must do it in CredentialProtectedApplicationLoader.
		//
		// Components initialized in CredentialProtectedApplicationLoader may
		// not be initialized right away. This happens when the user reboots
		// their device but has not unlocked yet.
		//
		// Pay extra attention to what goes in DeviceProtectedApplicationLoader.
		// In case any of the components fail to initialize there, it may lead
		// to ANRs when the IDE is launched after device reboot.
		// https://appdevforall.atlassian.net/browse/ADFA-2026
		// https://appdevforall-inc-9p.sentry.io/issues/6860179170/events/7177c576e7b3491c9e9746c76f806d37/

		// Warm cachedFilesDir on an IO thread before Koin starts, so pluginModule/templateModule
		// (resolved on the main thread on first navigation to the Add-ons Manager) can never
		// race the disk read - see cachedFilesDir's doc. The disk access itself runs off-main;
		// this only blocks onCreate() waiting for that fast, one-time result. Only safe when
		// credential-protected storage is already unlocked - instance.filesDir uses the default
		// (credential-protected) Context and throws during Direct Boot. When locked, the warmup
		// instead runs from CredentialProtectedApplicationLoader.load(), which only proceeds once
		// that storage is confirmed accessible.
		if (isUserUnlocked) {
			runCatching { runBlocking(Dispatchers.IO) { cachedFilesDir } }
				.onFailure { logger.warn("Failed to warm cachedFilesDir; first read will hit disk", it) }
		}

		ensureKoinStarted()
		IdeCommands.registerAll(this, CommandRegistry.instance, GlobalContext.get())

		coroutineScope.launch(Dispatchers.Default) {
			// load common stuff, which doesn't depend on access to
			// credential protected storage
			DeviceProtectedApplicationLoader.load(instance)

			// if we can access credential-protected storage, then initialize
			// other components right away, otherwise wait for the user to unlock
			// the device
			if (isUserUnlocked) {
				CredentialProtectedApplicationLoader.load(instance)
				startAppShortcuts()
			} else {
				logger.info("Device in Direct Boot Mode: postponing initialization...")
				registerReceiver(deviceUnlockReceiver, IntentFilter(Intent.ACTION_USER_UNLOCKED))
			}
		}
	}

	override val workManagerConfiguration: Configuration
		get() = Configuration.Builder().build()

	// Needs the recent-projects database, which lives in credential-protected storage, so it starts
	// where that storage is first usable. Never allowed to stop the app from starting.
	private fun startAppShortcuts() {
		runCatching { GlobalContext.get().get<AppShortcutPublisher>().start() }
			.onFailure { logger.warn("Could not start the launcher shortcut publisher", it) }
	}

	private fun ensureKoinStarted() {
		runCatching { GlobalContext.get() }.getOrNull()?.let { return }
		startKoin {
			androidContext(this@IDEApplication)
			modules(coreModule, pluginModule, templateModule, quickBuildModule)
		}
	}

	private fun handleUncaughtException(
		thread: Thread,
		exception: Throwable,
	) {
		// First: the branches below log and report, and the one before unlock has no check of its own.
		CredentialProtectedApplicationLoader.endIfWiped()
		if (isNonFatalGcCleanupFailure(exception)) {
			logger.warn("Non-fatal: ZipFile GC cleanup failed with I/O error", exception)
			return
		}

		if (isFinalizerWatchdogTimeout(thread, exception)) {
			logger.warn("Non-fatal: FinalizerWatchdogDaemon timeout (suppressed crash)", exception)
			Sentry.captureException(exception)
			return
		}

		if (isUserUnlocked) {
			CredentialProtectedApplicationLoader.handleUncaughtException(thread, exception)
			return
		}

		DeviceProtectedApplicationLoader.handleUncaughtException(thread, exception)
	}

	private fun isNonFatalGcCleanupFailure(exception: Throwable): Boolean {
		if (exception !is java.io.UncheckedIOException) return false
		return exception.stackTrace.any {
			it.className.contains("CleanableResource") ||
				it.className.contains("PhantomCleanable")
		}
	}

	private fun isFinalizerWatchdogTimeout(
		thread: Thread,
		exception: Throwable,
	): Boolean {
		if (exception !is java.util.concurrent.TimeoutException) return false
		return thread.name.contains("FinalizerWatchdogDaemon") ||
			exception.stackTrace.any { it.className.contains("Daemons\$FinalizerWatchdogDaemon") }
	}
}
