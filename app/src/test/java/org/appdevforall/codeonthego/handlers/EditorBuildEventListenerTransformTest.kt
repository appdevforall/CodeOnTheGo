package org.appdevforall.codeonthego.handlers

import android.app.Activity
import com.google.common.truth.Truth.assertThat
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.activities.editor.EditorHandlerActivity
import org.appdevforall.codeonthego.app.BaseApplication
import org.appdevforall.codeonthego.handlers.transform.TransformProgress
import org.appdevforall.codeonthego.tooling.api.messages.result.TaskExecutionResult
import org.appdevforall.codeonthego.tooling.events.internal.DefaultOperationDescriptor
import org.appdevforall.codeonthego.tooling.events.task.TaskOperationDescriptor
import org.appdevforall.codeonthego.tooling.events.task.TaskStartEvent
import org.appdevforall.codeonthego.tooling.events.transform.TransformCountEvent
import org.appdevforall.codeonthego.tooling.model.PluginIdentifier
import org.appdevforall.codeonthego.utils.flashError
import org.appdevforall.codeonthego.utils.flashSuccess
import org.appdevforall.codeonthego.viewmodel.EditorViewModel
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.Locale
import java.util.concurrent.TimeUnit

// BaseApplication, not IDEApplication: it sets up the preferences these tests use, without IDEApplication's
// start-up. That start-up registers subscribers on the static EventBus, so a later test's registration
// throws, and its crash handler ends the test JVM with exitProcess(1) (ADFA-7339).
@RunWith(RobolectricTestRunner::class)
@Config(application = BaseApplication::class)
class EditorBuildEventListenerTransformTest {
	private val progress = TransformProgress()
	private val viewModel = mockk<EditorViewModel>(relaxed = true).also { every { it.transformProgress } returns progress }
	private val activity =
		mockk<EditorHandlerActivity>(relaxed = true).also {
			every { it.editorViewModel } returns viewModel
			every { it.resources.configuration.locales[0] } returns Locale.US
		}
	private val listener = EditorBuildEventListener().also { it.setActivity(activity) }

	private fun taskStart() =
		TaskStartEvent(
			displayName = "Task :app:compileKotlin",
			eventTime = 0L,
			descriptor =
				TaskOperationDescriptor(
					dependencies = emptySet(),
					originPlugin = PluginIdentifier("org.gradle"),
					taskPath = ":app:compileKotlin",
					name = "compileKotlin",
					displayName = "Task :app:compileKotlin",
				),
		)

	/** Real-looking text, so a changed elapsed time changes the line; a relaxed mock's getString is always empty. */
	private fun stubStrings() {
		every { activity.getString(any(), *anyVararg()) } answers {
			val formatArgs = args.drop(1).flatMap { (it as? Array<*>)?.toList() ?: listOf(it) }
			"S$formatArgs"
		}
	}

	private fun statusLines(): List<String> {
		val lines = mutableListOf<CharSequence>()
		verify(atLeast = 0) { activity.setStatus(capture(lines)) }
		return lines.map { it.toString() }
	}

	private fun count(n: Int) =
		TransformCountEvent(n, "Library transforms", 0L, DefaultOperationDescriptor("transforms", "Library transforms"))

	@Test
	fun `a transform count reaches the status line`() {
		listener.onProgressEvent(count(5))
		assertThat(progress.lastCount).isEqualTo(5)
		verify(exactly = 1) { activity.setStatus(any<CharSequence>()) }
	}

	@Test
	fun `a count after Gradle's result line leaves the status line alone`() {
		listener.onOutput("BUILD SUCCESSFUL in 9m 1s")
		listener.onProgressEvent(count(5))
		verify(exactly = 1) { activity.setStatus(any<CharSequence>()) }
		verify { activity.setStatus("BUILD SUCCESSFUL in 9m 1s") }
		assertThat(progress.lastCount).isEqualTo(5)
	}

