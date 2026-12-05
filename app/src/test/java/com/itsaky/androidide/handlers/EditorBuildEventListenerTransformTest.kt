package com.itsaky.androidide.handlers

import com.google.common.truth.Truth.assertThat
import com.itsaky.androidide.activities.editor.EditorHandlerActivity
import com.itsaky.androidide.handlers.transform.TransformProgress
import com.itsaky.androidide.tooling.events.internal.DefaultOperationDescriptor
import com.itsaky.androidide.tooling.events.transform.TransformCountEvent
import com.itsaky.androidide.viewmodel.EditorViewModel
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class EditorBuildEventListenerTransformTest {
	private val progress = TransformProgress()
	private val viewModel = mockk<EditorViewModel>(relaxed = true).also { every { it.transformProgress } returns progress }
	private val activity = mockk<EditorHandlerActivity>(relaxed = true).also { every { it.editorViewModel } returns viewModel }
	private val listener = EditorBuildEventListener().also { it.setActivity(activity) }

	private fun count(n: Int) =
		TransformCountEvent(n, "Library transforms", 0L, DefaultOperationDescriptor("transforms", "Library transforms"))

	@Test
	fun `a transform count reaches the status line and is not a chart annotation`() {
		listener.onProgressEvent(count(5))
		assertThat(progress.lastCount).isEqualTo(5)
		verify(exactly = 1) { activity.setStatus(any<CharSequence>()) }
		verify(exactly = 0) { activity.recordMetricsAnnotation(any()) }
	}

	@Test
	fun `a count after Gradle's result line leaves the status line alone`() {
		listener.onOutput("BUILD SUCCESSFUL in 9m 1s")
		listener.onProgressEvent(count(5))
		verify(exactly = 1) { activity.setStatus(any<CharSequence>()) }
		verify { activity.setStatus("BUILD SUCCESSFUL in 9m 1s") }
		assertThat(progress.lastCount).isEqualTo(5)
	}
}
