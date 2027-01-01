package org.appdevforall.codeonthego.app

import com.google.common.truth.Truth.assertThat
import io.sentry.Sentry
import io.sentry.SentryEvent
import io.sentry.SentryLogEvent
import io.sentry.SentryOptions
import io.sentry.android.core.SentryAndroid
import io.sentry.android.core.SentryLogcatAdapter
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Log lines sent as events of their own used up the GlitchTip quota, and crash reports were dropped (ADFA-7976). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = BaseApplication::class)
class LogLinesStayOffGlitchTipTest {
	@After
	fun closeSentry() = Sentry.close()

	@Test
	fun `a logcat line is attached to the next crash report and not sent as a log event`() {
		val logs = mutableListOf<SentryLogEvent>()
		val events = mutableListOf<SentryEvent>()
		// Reads the app's own manifest. Both callbacks return null, so nothing leaves the test.
		SentryAndroid.init(RuntimeEnvironment.getApplication()) { options ->
			options.dsn = "https://key@localhost/1"
			options.logs.beforeSend =
				SentryOptions.Logs.BeforeSendLogCallback { log ->
					logs += log
					null
				}
			options.beforeSend =
				SentryOptions.BeforeSendCallback { event, _ ->
					events += event
					null
				}
		}

		// The Sentry Gradle plugin turns each Log.w call into this one.
		SentryLogcatAdapter.w("Tag", "a warning")
		Sentry.captureException(IllegalStateException("crash"))

		assertThat(logs).isEmpty()
		assertThat(events.single().breadcrumbs!!.map { it.message }).contains("a warning")
	}
}