	@Test
	fun `the elapsed time keeps counting between counts`() {
		stubStrings()
		listener.onProgressEvent(count(5))
		ShadowLooper.idleMainLooper(5, TimeUnit.SECONDS)
		val lines = statusLines()
		assertThat(lines.size).isGreaterThan(1)
		assertThat(lines.last()).isNotEqualTo(lines.first())
		// One redraw would only reach 0:01; reaching 0:05 takes a redraw every second.
		assertThat(lines.last()).contains("0:05")
	}

	@Test
	fun `a task name stops the redraw`() {
		stubStrings()
		listener.onProgressEvent(count(5))
		listener.onProgressEvent(taskStart())
		ShadowLooper.idleMainLooper(3, TimeUnit.SECONDS)
		assertThat(statusLines().last()).isEqualTo("Task :app:compileKotlin")
	}

	@Test
	fun `a task name during the count's hold waits for the hold to end`() {
		stubStrings()
		listener.onProgressEvent(count(5))
		listener.onProgressEvent(taskStart())
		assertThat(statusLines().last()).startsWith("S")
		ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
		assertThat(statusLines().last()).startsWith("S")
		ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
		assertThat(statusLines().last()).isEqualTo("Task :app:compileKotlin")
	}

	@Test
	fun `a rising count extends the hold`() {
		stubStrings()
		listener.onProgressEvent(count(5))
		listener.onProgressEvent(taskStart())
		ShadowLooper.idleMainLooper(1500, TimeUnit.MILLISECONDS)
		listener.onProgressEvent(count(9))
		ShadowLooper.idleMainLooper(1500, TimeUnit.MILLISECONDS)
		assertThat(statusLines().last()).startsWith("S")
		ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
		assertThat(statusLines().last()).isEqualTo("Task :app:compileKotlin")
	}

	@Test
	fun `a task name after the hold shows at once`() {
		stubStrings()
		listener.onProgressEvent(count(5))
		ShadowLooper.idleMainLooper(3, TimeUnit.SECONDS)
		listener.onProgressEvent(taskStart())
		assertThat(statusLines().last()).isEqualTo("Task :app:compileKotlin")
	}

	@Test
	fun `Gradle's result line drops a held task name`() {
		stubStrings()
		listener.onProgressEvent(count(5))
		listener.onProgressEvent(taskStart())
		listener.onOutput("BUILD SUCCESSFUL in 40s")
		ShadowLooper.idleMainLooper(3, TimeUnit.SECONDS)
		assertThat(statusLines().last()).isEqualTo("BUILD SUCCESSFUL in 40s")
	}

	@Test
	fun `the redraw stops when the build ends`() {
		stubStrings()
		mockkStatic("org.appdevforall.codeonthego.utils.FlashbarActivityUtilsKt")
		try {
			every { any<Activity>().flashSuccess(any<Int>()) } just Runs
			listener.onProgressEvent(count(5))
			listener.onBuildSuccessful(emptyList())
		} finally {
			unmockkStatic("org.appdevforall.codeonthego.utils.FlashbarActivityUtilsKt")
		}
		val before = statusLines().size
		ShadowLooper.idleMainLooper(3, TimeUnit.SECONDS)
		assertThat(statusLines().size).isEqualTo(before)
	}

