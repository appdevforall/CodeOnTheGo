package org.appdevforall.codeonthego.assets.addons

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** The error bar's failure list stays short enough to fit the screen at 2x font scale. */
class BundledFailureTextTest {
	private fun more(count: Int) = "and $count more"

	@Test
	fun `lists every failure when there are few`() {
		assertThat(boundedFailureList(listOf("a: x", "b: y"), ::more)).isEqualTo("a: x\nb: y")
	}

	@Test
	fun `counts the failures past the listed ones`() {
		val lines = (1..7).map { "plugin$it: failed" }

		val text = boundedFailureList(lines, ::more)

		assertThat(text.lines()).containsExactly("plugin1: failed", "plugin2: failed", "plugin3: failed", "and 4 more").inOrder()
	}

	@Test
	fun `keeps a missing class's name and drops the class loader's path list`() {
		val dexPath = (1..40).joinToString(":") { "/data/app/~~x$it/lib/arm64" }
		val line =
			"org.appdevforall.codeonthego.plugins.aiagentgemini: Error loading plugin: [ClassNotFoundException] " +
				"Didn't find class \"org.appdevforall.codeonthego.plugins.aiagentgemini.GeminiPlugin\" on path: " +
				"DexPathList[[zip file \"$dexPath\"]]\n\tat x.y"

		val text = boundedFailureList(listOf(line), ::more)

		assertThat(text).isEqualTo(
			"org.appdevforall.codeonthego.plugins.aiagentgemini: Error loading plugin: [ClassNotFoundException] " +
				"Didn't find class \"org.appdevforall.codeonthego.plugins.aiagentgemini.GeminiPlugin\"",
		)
	}

	@Test
	fun `shows a reason of ordinary length whole`() {
		val line = "org.appdevforall.codeonthego.plugins.aiagentgemini: ${BundledAddonInstaller.ONE_UNSIGNED}"

		assertThat(boundedFailureList(listOf(line), ::more)).isEqualTo(line)
	}

	@Test
	fun `cuts a line past the safety cap without splitting a character`() {
		// The cut at MAX_FAILURE_LINE_LENGTH - 3 falls between the two halves of the first emoji.
		val line = "p: " + "x".repeat(MAX_FAILURE_LINE_LENGTH - 7) + "\uD83D\uDE00".repeat(10)

		val text = boundedFailureList(listOf(line), ::more)

		assertThat(text).hasLength(MAX_FAILURE_LINE_LENGTH - 1)
		assertThat(text).endsWith("x...")
	}
}
