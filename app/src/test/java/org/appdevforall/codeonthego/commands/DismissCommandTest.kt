package org.appdevforall.codeonthego.commands

import android.app.Application
import android.content.Context
import android.view.KeyEvent
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.shortcuts.DefaultKeymap
import org.appdevforall.codeonthego.shortcuts.KeyDispatchRequest
import org.appdevforall.codeonthego.shortcuts.KeyModifiers
import org.appdevforall.codeonthego.shortcuts.KeyShortcutDispatcher
import org.appdevforall.codeonthego.shortcuts.Keymap
import org.appdevforall.codeonthego.shortcuts.Keystroke
import org.appdevforall.codeonthego.shortcuts.ShortcutContext
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Requirement: Esc closes only the first showing thing in the dismissible order, and passes
 * through untouched when nothing is showing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class DismissCommandTest {
	private class FakeDismissible(
		override var isShowing: Boolean,
	) : Dismissible {
		var dismissals = 0

		override fun dismiss() {
			dismissals++
			isShowing = false
		}
	}

	private val command = DismissCommand(title = "Dismiss")

	private val escape = Keystroke(KeyEvent.KEYCODE_ESCAPE, KeyModifiers(ctrl = false, shift = false, alt = false, meta = false))

	private fun contextWith(capabilities: List<Any>): CommandContext =
		CommandContext(ActionData.create(ApplicationProvider.getApplicationContext<Context>()), capabilities)

	private fun defaultsDispatcher(): KeyShortcutDispatcher {
		val keymap = Keymap.compose(listOf(DefaultKeymap.layer()))
		return KeyShortcutDispatcher({ keymap }, { id -> command.takeIf { it.id == id } })
	}

	private fun editorRequest(focus: TextFocus) =
		KeyDispatchRequest(ShortcutContext.EDITOR, hasModal = false, focusIsTextInput = focus == TextFocus.TEXT_INPUT)

	private enum class TextFocus { TEXT_INPUT, OTHER }

	@Test
	fun dismissClosesOnlyFirstShowing() {
		val hidden = FakeDismissible(isShowing = false)
		val first = FakeDismissible(isShowing = true)
		val second = FakeDismissible(isShowing = true)

		command.run(contextWith(listOf(hidden, first, second)), CommandArguments.EMPTY)

		assertThat(hidden.dismissals).isEqualTo(0)
		assertThat(first.dismissals).isEqualTo(1)
		assertThat(second.dismissals).isEqualTo(0)
	}

	@Test
	fun dismissDisabledWhenNothingShowing() {
		val capabilities = listOf(FakeDismissible(isShowing = false), FakeDismissible(isShowing = false))

		assertThat(command.isEnabled(contextWith(capabilities), CommandArguments.EMPTY)).isFalse()
	}

	@Test
	fun dismissDisabledWithNoDismissibles() {
		assertThat(command.isEnabled(contextWith(emptyList()), CommandArguments.EMPTY)).isFalse()
	}

	@Test
	fun escapePassesThroughWhenNothingShowing() {
		val hidden = FakeDismissible(isShowing = false)

		val consumed = defaultsDispatcher().dispatch(escape, editorRequest(TextFocus.OTHER)) { contextWith(listOf(hidden)) }

		assertThat(consumed).isFalse()
		assertThat(hidden.dismissals).isEqualTo(0)
	}

	@Test
	fun escapeWorksInTextInput() {
		val showing = FakeDismissible(isShowing = true)

		val consumed = defaultsDispatcher().dispatch(escape, editorRequest(TextFocus.TEXT_INPUT)) { contextWith(listOf(showing)) }

		assertThat(consumed).isTrue()
		assertThat(showing.dismissals).isEqualTo(1)
	}
}