	@Test
	fun `a replacement activity gets its own strings on the next redraw`() {
		stubStrings()
		listener.onProgressEvent(count(5))
		val second =
			mockk<EditorHandlerActivity>(relaxed = true).also {
				every { it.editorViewModel } returns viewModel
				every { it.resources.configuration.locales[0] } returns Locale.US
				every { it.getString(any(), *anyVararg()) } answers {
					val formatArgs = args.drop(1).flatMap { (it as? Array<*>)?.toList() ?: listOf(it) }
					"SECOND$formatArgs"
				}
			}
		listener.setActivity(second)
		ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS)
		val lines = mutableListOf<CharSequence>()
		verify(atLeast = 1) { second.setStatus(capture(lines)) }
		assertThat(lines.last().toString()).startsWith("SECOND")
	}

	@Test
	fun `a failed build without a result line clears the transform line`() {
		stubStrings()
		every { activity.getString(R.string.build_status_failed) } returns "Build failed"
		mockkStatic("org.appdevforall.codeonthego.utils.FlashbarActivityUtilsKt")
		try {
			every { any<Activity>().flashError(any<Int>()) } just Runs
			listener.onProgressEvent(count(5))
			listener.onBuildFailed(emptyList(), TaskExecutionResult.Failure.UNKNOWN)
		} finally {
			unmockkStatic("org.appdevforall.codeonthego.utils.FlashbarActivityUtilsKt")
		}
		assertThat(statusLines().last()).isEqualTo("Build failed")
	}

	/** A recreated activity gets a new listener, so the old one hears no more callbacks; only the redraw can stop itself. */
	@Test
	fun `a destroyed activity stops the redraw and lets go of its strings`() {
		stubStrings()
		listener.onProgressEvent(count(5))
		ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
		assertThat(listener.holdsTransformStrings).isTrue()
		every { activity.isDestroyed } returns true
		val before = statusLines().size
		ShadowLooper.idleMainLooper(3, TimeUnit.SECONDS)
		assertThat(statusLines().size).isEqualTo(before)
		assertThat(listener.holdsTransformStrings).isFalse()
	}

	/** The hold ends at the same moment as a redraw and runs first, so the redraw's destroyed check comes too late. */
	@Test
	fun `a hold that ends after the activity is destroyed shows no held task name`() {
		stubStrings()
		listener.onProgressEvent(count(5))
		listener.onProgressEvent(taskStart())
		ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
		every { activity.isDestroyed } returns true
		ShadowLooper.idleMainLooper(3, TimeUnit.SECONDS)
		assertThat(statusLines()).doesNotContain("Task :app:compileKotlin")
		assertThat(listener.holdsTransformStrings).isFalse()
	}

	/** A count can reach the old listener after its activity is destroyed and before the new listener is registered. */
	@Test
	fun `a count for a destroyed activity is drawn once and never redrawn`() {
		stubStrings()
		every { activity.isDestroyed } returns true
		listener.onProgressEvent(count(5))
		ShadowLooper.idleMainLooper(3, TimeUnit.SECONDS)
		assertThat(statusLines()).hasSize(1)
		assertThat(listener.holdsTransformStrings).isFalse()
	}

	/** A tooling server that dies mid-build frees the slot but never sends the result line. */
	@Test
	fun `the redraw stops when the build slot frees without a result`() {
		stubStrings()
		var inProgress = true
		val slotListener = EditorBuildEventListener { inProgress }.also { it.setActivity(activity) }
		slotListener.onProgressEvent(count(5))
		ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS)
		val whileRunning = statusLines().size
		assertThat(whileRunning).isGreaterThan(1)
		inProgress = false
		ShadowLooper.idleMainLooper(3, TimeUnit.SECONDS)
		assertThat(statusLines().size).isEqualTo(whileRunning + 1)
		assertThat(statusLines().last()).isEmpty()
	}

	/** The slot frees off the main thread, so a redraw can blank the line before the queued failure callback runs. */
	@Test
	fun `a failure after the redraw blanked the line still says the build failed`() {
		stubStrings()
		every { activity.getString(R.string.build_status_failed) } returns "Build failed"
		var inProgress = true
		val slotListener = EditorBuildEventListener { inProgress }.also { it.setActivity(activity) }
		slotListener.onProgressEvent(count(5))
		ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS)
		inProgress = false
		ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS)
		assertThat(statusLines().last()).isEmpty()
		mockkStatic("org.appdevforall.codeonthego.utils.FlashbarActivityUtilsKt")
		try {
			every { any<Activity>().flashError(any<Int>()) } just Runs
			slotListener.onBuildFailed(emptyList(), TaskExecutionResult.Failure.UNKNOWN)
		} finally {
			unmockkStatic("org.appdevforall.codeonthego.utils.FlashbarActivityUtilsKt")
		}
		assertThat(statusLines().last()).isEqualTo("Build failed")
	}

	/**
	 * The slot frees off the main thread, so the final count, queued before onBuildSuccessful, can run after it frees.
	 * The result line is about to be handled, so the count is not drawn.
	 */
	@Test
	fun `a count after the build slot frees is recorded but not drawn`() {
		stubStrings()
		val idleListener = EditorBuildEventListener { false }.also { it.setActivity(activity) }
		idleListener.onProgressEvent(count(5))
		ShadowLooper.idleMainLooper(3, TimeUnit.SECONDS)
		assertThat(statusLines()).isEmpty()
		assertThat(idleListener.holdsTransformStrings).isFalse()
		assertThat(progress.lastCount).isEqualTo(5)
	}

	/** onBuildSuccessful stores the last recorded count as the total, so the late count must be the one saved. */
	@Test
	fun `onBuildSuccessful saves a count that arrived after the build slot freed`() {
		val idleListener = EditorBuildEventListener { false }.also { it.setActivity(activity) }
		var countWhenSaved = -1
		every { viewModel.saveTransformCount(any()) } answers { countWhenSaved = progress.lastCount }
		mockkStatic("org.appdevforall.codeonthego.utils.FlashbarActivityUtilsKt")
		try {
			every { any<Activity>().flashSuccess(any<Int>()) } just Runs
			idleListener.onProgressEvent(count(30))
			idleListener.onBuildSuccessful(emptyList())
		} finally {
			unmockkStatic("org.appdevforall.codeonthego.utils.FlashbarActivityUtilsKt")
		}
		assertThat(countWhenSaved).isEqualTo(30)
	}

	@Test
	fun `a success with the count still on screen says the build succeeded`() {
		stubStrings()
		every { activity.getString(R.string.build_status_sucess) } returns "Build successful"
		mockkStatic("org.appdevforall.codeonthego.utils.FlashbarActivityUtilsKt")
		try {
			every { any<Activity>().flashSuccess(any<Int>()) } just Runs
			listener.onProgressEvent(count(5))
			listener.onBuildSuccessful(emptyList())
		} finally {
			unmockkStatic("org.appdevforall.codeonthego.utils.FlashbarActivityUtilsKt")
		}
		assertThat(statusLines().last()).isEqualTo("Build successful")
	}

	@Test
	fun `a success after the redraw blanked the line says the build succeeded`() {
		stubStrings()
		every { activity.getString(R.string.build_status_sucess) } returns "Build successful"
		var inProgress = true
		val slotListener = EditorBuildEventListener { inProgress }.also { it.setActivity(activity) }
		slotListener.onProgressEvent(count(5))
		ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS)
		inProgress = false
		ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS)
		assertThat(statusLines().last()).isEmpty()
		mockkStatic("org.appdevforall.codeonthego.utils.FlashbarActivityUtilsKt")
		try {
			every { any<Activity>().flashSuccess(any<Int>()) } just Runs
			slotListener.onBuildSuccessful(emptyList())
		} finally {
			unmockkStatic("org.appdevforall.codeonthego.utils.FlashbarActivityUtilsKt")
		}
		assertThat(statusLines().last()).isEqualTo("Build successful")
	}

	@Test
	fun `a success after Gradle's result line keeps that line`() {
		stubStrings()
		every { activity.getString(R.string.build_status_sucess) } returns "Build successful"
		mockkStatic("org.appdevforall.codeonthego.utils.FlashbarActivityUtilsKt")
		try {
			every { any<Activity>().flashSuccess(any<Int>()) } just Runs
			listener.onOutput("BUILD SUCCESSFUL in 9m 1s")
			listener.onBuildSuccessful(emptyList())
		} finally {
			unmockkStatic("org.appdevforall.codeonthego.utils.FlashbarActivityUtilsKt")
		}
		assertThat(statusLines()).doesNotContain("Build successful")
		assertThat(statusLines().last()).isEqualTo("BUILD SUCCESSFUL in 9m 1s")
	}
}
