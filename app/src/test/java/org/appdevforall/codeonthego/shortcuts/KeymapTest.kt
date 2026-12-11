package org.appdevforall.codeonthego.shortcuts

import android.view.KeyEvent
import com.google.common.truth.Truth.assertThat
import org.junit.Test

class KeymapTest {
	private fun ctrl(code: Int) = Keystroke(code, KeyModifiers(ctrl = true, shift = false, alt = false, meta = false))

	private fun ctrlShift(code: Int) = Keystroke(code, KeyModifiers(ctrl = true, shift = true, alt = false, meta = false))

	private fun binding(
		stroke: Keystroke,
		target: String,
		contexts: Set<ShortcutContext>,
		firesInTextInput: Boolean = true,
	) = Keybinding(KeySequence(listOf(stroke)), target, emptyMap(), contexts, firesInTextInput)

	private fun add(
		stroke: Keystroke,
		target: String,
		contexts: Set<ShortcutContext>,
		firesInTextInput: Boolean = true,
	) = KeymapEntry.Add(binding(stroke, target, contexts, firesInTextInput))

	private fun remove(
		stroke: Keystroke,
		target: String,
		contexts: Set<ShortcutContext>?,
	) = KeymapEntry.Remove(KeySequence(listOf(stroke)), target, contexts)

	private fun layer(vararg entries: KeymapEntry) = KeymapLayer("layer", entries.toList())

	private val saveKey = ctrl(KeyEvent.KEYCODE_S)
	private val kKey = ctrl(KeyEvent.KEYCODE_K)
	private val wKey = ctrl(KeyEvent.KEYCODE_W)

	@Test
	fun laterLayerBeatsMoreSpecificContext() {
		val keymap =
			Keymap.compose(
				listOf(
					layer(add(saveKey, "save", setOf(ShortcutContext.EDITOR))),
					layer(add(saveKey, "x", setOf(ShortcutContext.APP_GLOBAL))),
				),
			)

		val result = keymap.candidates(saveKey, setOf(ShortcutContext.APP_GLOBAL, ShortcutContext.EDITOR), false)

		assertThat(result.map { it.target }).containsExactly("x", "save").inOrder()
	}

	@Test
	fun specificityBreaksTiesWithinLayer() {
		val keymap =
			Keymap.compose(
				listOf(
					layer(
						add(kKey, "g", setOf(ShortcutContext.APP_GLOBAL)),
						add(kKey, "e", setOf(ShortcutContext.EDITOR)),
					),
				),
			)

		val result = keymap.candidates(kKey, setOf(ShortcutContext.APP_GLOBAL, ShortcutContext.EDITOR), false)

		assertThat(result.map { it.target }).containsExactly("e", "g").inOrder()
	}

	@Test
	fun laterEntryWinsWithinLayerAndContext() {
		val keymap =
			Keymap.compose(
				listOf(
					layer(
						add(kKey, "a", setOf(ShortcutContext.EDITOR)),
						add(kKey, "b", setOf(ShortcutContext.EDITOR)),
					),
				),
			)

		val result = keymap.candidates(kKey, setOf(ShortcutContext.EDITOR), false)

		assertThat(result.map { it.target }).containsExactly("b", "a").inOrder()
	}

	@Test
	fun inactiveContextIsExcluded() {
		val keymap = Keymap.compose(listOf(layer(add(kKey, "a", setOf(ShortcutContext.EDITOR)))))

		val result = keymap.candidates(kKey, setOf(ShortcutContext.APP_GLOBAL, ShortcutContext.MAIN), false)

		assertThat(result).isEmpty()
	}

	@Test
	fun modalExcludesEditorBindings() {
		val keymap = Keymap.compose(listOf(layer(add(kKey, "a", setOf(ShortcutContext.EDITOR)))))

		val result = keymap.candidates(kKey, setOf(ShortcutContext.APP_GLOBAL, ShortcutContext.MODAL), false)

		assertThat(result).isEmpty()
	}

	@Test
	fun textInputRule() {
		val keymap =
			Keymap.compose(
				listOf(layer(add(kKey, "a", setOf(ShortcutContext.EDITOR), firesInTextInput = false))),
			)
		val active = setOf(ShortcutContext.EDITOR)

		assertThat(keymap.candidates(kKey, active, true)).isEmpty()
		assertThat(keymap.candidates(kKey, active, false)).hasSize(1)
	}

