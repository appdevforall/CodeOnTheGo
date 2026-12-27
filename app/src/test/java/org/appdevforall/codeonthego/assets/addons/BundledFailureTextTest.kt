package org.appdevforall.codeonthego.assets.addons

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** The error bar's failure list stays short enough to fit the screen at 2x font scale (F08). */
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
	fun `cuts a long failure to one short line`() {
		val dexPath = (1..40).joinToString(":") { "/data/app/~~x$it/lib/arm64" }
		val line =
			"p: Error loading plugin: [ClassNotFoundException] Didn't find class \"a.B\" on path: " +
				"DexPathList[[zip file \"$dexPath\"]]\n\tat x.y"

		val text = boundedFailureList(listOf(line), ::more)

		assertThat(text).doesNotContain("\n")
		assertThat(text).hasLength(MAX_FAILURE_LINE_LENGTH)
		assertThat(text).startsWith("p: Error loading plugin: [ClassNotFoundException]")
		assertThat(text).endsWith("...")
	}
}
