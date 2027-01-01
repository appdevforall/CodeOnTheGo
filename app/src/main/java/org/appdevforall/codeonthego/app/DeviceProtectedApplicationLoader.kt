package org.appdevforall.codeonthego.app

import android.content.Context
import android.os.Build
import android.provider.Settings
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.termux.shared.reflection.ReflectionUtils
import io.github.rosemoe.sora.widget.schemes.EditorColorScheme
import io.sentry.Breadcrumb
import io.sentry.EventProcessor
import io.sentry.Hint
import io.sentry.Sentry
import io.sentry.SentryEvent
import io.sentry.SentryLevel
import io.sentry.SentryOptions
import io.sentry.android.core.SentryAndroid
import io.sentry.protocol.SentryTransaction
import io.sentry.protocol.User
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.manager.ShizukuSettings
import org.appdevforall.codeonthego.BuildConfig
import org.appdevforall.codeonthego.analytics.AttachedDevicesCollector
import org.appdevforall.codeonthego.analytics.AttachedDevicesMetric
import org.appdevforall.codeonthego.analytics.IAnalyticsManager
import org.appdevforall.codeonthego.app.strictmode.StrictModeConfig
import org.appdevforall.codeonthego.app.strictmode.StrictModeManager
import org.appdevforall.codeonthego.events.AppEventsIndex
import org.appdevforall.codeonthego.events.EditorEventsIndex
import org.appdevforall.codeonthego.events.LspApiEventsIndex
import org.appdevforall.codeonthego.events.LspJavaEventsIndex
import org.appdevforall.codeonthego.events.ProjectsApiEventsIndex
import org.appdevforall.codeonthego.handlers.CrashEventSubscriber
import org.appdevforall.codeonthego.handlers.GlitchTipDiagnosticsContext
import org.appdevforall.codeonthego.handlers.MetricsCrashAttachment
import org.appdevforall.codeonthego.logging.provider.IdeLogRouter
import org.appdevforall.codeonthego.preferences.internal.StatPreferences
import org.appdevforall.codeonthego.preferences.internal.TelemetryConsent
import org.appdevforall.codeonthego.security.Neutralization
import org.appdevforall.codeonthego.syntax.colorschemes.SchemeAndroidIDE
import org.appdevforall.codeonthego.ui.themes.IThemeManager
import org.appdevforall.codeonthego.utils.Environment
import org.appdevforall.codeonthego.utils.FeatureFlags
import org.appdevforall.codeonthego.utils.MetricsScratch
import org.greenrobot.eventbus.EventBus
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.slf4j.LoggerFactory
import org.slf4j.event.Level
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/**
 * @author Akash Yadav
 */
