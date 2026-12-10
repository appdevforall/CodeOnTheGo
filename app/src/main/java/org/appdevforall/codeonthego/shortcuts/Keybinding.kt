package org.appdevforall.codeonthego.shortcuts

/**
 * Binds a [KeySequence] to a command.
 *
 * @property sequence The keys that trigger the binding.
 * @property target Identifier of the command to run.
 * @property rawArguments Unvalidated arguments passed to the command.
 * @property contexts The contexts in which the binding can fire.
 * @property firesInTextInput Whether the binding still fires while a text field has focus.
 */
data class Keybinding(
	val sequence: KeySequence,
	val target: String,
	val rawArguments: Map<String, Any?>,
	val contexts: Set<ShortcutContext>,
	val firesInTextInput: Boolean,
)
