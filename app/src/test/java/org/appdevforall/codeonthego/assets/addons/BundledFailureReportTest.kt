package org.appdevforall.codeonthego.assets.addons

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.appdevforall.codeonthego.utils.TrackedFlashbar
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import kotlin.coroutines.EmptyCoroutineContext

/**
 * The bundled plugin failures stay unreported until the user dismisses their bar (F30): a screen
 * recreated by a font scale change took the bar away, and the failures, already marked when the bar
 * appeared, never showed again.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BundledFailureReportTest {
	@get:Rule
	val tempFolder = TemporaryFolder()

	private lateinit var record: BundledAddonsRecord
	private val bars = ArrayList<FakeBar>()

	private class FakeBar(
		val failures: List<BundledPluginFailure>,
	) : TrackedFlashbar {
		/** Completed with true for the Dismiss button, false for a tap on the bar or a swipe. */
		val dismissed = CompletableDeferred<Boolean>()

		override suspend fun awaitShown() = true

		override suspend fun awaitDismissed() = dismissed.await()

		var dismissCalls = 0

		/** Set by a Dismiss tap whose exit animation has not ended yet. */
		var buttonTapped = false

		override fun dismissedByButton() = buttonTapped

		override fun dismiss() {
			dismissCalls++
			dismissed.complete(false)
		}
	}

	@Before
	fun setUp() {
		record = BundledAddonsRecord(File(tempFolder.root, "bundled_addons.properties"))
		record.write(BundledAddonsState("fp", listOf("com.example.one", "com.example.two")))
		record.recordFailures(mapOf("com.example.one" to "boom"))
		bars.clear()
	}

	private fun TestScope.startReport(): Job {
		val job = launch { record.reportFailures(EmptyCoroutineContext) { FakeBar(it).also(bars::add) } }
		runCurrent()
		return job
	}

	@Test
	fun `the failures stay unreported until the user dismisses the bar, so the next screen shows them again`() =
		runTest {
			val report = startReport()
			assertThat(bars).hasSize(1)
			assertWithMessage("failures marked reported while the bar is still up")
				.that(record.unreportedFailures())
				.containsExactly(BundledPluginFailure("com.example.one", "boom"))

			// The screen goes away with the bar up: its scope ends, and no dismiss callback fires.
			report.cancel()
			runCurrent()
			assertThat(record.unreportedFailures()).containsExactly(BundledPluginFailure("com.example.one", "boom"))

			val next = startReport()
			assertThat(bars).hasSize(2)
			assertThat(bars[1].failures).containsExactly(BundledPluginFailure("com.example.one", "boom"))
			next.cancel()
		}

	@Test
	fun `ending the report takes its bar away, so a covered screen leaves none behind the screen on top`() =
		runTest {
			val report = startReport()
			assertThat(bars.single().dismissCalls).isEqualTo(0)

			// Another screen covers this one: its report ends, as repeatOnLifecycle cancels it on pause.
			report.cancel()
			runCurrent()

			assertThat(bars.single().dismissCalls).isEqualTo(1)
			assertThat(record.unreportedFailures()).containsExactly(BundledPluginFailure("com.example.one", "boom"))
		}

	@Test
	fun `a Dismiss tap counts even if the screen goes away before the bar has finished going`() =
		runTest {
			val report = startReport()

			// Dismiss tapped, then a project opened over the screen during the exit animation.
			bars.single().buttonTapped = true
			report.cancel()
			runCurrent()

			assertThat(record.unreportedFailures()).isEmpty()
		}

	@Test
	fun `a bug while marking a Dismiss tap still takes the bar away`() =
		runTest {
			val markFails =
				object : FailureLog {
					override fun unreportedFailures() = record.unreportedFailures()

					override fun markReported(told: Collection<BundledPluginFailure>): List<BundledPluginFailure> =
						throw IllegalStateException("bug")
				}
			var thrown: Throwable? = null
			val report =
				launch {
					try {
						markFails.reportFailures(EmptyCoroutineContext) { FakeBar(it).also(bars::add) }
					} catch (e: IllegalStateException) {
						// CancellationException is an IllegalStateException too; keep only the bug.
						if (e.message != "bug") throw e
						thrown = e
					}
				}
			runCurrent()

			bars.single().buttonTapped = true
			report.cancel()
			runCurrent()

			assertWithMessage("bar left up behind the screen on top").that(bars.single().dismissCalls).isEqualTo(1)
			assertWithMessage("the bug was swallowed").that(thrown).isNotNull()
		}

	@Test
	fun `the report lasts while the bar is up, and dismissing it marks the failures reported`() =
		runTest {
			val report = startReport()
			assertWithMessage("report ended before the user dismissed the bar").that(report.isActive).isTrue()

			bars.single().dismissed.complete(true)
			runCurrent()

			assertThat(report.isCompleted).isTrue()
			assertThat(record.unreportedFailures()).isEmpty()
			startReport()
			assertWithMessage("a bar shown again after the user dismissed it").that(bars).hasSize(1)
		}

	@Test
	fun `closing the bar by a tap on it or a swipe leaves the failures unreported`() =
		runTest {
			val report = startReport()

			bars.single().dismissed.complete(false)
			runCurrent()

			assertThat(report.isCompleted).isTrue()
			assertWithMessage("failures marked reported although the Dismiss button was not used")
				.that(record.unreportedFailures())
				.containsExactly(BundledPluginFailure("com.example.one", "boom"))
			val next = startReport()
			assertThat(bars).hasSize(2)
			assertThat(bars[1].failures).containsExactly(BundledPluginFailure("com.example.one", "boom"))
			next.cancel()
		}

	@Test
	fun `a failure recorded while the bar is up stays unreported`() =
		runTest {
			startReport()
			record.recordFailures(mapOf("com.example.two" to "bang"))

			bars.single().dismissed.complete(true)
			runCurrent()

			assertThat(record.unreportedFailures()).containsExactly(BundledPluginFailure("com.example.two", "bang"))
		}

	@Test
	fun `no unreported failure shows no bar`() =
		runTest {
			record.markReported(record.unreportedFailures())

			val report = startReport()

			assertThat(bars).isEmpty()
			assertThat(report.isCompleted).isTrue()
		}

	@Test
	fun `a failure in both logs is listed once, and dismissing the bar marks it in both`() =
		runTest {
			val loads = PluginLoadFailureRecord(File(tempFolder.root, "plugin_load_failures.properties"))
			loads.update(mapOf("com.example.one" to "boom", "com.example.user" to "bad dex"))

			val report = launch { listOf(loads, record).reportFailures(EmptyCoroutineContext) { FakeBar(it).also(bars::add) } }
			runCurrent()
			assertThat(bars.single().failures)
				.containsExactly(BundledPluginFailure("com.example.one", "boom"), BundledPluginFailure("com.example.user", "bad dex"))

			bars.single().dismissed.complete(true)
			runCurrent()

			assertThat(report.isCompleted).isTrue()
			assertThat(loads.unreportedFailures()).isEmpty()
			assertThat(record.unreportedFailures()).isEmpty()
		}

	private class ThrowingLog(
		val error: Throwable,
	) : FailureLog {
		override fun unreportedFailures(): List<BundledPluginFailure> = throw error

		override fun markReported(told: Collection<BundledPluginFailure>): List<BundledPluginFailure> = throw error
	}

	@Test
	fun `a log that cannot be read is skipped, and the other log's failures still show and are marked`() =
		runTest {
			val unreadable = ThrowingLog(IOException("disk gone"))

			val report = launch { listOf(unreadable, record).reportFailures(EmptyCoroutineContext) { FakeBar(it).also(bars::add) } }
			runCurrent()
			assertThat(bars.single().failures).containsExactly(BundledPluginFailure("com.example.one", "boom"))

			bars.single().dismissed.complete(true)
			runCurrent()

			assertThat(report.isCompleted).isTrue()
			assertThat(record.unreportedFailures()).isEmpty()
		}

	@Test
	fun `an error other than a file error is not swallowed`() {
		val broken = ThrowingLog(IllegalStateException("bug"))

		// A bar already dismissed, so a regression that swallows the error ends at assertThrows
		// instead of hanging in awaitDismissed(). Not withTimeout: its CancellationException is an
		// IllegalStateException and would pass the assertion.
		assertThrows(IllegalStateException::class.java) {
			runBlocking {
				listOf(broken, record).reportFailures(EmptyCoroutineContext) {
					FakeBar(it).also { bar ->
						bars.add(bar)
						bar.dismissed.complete(false)
					}
				}
			}
		}
		assertThat(bars).isEmpty()
	}
}
