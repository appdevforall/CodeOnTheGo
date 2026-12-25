package org.appdevforall.codeonthego.shortcuts

import android.app.Application
import android.content.Context
import android.os.SystemClock
import android.view.KeyEvent
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.appdevforall.codeonthego.actions.ActionData
import org.appdevforall.codeonthego.commands.Command
import org.appdevforall.codeonthego.commands.CommandArgumentSchema
import org.appdevforall.codeonthego.commands.CommandArguments
import org.appdevforall.codeonthego.commands.CommandContext
import org.appdevforall.codeonthego.commands.CommandParameter
import org.appdevforall.codeonthego.commands.CommandParameterType
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Requirement: a key press runs the best-ranked enabled command bound to it in the active
 * contexts, and otherwise passes the key on.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class KeyShortcutDispatcherTest {
	private class RecordingCommand(
		override val id: String,
		override val argumentSchema: CommandArgumentSchema = CommandArgumentSchema.NONE,
	) : Command {
		var enabled = true
		var runs = 0

		override val title: String
			get() = id

		override fun isEnabled(
			context: CommandContext,
			arguments: CommandArguments,
		): Boolean = enabled

		override fun run(
			context: CommandContext,
			arguments: CommandArguments,
		) {
			runs++
		}
	}

	private val saveKey = Keystroke(KeyEvent.KEYCODE_S, KeyModifiers(ctrl = true, shift = false, alt = false, meta = false))
	private val kKey = Keystroke(KeyEvent.KEYCODE_K, KeyModifiers(ctrl = true, shift = false, alt = false, meta = false))

	private val editorScreen = KeyDispatchRequest(ShortcutContext.EDITOR, hasModal = false, focusIsTextInput = false)

	private var contextBuilds = 0

	private val commandContext: () -> CommandContext = {
		contextBuilds++
		CommandContext(ActionData.create(ApplicationProvider.getApplicationContext<Context>()), emptyList())
	}

	private fun binding(
		stroke: Keystroke,
		target: String,
		contexts: Set<ShortcutContext>,
	) = Keybinding(KeySequence(listOf(stroke)), target, emptyMap(), contexts, firesInTextInput = false)

	private fun layer(vararg bindings: Keybinding) = KeymapLayer("test", bindings.map { KeymapEntry.Add(it) })

	private fun dispatcher(
		layers: List<KeymapLayer>,
		commands: List<Command>,
	): KeyShortcutDispatcher {
		val keymap = Keymap.compose(layers)
		val byId = commands.associateBy { it.id }
		return KeyShortcutDispatcher({ keymap }, byId::get)
	}

	private fun ctrlSEvent(
		action: Int,
		repeatCount: Int,
	): KeyEvent {
		val now = SystemClock.uptimeMillis()
		return KeyEvent(now, now, action, KeyEvent.KEYCODE_S, repeatCount, KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON)
	}

	private fun ctrlMetaSEvent(): KeyEvent {
		val now = SystemClock.uptimeMillis()
		return KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_S, 0, KeyEvent.META_CTRL_ON or KeyEvent.META_META_ON)
	}

	@Test
	fun runsFirstEnabledCandidate() {
		val save = RecordingCommand("save")
		val dispatcher = dispatcher(listOf(layer(binding(saveKey, "save", setOf(ShortcutContext.EDITOR)))), listOf(save))

		val consumed = dispatcher.dispatch(saveKey, editorScreen, commandContext)

		assertThat(consumed).isTrue()
		assertThat(save.runs).isEqualTo(1)
	}

	@Test
	fun fallsThroughPastDisabled() {
		val lower = RecordingCommand("lower")
		val higher = RecordingCommand("higher").apply { enabled = false }
		val dispatcher =
			dispatcher(
				listOf(
					layer(binding(saveKey, "lower", setOf(ShortcutContext.EDITOR))),
					layer(binding(saveKey, "higher", setOf(ShortcutContext.EDITOR))),
				),
				listOf(lower, higher),
			)

		val consumed = dispatcher.dispatch(saveKey, editorScreen, commandContext)

		assertThat(consumed).isTrue()
		assertThat(higher.runs).isEqualTo(0)
		assertThat(lower.runs).isEqualTo(1)
	}

	@Test
	fun nothingEnabledPassesKeyThrough() {
		val save = RecordingCommand("save").apply { enabled = false }
		val dispatcher = dispatcher(listOf(layer(binding(saveKey, "save", setOf(ShortcutContext.EDITOR)))), listOf(save))

		val consumed = dispatcher.dispatch(saveKey, editorScreen, commandContext)

		assertThat(consumed).isFalse()
		assertThat(save.runs).isEqualTo(0)
	}

	@Test
	fun firstKeyDownFires() {
		val save = RecordingCommand("save")
		val dispatcher = dispatcher(listOf(layer(binding(saveKey, "save", setOf(ShortcutContext.EDITOR)))), listOf(save))

		val consumed = dispatcher.dispatch(ctrlSEvent(KeyEvent.ACTION_DOWN, 0), editorScreen, commandContext)

		assertThat(consumed).isTrue()
		assertThat(save.runs).isEqualTo(1)
	}

	@Test
	fun metaMustMatch() {
		val save = RecordingCommand("save")
		val dispatcher = dispatcher(listOf(layer(binding(saveKey, "save", setOf(ShortcutContext.EDITOR)))), listOf(save))

		val consumed = dispatcher.dispatch(ctrlMetaSEvent(), editorScreen, commandContext)

		assertThat(consumed).isFalse()
		assertThat(save.runs).isEqualTo(0)
	}

	@Test
	fun metaBindingFires() {
		val save = RecordingCommand("save")
		val ctrlMetaS = Keystroke(KeyEvent.KEYCODE_S, KeyModifiers(ctrl = true, shift = false, alt = false, meta = true))
		val dispatcher = dispatcher(listOf(layer(binding(ctrlMetaS, "save", setOf(ShortcutContext.EDITOR)))), listOf(save))

		val consumed = dispatcher.dispatch(ctrlMetaSEvent(), editorScreen, commandContext)

		assertThat(consumed).isTrue()
		assertThat(save.runs).isEqualTo(1)
	}

	@Test
	fun repeatEventsDoNotFire() {
		val save = RecordingCommand("save")
		val dispatcher = dispatcher(listOf(layer(binding(saveKey, "save", setOf(ShortcutContext.EDITOR)))), listOf(save))

		val consumed = dispatcher.dispatch(ctrlSEvent(KeyEvent.ACTION_DOWN, 1), editorScreen, commandContext)

		assertThat(consumed).isFalse()
		assertThat(save.runs).isEqualTo(0)
	}

	@Test
	fun keyUpDoesNotFire() {
		val save = RecordingCommand("save")
		val dispatcher = dispatcher(listOf(layer(binding(saveKey, "save", setOf(ShortcutContext.EDITOR)))), listOf(save))

		val consumed = dispatcher.dispatch(ctrlSEvent(KeyEvent.ACTION_UP, 0), editorScreen, commandContext)

		assertThat(consumed).isFalse()
		assertThat(save.runs).isEqualTo(0)
	}

	@Test
	fun modalBlocksEditorCommand() {
		val save = RecordingCommand("save")
		val dispatcher = dispatcher(listOf(layer(binding(saveKey, "save", setOf(ShortcutContext.EDITOR)))), listOf(save))
		val modalOverEditor = editorScreen.copy(hasModal = true)

		val consumed = dispatcher.dispatch(saveKey, modalOverEditor, commandContext)

		assertThat(consumed).isFalse()
		assertThat(save.runs).isEqualTo(0)
	}

	@Test
	fun textInputBlocksUnlessOptedIn() {
		val save = RecordingCommand("save")
		val optedIn = RecordingCommand("optedIn")
		val dispatcher =
			dispatcher(
				listOf(
					layer(
						binding(saveKey, "save", setOf(ShortcutContext.EDITOR)),
						binding(kKey, "optedIn", setOf(ShortcutContext.EDITOR)).copy(firesInTextInput = true),
					),
				),
				listOf(save, optedIn),
			)
		val typing = editorScreen.copy(focusIsTextInput = true)

		val saveConsumed = dispatcher.dispatch(saveKey, typing, commandContext)
		val optedInConsumed = dispatcher.dispatch(kKey, typing, commandContext)

		assertThat(saveConsumed).isFalse()
		assertThat(save.runs).isEqualTo(0)
		assertThat(optedInConsumed).isTrue()
		assertThat(optedIn.runs).isEqualTo(1)
	}

	@Test
	fun invalidArgumentsSkipCandidate() {
		val numberSchema =
			CommandArgumentSchema(listOf(CommandParameter("count", CommandParameterType.WholeNumber, isRequired = true)))
		val needsNumber = RecordingCommand("needsNumber", numberSchema)
		val fallback = RecordingCommand("fallback")
		val badArguments =
			binding(saveKey, "needsNumber", setOf(ShortcutContext.EDITOR)).copy(rawArguments = mapOf("count" to "many"))
		val dispatcher =
			dispatcher(
				listOf(
					layer(binding(saveKey, "fallback", setOf(ShortcutContext.EDITOR))),
					layer(badArguments),
				),
				listOf(needsNumber, fallback),
			)

		val consumed = dispatcher.dispatch(saveKey, editorScreen, commandContext)

		assertThat(consumed).isTrue()
		assertThat(needsNumber.runs).isEqualTo(0)
		assertThat(fallback.runs).isEqualTo(1)
	}

	@Test
	fun unresolvedTargetIsSkipped() {
		val fallback = RecordingCommand("fallback")
		val dispatcher =
			dispatcher(
				listOf(
					layer(binding(saveKey, "fallback", setOf(ShortcutContext.EDITOR))),
					layer(binding(saveKey, "missing", setOf(ShortcutContext.EDITOR))),
				),
				listOf(fallback),
			)

		val consumed = dispatcher.dispatch(saveKey, editorScreen, commandContext)

		assertThat(consumed).isTrue()
		assertThat(fallback.runs).isEqualTo(1)
	}

	@Test
	fun contextBuiltAtMostOnce() {
		val lower = RecordingCommand("lower")
		val higher = RecordingCommand("higher").apply { enabled = false }
		val dispatcher =
			dispatcher(
				listOf(
					layer(binding(saveKey, "lower", setOf(ShortcutContext.EDITOR))),
					layer(binding(saveKey, "higher", setOf(ShortcutContext.EDITOR))),
				),
				listOf(lower, higher),
			)

		dispatcher.dispatch(saveKey, editorScreen, commandContext)

		assertThat(contextBuilds).isEqualTo(1)
	}

	// Requirement: AltGr types characters, so an AltGr press never matches a binding, not even a plain-key one.
	@Test
	fun altGrPressPassesThrough() {
		val plainE = Keystroke(KeyEvent.KEYCODE_E, KeyModifiers.NONE)
		val command = RecordingCommand("e")
		val dispatcher = dispatcher(listOf(layer(binding(plainE, "e", setOf(ShortcutContext.EDITOR)))), listOf(command))
		val now = SystemClock.uptimeMillis()
		val altGrE = KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_E, 0, KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON)

		val consumed = dispatcher.dispatch(altGrE, editorScreen, commandContext)

		assertThat(consumed).isFalse()
		assertThat(command.runs).isEqualTo(0)
	}
}
