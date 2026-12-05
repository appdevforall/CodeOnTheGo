package com.itsaky.androidide.handlers.transform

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
		assertThat(strings.done("412")).isEqualTo("Preparing libraries: 412 done")
		assertThat(strings.minutesLeft(1)).isEqualTo("about 1 min left")
		assertThat(TransformStatusFormatter(strings, Locale.US).format(412, 1_277, 60_000L, TimeLeft.Minutes(5)))
			.isEqualTo("Preparing libraries: 412 of about 1,277, about 5 min left")
	}
}
