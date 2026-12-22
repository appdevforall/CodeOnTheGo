package org.appdevforall.codeonthego.app

import com.google.common.truth.Truth.assertThat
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
	fun `a crash once a wipe has started writes no trace and shows no crash screen`() {
		val log = CredentialProtectedApplicationLoader.crashLog()
		log.delete()
		Neutralization.markNeutralized(app)

		// Without the check the handler writes the trace, then throws on the IDE application this test
		// lacks, where it would start the crash screen and end the process. The trace is what is checked.
		runCatching {
			CredentialProtectedApplicationLoader.handleUncaughtException(
				Thread.currentThread(),
				IllegalStateException("/sdcard/CodeOnTheGoProjects/MyApp/Secret.kt"),
			)
		}

		assertThat(log.exists()).isFalse()
		assertThat(shadowOf(app).nextStartedActivity).isNull()
	}
}
