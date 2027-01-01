package org.appdevforall.codeonthego.utils

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ExperimentsTest {
	@get:Rule
	val tempFolder = TemporaryFolder()

	private lateinit var originalResolver: (String) -> File

	@Before
	fun setUp() {
		originalResolver = FeatureFlags.flagFileResolver
		FeatureFlags.resetForTest()
		FeatureFlags.flagFileResolver = { name -> File(tempFolder.root, name) }
	}

	@After
	fun tearDown() {
		FeatureFlags.flagFileResolver = originalResolver
		FeatureFlags.resetForTest()
	}

	private fun experimentsOn() = Experiment.entries.filter(Experiments::isOn)

	@Test
	fun `experiments are on unless listed as off`() =
		runTest {
			tempFolder.newFile("CodeOnTheGo.exp").writeText("""{"PROFILER": "on", "QUICK_BUILD": "off", "GONE": "on"}""")
			FeatureFlags.initialize()

			assertThat(Experiments.enabled).isTrue()
			assertThat(experimentsOn()).containsExactlyElementsIn(Experiment.entries - Experiment.QUICK_BUILD)
		}

	@Test
	fun `a file that lists no experiments turns them all on`() =
		runTest {
			val file = tempFolder.newFile("CodeOnTheGo.exp")
			listOf("", "\n", "{}", "{\"GONE\": \"off\"}").forEach {
				file.writeText(it)
				FeatureFlags.resetForTest()
				FeatureFlags.initialize()

				assertWithMessage(it).that(experimentsOn()).containsExactlyElementsIn(Experiment.entries)
			}
		}

	@Test
	fun `a listed value other than on is off`() =
		runTest {
			val file = tempFolder.newFile("CodeOnTheGo.exp")
			listOf("\"off\"", "true", "null", "[\"on\"]").forEach {
				file.writeText("{\"PROFILER\": $it}")
				FeatureFlags.resetForTest()
				FeatureFlags.initialize()

				assertWithMessage(it).that(experimentsOn()).containsExactlyElementsIn(Experiment.entries - Experiment.PROFILER)
			}
		}

	@Test
	fun `a malformed file leaves only the overall switch on`() =
		runTest {
			val file = tempFolder.newFile("CodeOnTheGo.exp")
			val contents =
				listOf("{\"PROFILER\": \"o", "[\"PROFILER\"]", "PROFILER")
			contents.forEach {
				file.writeText(it)
				FeatureFlags.resetForTest()
				FeatureFlags.initialize()

				assertWithMessage(it).that(Experiments.enabled).isTrue()
				assertWithMessage(it).that(experimentsOn()).isEmpty()
			}
		}

	@Test
	fun `an unreadable experiments file does not drop the other flags`() =
		runTest {
			tempFolder.newFolder("CodeOnTheGo.exp")
			tempFolder.newFile("CodeOnTheGo.logd")
			FeatureFlags.initialize()

			assertThat(experimentsOn()).isEmpty()
			assertThat(FeatureFlags.isDebugLoggingEnabled).isTrue()
		}

	@Test
	fun `a saved selection applies at the next start, not to the running process`() =
		runTest {
			tempFolder.newFile("CodeOnTheGo.exp")
			FeatureFlags.initialize()

			assertThat(Experiments.save(setOf(Experiment.QUICK_BUILD))).isTrue()

			assertThat(experimentsOn()).containsExactlyElementsIn(Experiment.entries)
			assertThat(Experiments.saved()).containsExactly(Experiment.QUICK_BUILD)
			assertThat(tempFolder.root.list()).asList().containsExactly("CodeOnTheGo.exp")

			FeatureFlags.resetForTest()
			FeatureFlags.initialize()
			assertThat(experimentsOn()).containsExactly(Experiment.QUICK_BUILD)
		}

	@Test
	fun `a failed save reports it and keeps the old file`() =
		runTest {
			val file = tempFolder.newFile("CodeOnTheGo.exp").apply { writeText("""{"PROFILER": "on"}""") }
			FeatureFlags.flagFileResolver = { name ->
				if (name.endsWith(".tmp")) File(tempFolder.root, "missing/$name") else File(tempFolder.root, name)
			}

			assertThat(Experiments.save(emptySet())).isFalse()
			assertThat(file.readText()).isEqualTo("""{"PROFILER": "on"}""")
		}

	@Test
	fun `every experiment is off without the flag file`() =
		runTest {
			FeatureFlags.initialize()

			assertThat(Experiments.enabled).isFalse()
			Experiment.entries.forEach { assertWithMessage(it.name).that(Experiments.isOn(it)).isFalse() }
		}

	// The nightly stale-experiments job greps Experiment.kt for this pattern.
	@Test
	fun `every jira key is a single ADFA key`() {
		Experiment.entries.forEach { assertThat(it.jiraKey).matches("ADFA-[0-9]+") }
	}
}
