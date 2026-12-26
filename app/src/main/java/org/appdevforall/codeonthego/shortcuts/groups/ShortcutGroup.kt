package org.appdevforall.codeonthego.shortcuts.groups

import org.appdevforall.codeonthego.shortcuts.KeyModifiers
import org.appdevforall.codeonthego.shortcuts.KeySequence
import org.appdevforall.codeonthego.shortcuts.Keybinding
import org.appdevforall.codeonthego.shortcuts.Keystroke
import org.appdevforall.codeonthego.shortcuts.ShortcutContext

/** A themed set of built-in key bindings, such as file management or search. */
interface ShortcutGroup {
	/** Returns the bindings this group contributes to the default keymap. */
	fun shortcuts(): List<Keybinding>
}

internal fun unmodified(keyCode: Int): Keystroke = Keystroke(keyCode, KeyModifiers(ctrl = false, shift = false, alt = false, meta = false))

internal fun alt(keyCode: Int): Keystroke = Keystroke(keyCode, KeyModifiers(ctrl = false, shift = false, alt = true, meta = false))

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

/**
 * A built-in editor binding of [stroke] to the command [target] with [arguments]. Unlike
 * [defaultBinding] it fires while a text field has focus, so the command stays reachable from a
 * search box.
 */
internal fun editorCommandBinding(
	stroke: Keystroke,
	target: String,
	arguments: Map<String, Any?>,
): Keybinding =
	Keybinding(
		sequence = KeySequence(listOf(stroke)),
		target = target,
		rawArguments = arguments,
		contexts = setOf(ShortcutContext.EDITOR),
		firesInTextInput = true,
	)
