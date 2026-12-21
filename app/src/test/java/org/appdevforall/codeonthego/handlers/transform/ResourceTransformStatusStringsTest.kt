package org.appdevforall.codeonthego.handlers.transform

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ResourceTransformStatusStringsTest {
	private val strings = ResourceTransformStatusStrings(ApplicationProvider.getApplicationContext())

	@Test
	fun `each string takes the arguments the formatter passes`() {
		assertThat(strings.done("412")).isEqualTo("Preparing libraries: step 412 done")
		assertThat(strings.ofTotal("412", "1,277")).isEqualTo("Preparing libraries: step 412 of about 1,277")
		assertThat(strings.elapsed("1:05")).isEqualTo("1:05 elapsed")
		assertThat(strings.firstRun("0:03")).isEqualTo("0:03 elapsed (first run)")
		assertThat(strings.minutesLeft(1)).isEqualTo("about 1 min left")
		assertThat(strings.minutesLeft(5)).isEqualTo("about 5 min left")
		assertThat(strings.almostDone()).isEqualTo("almost done")
		assertThat(strings.line("Preparing libraries: step 412 done", "1:05 elapsed"))
			.isEqualTo("Preparing libraries: step 412 done, 1:05 elapsed")
		assertThat(TransformStatusFormatter(strings, Locale.US).format(412, 1_277, 60_000L, TimeLeft.Minutes(5)))
			.isEqualTo("Preparing libraries: step 412 of about 1,277, about 5 min left")
	}
}
