package com.itsaky.androidide.shortcuts.groups

import com.itsaky.androidide.shortcuts.KeyModifiers
import com.itsaky.androidide.shortcuts.KeySequence
import com.itsaky.androidide.shortcuts.Keybinding
import com.itsaky.androidide.shortcuts.Keystroke
import com.itsaky.androidide.shortcuts.ShortcutContext

/** A themed set of built-in key bindings, such as file management or search. */
interface ShortcutGroup {
	/** Returns the bindings this group contributes to the default keymap. */
	fun shortcuts(): List<Keybinding>
}

internal fun ctrl(keyCode: Int): Keystroke = Keystroke(keyCode, KeyModifiers(ctrl = true, shift = false, alt = false, meta = false))

internal fun ctrlShift(keyCode: Int): Keystroke = Keystroke(keyCode, KeyModifiers(ctrl = true, shift = true, alt = false, meta = false))

internal fun ctrlAlt(keyCode: Int): Keystroke = Keystroke(keyCode, KeyModifiers(ctrl = true, shift = false, alt = true, meta = false))

/** A built-in binding of [stroke] to [target] in [context]; built-ins never fire while typing in a text field. */
internal fun defaultBinding(
	stroke: Keystroke,
	target: String,
	context: ShortcutContext,
): Keybinding =
	Keybinding(
		sequence = KeySequence(listOf(stroke)),
		target = target,
		rawArguments = emptyMap(),
		contexts = setOf(context),
		firesInTextInput = false,
	)
