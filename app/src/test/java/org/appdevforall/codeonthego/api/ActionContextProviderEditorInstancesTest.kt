package org.appdevforall.codeonthego.api

import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import org.appdevforall.codeonthego.activities.editor.EditorHandlerActivity
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * ADFA-3010 rule 5: a shortcut clears the task down to MainActivity only when no editor instance
 * exists that is not finishing, so the instance set must follow the editor's lifecycle.
 */
@RunWith(RobolectricTestRunner::class)
class ActionContextProviderEditorInstancesTest {
	private val created = mutableListOf<EditorHandlerActivity>()

	private fun editor(finishing: Boolean = false): EditorHandlerActivity =
		mockk<EditorHandlerActivity>(relaxed = true).also {
			every { it.isFinishing } returns finishing
			ActionContextProvider.editorCreated(it)
			created += it
		}

	@After
	fun tearDown() {
		created.forEach { ActionContextProvider.editorDestroyed(it) }
	}

	@Test
	fun `no editor instance until one is created, and none after it is destroyed`() {
		assertThat(ActionContextProvider.hasEditorInstance()).isFalse()
		val editor = editor()
		assertThat(ActionContextProvider.hasEditorInstance()).isTrue()
		ActionContextProvider.editorDestroyed(editor)
		assertThat(ActionContextProvider.hasEditorInstance()).isFalse()
	}

	@Test
	fun `an editor that is finishing does not count`() {
		editor(finishing = true)
		assertThat(ActionContextProvider.hasEditorInstance()).isFalse()
		editor()
		assertThat(ActionContextProvider.hasEditorInstance()).isTrue()
	}
}