	@Test
	fun textInputRuleKeepsBindingsThatFireInTextInput() {
		val keymap = Keymap.compose(listOf(layer(add(kKey, "a", setOf(ShortcutContext.EDITOR)))))

		assertThat(keymap.candidates(kKey, setOf(ShortcutContext.EDITOR), true)).hasSize(1)
	}

	@Test
	fun removeWithoutWhenRemovesEveryContext() {
		val keymap =
			Keymap.compose(
				listOf(
					layer(
						add(wKey, "close", setOf(ShortcutContext.EDITOR)),
						add(wKey, "close", setOf(ShortcutContext.MAIN)),
					),
					layer(remove(wKey, "close", null)),
				),
			)

		assertThat(keymap.candidates(wKey, setOf(ShortcutContext.EDITOR), false)).isEmpty()
		assertThat(keymap.candidates(wKey, setOf(ShortcutContext.MAIN), false)).isEmpty()
	}

	@Test
	fun removeWithWhenOnlyStripsThoseContexts() {
		val keymap =
			Keymap.compose(
				listOf(
					layer(add(wKey, "close", setOf(ShortcutContext.EDITOR, ShortcutContext.MAIN))),
					layer(remove(wKey, "close", setOf(ShortcutContext.MAIN))),
				),
			)

		assertThat(keymap.candidates(wKey, setOf(ShortcutContext.EDITOR), false)).hasSize(1)
		assertThat(keymap.candidates(wKey, setOf(ShortcutContext.MAIN), false)).isEmpty()
	}

	@Test
	fun removeDoesNotAffectSameOrHigherLayer() {
		val keymap =
			Keymap.compose(
				listOf(
					layer(
						add(wKey, "close", setOf(ShortcutContext.EDITOR)),
						remove(wKey, "close", null),
					),
				),
			)

		assertThat(keymap.candidates(wKey, setOf(ShortcutContext.EDITOR), false)).hasSize(1)
	}

	@Test
	fun removeDoesNotAffectOtherTargets() {
		val keymap =
			Keymap.compose(
				listOf(
					layer(add(wKey, "close", setOf(ShortcutContext.EDITOR))),
					layer(remove(wKey, "other", null)),
				),
			)

		assertThat(keymap.candidates(wKey, setOf(ShortcutContext.EDITOR), false)).hasSize(1)
	}

	@Test
	fun differentModifiersDoNotMatch() {
		val keymap = Keymap.compose(listOf(layer(add(kKey, "a", setOf(ShortcutContext.EDITOR)))))

		val result = keymap.candidates(ctrlShift(KeyEvent.KEYCODE_K), setOf(ShortcutContext.EDITOR), false)

		assertThat(result).isEmpty()
	}

	@Test
	fun multiStrokeSequenceNeverMatchesSingleStroke() {
		val sequence = KeySequence(listOf(kKey, ctrl(KeyEvent.KEYCODE_C)))
		val multi = Keybinding(sequence, "a", emptyMap(), setOf(ShortcutContext.EDITOR), true)
		val keymap = Keymap.compose(listOf(layer(KeymapEntry.Add(multi))))

		assertThat(keymap.candidates(kKey, setOf(ShortcutContext.EDITOR), false)).isEmpty()
	}

	@Test
	fun modifiersFromMetaState() {
		val result = KeyModifiers.fromMetaState(KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON)

		assertThat(result).isEqualTo(KeyModifiers(ctrl = true, shift = true, alt = false, meta = false))
	}

	@Test
	fun leftAltIsTheAltModifier() {
		val result = KeyModifiers.fromMetaState(KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON)

		assertThat(result).isEqualTo(KeyModifiers(ctrl = false, shift = false, alt = true, meta = false))
	}

	// Requirement: AltGr (right Alt) types characters such as French AltGr+4 '{', so it must not count as Alt.
	@Test
	fun rightAltIsNotTheAltModifier() {
		val result = KeyModifiers.fromMetaState(KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON)

		assertThat(result).isEqualTo(KeyModifiers.NONE)
	}
}
