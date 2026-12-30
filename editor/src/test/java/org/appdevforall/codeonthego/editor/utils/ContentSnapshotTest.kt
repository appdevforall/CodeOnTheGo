package org.appdevforall.codeonthego.editor.utils

import com.google.common.truth.Truth.assertThat
import io.github.rosemoe.sora.text.Content
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** ADFA-7479: a save must know which text it wrote without keeping a copy of it. */
@RunWith(RobolectricTestRunner::class)
class ContentSnapshotTest {
	@Test
	fun `the same text matches, also in another content`() {
		val saved = Content("one\r\ntwo\n").snapshot()

		assertThat(saved.matches(Content("one\r\ntwo\n"))).isTrue()
	}

	@Test
	fun `a text of the same length but with another character or line break does not match`() {
		val saved = Content("one\ntwo").snapshot()

		assertThat(saved.matches(Content("one\ntwa"))).isFalse()
		assertThat(saved.matches(Content("one\rtwo"))).isFalse()
	}

	@Test
	fun `an edit stops the match and undoing it restores the match`() {
		val content = Content("one\ntwo")
		val saved = content.snapshot()

		content.insert(0, 0, "x")
		assertThat(saved.matches(content)).isFalse()

		content.delete(0, 0, 0, 1)
		assertThat(saved.matches(content)).isTrue()
	}
}