internal object DeviceProtectedApplicationLoader :
	ApplicationLoader,
	DefaultLifecycleObserver,
	KoinComponent {
	private val logger = LoggerFactory.getLogger(DeviceProtectedApplicationLoader::class.java)

	private val crashEventSubscriber = CrashEventSubscriber()
	val analyticsManager: IAnalyticsManager by inject()

	private val telemetryInitialized = AtomicBoolean(false)

	private const val KEY_LEGACY_PRIVACY_DISCLOSURE_SHOWN = "privacy.disclosure.shown"

	override suspend fun load(app: IDEApplication) {
		logger.info("Loading device protected storage context components...")

		runCatching {
			Environment.init(app)
		}

		runCatching {
			// try to initialize feature flags
			// this may fail when running in direct boot mode, so we wrap this
			// in runCatching and ignore errors, if any
			FeatureFlags.initialize()
		}

		// Enable StrictMode for debug builds
		StrictModeManager.install(
			StrictModeConfig(
				enabled = BuildConfig.DEBUG && !FeatureFlags.isPardonEnabled,
				isReprieveEnabled = true,
			),
		)

		migrateLegacyConsent(app)
		initTelemetryIfConsented(app)

		ShizukuSettings.initialize()

		EventBus
			.builder()
			.addIndex(AppEventsIndex())
			.addIndex(EditorEventsIndex())
			.addIndex(ProjectsApiEventsIndex())
			.addIndex(LspApiEventsIndex())
			.addIndex(LspJavaEventsIndex())
			.installDefaultEventBus(true)

		EventBus.getDefault().register(crashEventSubscriber)

		EditorColorScheme.setDefault(SchemeAndroidIDE.newInstance(null))

		ReflectionUtils.bypassHiddenAPIReflectionRestrictions()

		app.coroutineScope.launch(Dispatchers.IO) {
			IThemeManager.getInstance()
		}
	}

	suspend fun initTelemetryIfConsented(app: IDEApplication) {
		if (StatPreferences.telemetryConsent != TelemetryConsent.GRANTED) {
			logger.info("Telemetry not initialized (consent={})", StatPreferences.telemetryConsent)
			return
		}

		// Not while Instant Hide or Instant Wipe is on, whatever consent says: the decline it records may not have been
		// written, and the credential-protected phase, which writes it again, runs after this one. Nor
		// before the first unlock, when that can't be told: that phase starts telemetry then, if it may.
		// Nothing is logged: the line would name the feature.
		if (TelemetryOff.required) return

		if (!telemetryInitialized.compareAndSet(false, true)) {
			return
		}

		runCatching {
			// Initialize the Sentry SDK; it reports to our GlitchTip backend
			// (GlitchTip is Sentry-protocol-compatible), so the SDK types stay io.sentry.
			SentryAndroid.init(app) { options ->
				// First, so a step below that throws cannot leave Sentry running without it.
				dropBehindDisguise(options, app)

				options.environment =
					if (BuildConfig.DEBUG) IDEApplication.GLITCHTIP_ENV_DEV else IDEApplication.GLITCHTIP_ENV_PROD

				// Enrich every GlitchTip event with app-specific diagnostic context.
				GlitchTipDiagnosticsContext.install(options)

				// And with what the machine was doing in the minutes before it (ADFA-5526). The
				// destinations that snapshot writes into are taken now, while failing to get them is
				// survivable -- a crash handler is the wrong place to ask for memory.
				MetricsScratch.install()
				MetricsCrashAttachment.install(options, app)
			}

			// Forward INFO+ logs to GlitchTip as breadcrumbs (never as events; crash events are
			// only ever sent via explicit Sentry.captureException calls elsewhere). INFO matches
			// the old SentryAppender's setMinimumBreadcrumbLevel(Level.INFO) - that threshold is
			// independent of setMinimumLevel(Level.WARN), which only gated the separate
			// "Sentry Logs" feature, turned off in the manifest (ADFA-7976).
			IdeLogRouter.addSink { level, loggerName, message, _ ->
				if (level.toInt() >= Level.INFO.toInt()) {
					Sentry.addBreadcrumb(
						Breadcrumb().apply {
							category = loggerName
							this.message = message
							this.level =
								when (level) {
									Level.ERROR -> SentryLevel.ERROR
									Level.WARN -> SentryLevel.WARNING
									Level.INFO -> SentryLevel.INFO
									else -> SentryLevel.DEBUG
								}
						},
					)
				}
			}

			Sentry.setUser(
				User().apply {
					id = Settings.Secure.getString(app.contentResolver, Settings.Secure.ANDROID_ID)
					username = "${Build.MANUFACTURER} ${Build.MODEL}"
				},
			)
		}.onFailure {
			logger.error("Failed to initialize crash and log reporting", it)
		}

		// Instant Hide may have been turned on while Sentry started, after the check above. Its switch runs on
		// the main thread, so checking there again leaves no gap: a later switch turns off what started.
		val off =
			withContext(Dispatchers.Main) {
				TelemetryOff.required.also { if (it) TelemetryOff.apply() else initializeAnalytics() }
			}
		if (off) return

		trackAttachedDevicesMetric(app)
	}

	fun onTelemetryConsentGranted(app: IDEApplication) {
		app.coroutineScope.launch(Dispatchers.Default) {
			initTelemetryIfConsented(app)
		}
	}

	internal fun shouldMigrateLegacyConsent(
		currentConsent: TelemetryConsent,
		legacyDisclosureShown: Boolean,
	): Boolean = currentConsent == TelemetryConsent.UNSET && legacyDisclosureShown

	private fun migrateLegacyConsent(app: IDEApplication) {
		val legacyDisclosureShown =
			app.prefManager.getBoolean(KEY_LEGACY_PRIVACY_DISCLOSURE_SHOWN, false)
		if (shouldMigrateLegacyConsent(StatPreferences.telemetryConsent, legacyDisclosureShown)) {
			logger.info("Migrating legacy privacy disclosure acceptance to telemetry consent")
			StatPreferences.telemetryConsent = TelemetryConsent.GRANTED
		}
	}

	/**
	 * Behind the disguise nothing leaves the phone: a trace or a log line names the user's files. This
	 * also covers Sentry's own crash handler, which reports a crash before the app's handler sees it.
	 * The processor goes first, so no later one builds an attachment (a metrics file in the cache, a
	 * screenshot) for an event that is dropped.
	 */
	internal fun dropBehindDisguise(
		options: SentryOptions,
		app: Context,
	) {
		// An error counts as hidden: nothing leaves.
		val hidden = { runCatching { Neutralization.isNeutralized(app) }.getOrDefault(true) }
		options.addEventProcessor(
			object : EventProcessor {
				override fun process(
					event: SentryEvent,
					hint: Hint,
				): SentryEvent? = event.takeUnless { hidden() }

				override fun process(
					transaction: SentryTransaction,
					hint: Hint,
				): SentryTransaction? = transaction.takeUnless { hidden() }

				override fun getOrder(): Long = Long.MIN_VALUE
			},
		)
		options.beforeSend = SentryOptions.BeforeSendCallback { event, _ -> event.takeUnless { hidden() } }
		options.logs.beforeSend = SentryOptions.Logs.BeforeSendLogCallback { log -> log.takeUnless { hidden() } }
	}

	private fun initializeAnalytics() {
		try {
			ProcessLifecycleOwner.get().lifecycle.addObserver(this)
			analyticsManager.initialize()
			logger.info("Firebase Analytics initialized successfully")
		} catch (e: Exception) {
			logger.error("Failed to initialize Firebase Analytics", e)
		}
	}

	private fun trackAttachedDevicesMetric(app: IDEApplication) {
		try {
			analyticsManager.trackMetric(
				AttachedDevicesMetric(AttachedDevicesCollector.collect(app)),
			)
		} catch (e: Exception) {
			logger.error("Failed to report attached devices metric", e)
		}
	}

	fun handleUncaughtException(
		thread: Thread,
		exception: Throwable,
	) {
		if (logCrashInUnitTest(thread, exception)) return

		// we can't write logs to files, nor we can show the crash handler
		// activity to the user. Just report to GlitchTip and exit.

		Sentry.captureException(exception)
		IDEApplication.instance.uncaughtExceptionHandler?.uncaughtException(thread, exception)
		exitProcess(EXIT_CODE_CRASH)
	}

	override fun onStart(owner: LifecycleOwner) {
		super.onStart(owner)
		analyticsManager.startSession()
	}

	override fun onStop(owner: LifecycleOwner) {
		super.onStop(owner)
		analyticsManager.endSession()
	}
}
