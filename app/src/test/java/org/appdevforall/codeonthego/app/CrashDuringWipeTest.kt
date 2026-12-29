package org.appdevforall.codeonthego.app

import androidx.preference.PreferenceManager
import com.google.common.truth.Truth.assertThat
import io.sentry.EventProcessor
import io.sentry.Hint
import io.sentry.SentryEvent
import io.sentry.SentryLogEvent
import io.sentry.SentryLogLevel
import io.sentry.SentryOptions
import io.sentry.protocol.SentryId
import org.appdevforall.codeonthego.preferences.internal.SecurityPreferences
import org.appdevforall.codeonthego.security.Neutralization
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** A crash on a wiped install, or while Instant Wipe is on, must not tell anyone what was on the phone. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = BaseApplication::class)
class CrashDuringWipeTest {
	private val app get() = RuntimeEnvironment.getApplication()
	private val log = CredentialProtectedApplicationLoader.crashLog()
	private val originalEnd = CredentialProtectedApplicationLoader.endSilently

	private class Ended : RuntimeException()

	// The build sets unit-test mode, where the handler only logs (ADFA-7339); these tests need the real one.
	private var previousTestMode: String? = null

	@Before
	fun clean() {
		previousTestMode = System.clearProperty("androidide.test.mode")
		log.delete()
		CredentialProtectedApplicationLoader.endSilently = { throw Ended() }
	}

	@After
	fun restore() {
		previousTestMode?.let { System.setProperty("androidide.test.mode", it) }
		CredentialProtectedApplicationLoader.endSilently = originalEnd
		PreferenceManager
			.getDefaultSharedPreferences(app)
			.edit()
			.clear()
			.commit()
	}

	// Without the IDE application this test lacks, the handler throws once it has written the trace,
	// where it would start the crash screen and end the process. The trace is what is checked.
	private fun crash() =
		runCatching {
			CredentialProtectedApplicationLoader.handleUncaughtException(
				Thread(),
				IllegalStateException("/sdcard/CodeOnTheGoProjects/MyApp/Secret.kt"),
			)
		}.exceptionOrNull()

	@Test
	fun `a crash on a wiped install writes no trace and ends the app without a word`() {
		Neutralization.markNeutralized(app)

		assertThat(crash()).isInstanceOf(Ended::class.java)
		assertThat(log.exists()).isFalse()
		assertThat(shadowOf(app).nextStartedActivity).isNull()
	}

	@Test
	fun `while Instant Wipe is on a crash writes no trace, and with it off one does`() {
		SecurityPreferences.instantWipeEnabled = true
		crash()
		assertThat(log.exists()).isFalse()

		SecurityPreferences.instantWipeEnabled = false
		crash()
		assertThat(log.readText()).contains("Secret.kt")
	}

	@Test
	fun `turning Instant Wipe on erases the crash log`() {
		log.writeText("/sdcard/CodeOnTheGoProjects/MyApp/Secret.kt")

		CredentialProtectedApplicationLoader.eraseCrashLog()

		val deadline = System.currentTimeMillis() + 5_000
		while (log.exists() && System.currentTimeMillis() < deadline) Thread.sleep(10)
		assertThat(log.exists()).isFalse()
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
