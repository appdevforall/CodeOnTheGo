package org.appdevforall.codeonthego.tooling.impl.util

import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import org.appdevforall.codeonthego.tooling.api.messages.ClientGradleBuildConfig
import org.appdevforall.codeonthego.tooling.api.messages.GradleBuildParams
import org.gradle.tooling.BuildLauncher
import org.gradle.tooling.events.OperationType
import org.gradle.tooling.events.ProgressListener
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.JUnit4

/**
 * The argument order [configureFrom] gives a launcher. A task option such as `--tests` only binds
 * to a task named before it in the arguments; with the task in `forTasks` instead, Gradle rejects
 * it as "Unknown command-line option '--tests'" (ADFA-6337).
 */
@RunWith(JUnit4::class)
class GradleBuildExtsTest {
	private val arguments = mutableListOf<String>()

	private val launcher =
		mockk<BuildLauncher>(relaxed = true).also { launcher ->
			// A relaxed mock answers the generic setters with the wrong type; they return the launcher.
			every { launcher.setStandardError(any()) } returns launcher
			every { launcher.setStandardOutput(any()) } returns launcher
			every { launcher.setStandardInput(any()) } returns launcher
			every {
				launcher.addProgressListener(any<ProgressListener>(), any<Set<OperationType>>())
			} returns launcher
			every { launcher.addJvmArguments(any<Iterable<String>>()) } returns launcher
			every { launcher.addArguments(any<Iterable<String>>()) } answers {
				arguments += firstArg<Iterable<String>>()
				launcher
			}
		}

	@Test
	fun givenTasksAndATaskOption_whenConfiguring_thenTheTasksComeBetweenClientAndBuildArguments() {
		launcher.configureFrom(
			clientConfig = ClientGradleBuildConfig(GradleBuildParams(gradleArgs = listOf("--offline"))),
			buildParams = GradleBuildParams(gradleArgs = listOf("--tests", "com.example.FooTest")),
			tasks = listOf(":app:testDebugUnitTest"),
		)

		assertThat(arguments)
			.containsExactly("--offline", ":app:testDebugUnitTest", "--tests", "com.example.FooTest")
			.inOrder()
	}

	@Test
	fun givenBlankTasks_whenConfiguring_thenTheyAreDropped() {
		launcher.configureFrom(
			buildParams = GradleBuildParams(gradleArgs = listOf("--info")),
			tasks = listOf("build", " "),
		)

		assertThat(arguments).containsExactly("build", "--info").inOrder()
	}

	@Test
	fun givenNoTasks_whenConfiguring_thenOnlyTheArgumentsArePassed() {
		launcher.configureFrom(buildParams = GradleBuildParams(gradleArgs = listOf("-Pa=b")))

		assertThat(arguments).containsExactly("-Pa=b")
	}

	@Test
	fun givenALimitAndACallersMaxWorkers_whenConfiguring_thenTheSmallerIsPassedOnce() {
		assertThat(
			argumentsWithLimit(2, "--max-workers=6", "--info"),
		).containsExactly("--offline", "--max-workers=2", "build", "--info").inOrder()
		assertThat(argumentsWithLimit(2, "--max-workers", "6", "--info"))
			.containsExactly("--offline", "--max-workers=2", "build", "--info")
			.inOrder()
		assertThat(argumentsWithLimit(4, "--max-workers=1")).containsExactly("--offline", "--max-workers=1", "build").inOrder()
	}

	@Test
	fun givenALimitOrACallersMaxWorkersAlone_whenConfiguring_thenItIsPassedAsGiven() {
		assertThat(argumentsWithLimit(2, "--info")).containsExactly("--max-workers=2", "--offline", "build", "--info").inOrder()
		assertThat(argumentsWithLimit(null, "--max-workers", "6")).containsExactly("--offline", "build", "--max-workers", "6").inOrder()
	}

	@Test
	fun givenACallersMaxWorkersThatIsNoNumber_whenConfiguring_thenOnlyItReachesGradle() {
		assertThat(argumentsWithLimit(2, "--max-workers=all")).containsExactly("--offline", "build", "--max-workers=all").inOrder()
	}

	private fun argumentsWithLimit(
		limit: Int?,
		vararg callerArgs: String,
	): List<String> {
		arguments.clear()
		val clientArgs = listOfNotNull(limit?.let { "--max-workers=$it" }, "--offline")
		launcher.configureFrom(
			clientConfig = ClientGradleBuildConfig(GradleBuildParams(gradleArgs = clientArgs)),
			buildParams = GradleBuildParams(gradleArgs = callerArgs.toList()),
			tasks = listOf("build"),
		)
		return arguments.toList()
	}

	@Test
	fun givenAnyConfig_whenConfiguring_thenItReturnsTheListenerItAdded() {
		val listener = slot<ProgressListener>()
		val types = slot<Set<OperationType>>()
		every { launcher.addProgressListener(capture(listener), capture(types)) } returns launcher

		val returned = launcher.configureFrom()

		assertThat(returned).isSameInstanceAs(listener.captured)
		// No transform events: library transforms never produce them, so the cache is counted instead.
		assertThat(types.captured).containsExactly(OperationType.TASK, OperationType.PROJECT_CONFIGURATION)
	}
}
