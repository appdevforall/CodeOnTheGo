package org.appdevforall.codeonthego.analytics

import android.os.Bundle
import com.google.firebase.analytics.FirebaseAnalytics
import com.google.firebase.analytics.ktx.analytics
import com.google.firebase.ktx.Firebase
import org.appdevforall.codeonthego.analytics.gradle.BuildCompletedMetric
import org.appdevforall.codeonthego.analytics.gradle.BuildStartedMetric
import org.appdevforall.codeonthego.analytics.gradle.StrategySelectedMetric
import org.slf4j.LoggerFactory
import java.util.concurrent.TimeUnit

interface IAnalyticsManager {
	fun initialize()

	fun trackAppOpen()

	fun startSession()

	fun endSession()

	fun trackProjectOpened(projectPath: String)

	fun trackFeatureUsed(featureName: String)

	fun trackError(
		errorType: String,
		errorMessage: String,
	)

	fun setUserProperty(
		key: String,
		value: String,
	)

	fun trackScreenView(screenName: String)

	fun trackBuildRun(metric: BuildStartedMetric) = trackMetric(metric)

	fun trackGradleStrategySelected(metric: StrategySelectedMetric) = trackMetric(metric)

	fun trackBuildCompleted(metric: BuildCompletedMetric) = trackMetric(metric)

	fun trackDeepLink(metric: DeepLinkMetric) = trackMetric(metric)

	fun trackMetric(metric: Metric)
}

class AnalyticsManager : IAnalyticsManager {
	@Volatile
	private var consentGranted = false

	private val analytics: FirebaseAnalytics by lazy {
		Firebase.analytics.apply {
			setAnalyticsCollectionEnabled(consentGranted)
		}
	}

	private var sessionStartTime: Long = 0

	override fun initialize() {
		consentGranted = true
		ifAvailable("consent") { setAnalyticsCollectionEnabled(true) }
		trackAppOpen()
		startSession()
	}

	override fun trackAppOpen() {
		val bundle =
			Bundle().apply {
				putLong("timestamp", System.currentTimeMillis())
			}
		send("app_opened", bundle)

		val dauBundle =
			Bundle().apply {
				putLong("date", System.currentTimeMillis())
			}
		send("daily_active_user", dauBundle)
	}

	override fun startSession() {
		sessionStartTime = System.currentTimeMillis()
		val bundle =
			Bundle().apply {
				putLong("timestamp", sessionStartTime)
			}
		send("session_started", bundle)
	}

	override fun endSession() {
		if (sessionStartTime > 0) {
			val sessionDuration = System.currentTimeMillis() - sessionStartTime
			val durationInMinutes = TimeUnit.MILLISECONDS.toMinutes(sessionDuration)

			val endBundle =
				Bundle().apply {
					putLong("duration_ms", sessionDuration)
					putLong("duration_minutes", durationInMinutes)
				}
			send("session_ended", endBundle)

			val stickinessBundle =
				Bundle().apply {
					putLong("session_minutes", durationInMinutes)
					putLong("timestamp", System.currentTimeMillis())
				}
			send("time_spent_in_app", stickinessBundle)

			sessionStartTime = 0
		}
	}

	override fun trackProjectOpened(projectPath: String) {
		val bundle =
			Bundle().apply {
				putLong("project_hash", projectPath.hashCode().toLong())
				putLong("timestamp", System.currentTimeMillis())
			}
		send("project_opened", bundle)
	}

	override fun trackFeatureUsed(featureName: String) {
		val bundle =
			Bundle().apply {
				putString("feature_name", featureName)
				putLong("timestamp", System.currentTimeMillis())
			}
		send("feature_used", bundle)
	}

	override fun trackError(
		errorType: String,
		errorMessage: String,
	) {
		val bundle =
			Bundle().apply {
				putString("error_type", errorType)
				putLong("error_hash", errorMessage.hashCode().toLong())
				putLong("timestamp", System.currentTimeMillis())
			}
		send("app_error", bundle)
	}

	override fun setUserProperty(
		key: String,
		value: String,
	) {
		ifAvailable(key) { setUserProperty(key, value) }
	}

	override fun trackScreenView(screenName: String) {
		val bundle =
			Bundle().apply {
				putString(FirebaseAnalytics.Param.SCREEN_NAME, screenName)
				putString(FirebaseAnalytics.Param.SCREEN_CLASS, screenName)
			}
		send(FirebaseAnalytics.Event.SCREEN_VIEW, bundle)
	}

	override fun trackMetric(metric: Metric) {
		val bundle = metric.asBundle()
		bundle.putLong("timestamp", System.currentTimeMillis())

		send(metric.eventName, bundle)
	}

	private fun send(
		event: String,
		bundle: Bundle,
	) = ifAvailable(event) { logEvent(event, bundle) }

	/**
	 * Reaching [analytics] throws when the default FirebaseApp was never initialized in this process, as when
	 * Android restarts a process it has just seen end. Measuring a feature must never be able to break it:
	 * DeepLinkActivity is exported and logs before it does anything else, and the last project opens again
	 * right after Instant Hide's exit gesture. So a lost [what] is only logged, here, for every caller.
	 */
	private fun ifAvailable(
		what: String,
		use: FirebaseAnalytics.() -> Unit,
	) {
		try {
			analytics.use()
		} catch (e: IllegalStateException) {
			log.warn("Dropping {}: analytics unavailable.", what, e)
		}
	}

	private companion object {
		private val log = LoggerFactory.getLogger(AnalyticsManager::class.java)
	}
}
