package org.appdevforall.codeonthego.app

import com.google.common.truth.Truth.assertThat
import io.sentry.EventProcessor
import io.sentry.Hint
import io.sentry.SentryEvent
import io.sentry.SentryLogEvent
import io.sentry.SentryLogLevel
import io.sentry.SentryOptions
import io.sentry.protocol.SentryId
import org.appdevforall.codeonthego.security.Neutralization
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** A crash while a wipe runs must not tell anyone what was on the phone, nor stop the wipe. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = BaseApplication::class)
class CrashDuringWipeTest {
	private val app get() = RuntimeEnvironment.getApplication()

	@Test
	fun `a crash off the main thread once a wipe has started writes no trace and ends nothing else`() {
		val log = CredentialProtectedApplicationLoader.crashLog()
		log.delete()
		Neutralization.markNeutralized(app)

		// Without the check the handler writes the trace, then throws on the IDE application this test
		// lacks, where it would start the crash screen and end the process. The trace is what is checked.
		runCatching {
			CredentialProtectedApplicationLoader.handleUncaughtException(
				// Not the main thread, which is this one: a crash there ends the app, and the test with it.
				Thread(),
				IllegalStateException("/sdcard/CodeOnTheGoProjects/MyApp/Secret.kt"),
			)
		}

		assertThat(log.exists()).isFalse()
		assertThat(shadowOf(app).nextStartedActivity).isNull()
	}

	@Test
	fun `behind the disguise no Sentry event leaves the phone`() {
		val options = SentryOptions()
		DeviceProtectedApplicationLoader.dropBehindDisguise(options, app)
		Neutralization.markNeutralized(app)

		val event = SentryEvent(IllegalStateException("/sdcard/CodeOnTheGoProjects/MyApp/Secret.kt"))
		val send = checkNotNull(options.beforeSend) { "no filter: every event is sent" }
		assertThat(send.execute(event, Hint())).isNull()
	}

	@Test
	fun `behind the disguise no later processor sees an event, and no log line leaves`() {
		val options = SentryOptions()
		val builtIn = options.eventProcessors.size
		DeviceProtectedApplicationLoader.dropBehindDisguise(options, app)
		// Registered after it, as the metrics attachment is, and as Sentry's screenshot is at init.
		var attached = false
		options.addEventProcessor(
			object : EventProcessor {
				override fun process(
					event: SentryEvent,
					hint: Hint,
				): SentryEvent = event.also { attached = true }
			},
		)
		Neutralization.markNeutralized(app)

		val sent =
			options.eventProcessors.drop(builtIn).fold<EventProcessor, SentryEvent?>(SentryEvent()) { event, processor ->
				event?.let { processor.process(it, Hint()) }
			}
		assertThat(sent).isNull()
		assertThat(attached).isFalse()
		val sendLog = checkNotNull(options.logs.beforeSend) { "no log filter: every log line is sent" }
		assertThat(sendLog.execute(SentryLogEvent(SentryId(), 0.0, "/sdcard/CodeOnTheGoProjects/MyApp", SentryLogLevel.WARN))).isNull()
	}
}
