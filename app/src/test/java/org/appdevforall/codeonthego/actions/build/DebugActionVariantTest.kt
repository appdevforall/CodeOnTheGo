package org.appdevforall.codeonthego.actions.build

import android.app.Activity
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.unmockkStatic
import io.mockk.verify
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.activities.editor.EditorHandlerActivity
import org.appdevforall.codeonthego.project.AndroidModels
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.utils.flashError
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Only debuggable variants get the target runtime, so Debug must refuse a release one before it builds (ADFA-7162). */
@RunWith(RobolectricTestRunner::class)
class DebugActionVariantTest {
	private val activity = mockk<EditorHandlerActivity>(relaxed = true)

	@Before
	fun stubFlash() {
		mockkStatic(FLASHBAR_UTILS)
		every { any<Activity>().flashError(any<String>()) } just runs
		every { activity.getString(R.string.debug_err_release_variant, "demoRelease") } returns REFUSAL
	}

	@After
	fun tearDown() = unmockkStatic(FLASHBAR_UTILS)

	@Test
	fun `a release variant is refused with the reason`() {
		assertThat(resolve("demoRelease")).isNull()

		verify(exactly = 1) { activity.flashError(REFUSAL) }
	}

	@Test
	fun `a debug or custom variant is built as selected`() {
		assertThat(resolve("demoDebug")).isEqualTo("demoDebug")
		assertThat(resolve("staging")).isEqualTo("staging")

		verify(exactly = 0) { activity.flashError(any<String>()) }
	}

	private fun resolve(name: String): String? {
		val variant =
			AndroidModels.AndroidVariant
				.newBuilder()
				.setName(name)
				.buildPartial()
		return DebugAction(ApplicationProvider.getApplicationContext(), 0)
			.resolveBuildVariant(ActionData.create(activity), mockk(), variant)
			?.name
	}

	private companion object {
		const val FLASHBAR_UTILS = "org.appdevforall.codeonthego.utils.FlashbarActivityUtilsKt"
		const val REFUSAL = "release refused"
	}
}
