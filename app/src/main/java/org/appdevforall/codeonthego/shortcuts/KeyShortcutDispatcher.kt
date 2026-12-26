package org.appdevforall.codeonthego.shortcuts

import android.view.KeyEvent
import org.appdevforall.codeonthego.commands.Command
import org.appdevforall.codeonthego.commands.CommandArgumentValidation
import org.appdevforall.codeonthego.commands.CommandArguments
import org.appdevforall.codeonthego.commands.CommandContext
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

/**
 * Describes the screen a key press arrives on.
 *
 * @property screen The context of the screen itself, such as [ShortcutContext.EDITOR].
 * @property hasModal Whether a dialog covers the screen; only global and modal bindings fire then.
 * @property focusIsTextInput Whether a text field has focus.
 */
data class KeyDispatchRequest(
	val screen: ShortcutContext,
	val hasModal: Boolean,
	val focusIsTextInput: Boolean,
)

/**
 * Turns key presses into command runs through a [Keymap].
 *
 * @param keymap Supplies the keymap to consult on each dispatch.
 * @param commands Resolves a binding target to a command, or null if nothing has that ID.
 */
class KeyShortcutDispatcher(
	private val keymap: () -> Keymap,
	private val commands: (String) -> Command?,
) {
	private val reportedInvalidBindings = ConcurrentHashMap.newKeySet<Keybinding>()

	/**
	 * Handles [event] if it is the first key-down of a press; key-ups, auto-repeats and presses with AltGr held are ignored.
	 *
	 * @return True if a command ran and the event is consumed.
	 */
	fun dispatch(
		event: KeyEvent,
		request: KeyDispatchRequest,
		context: () -> CommandContext,
	): Boolean {
		if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0) return false
		// AltGr types characters on many layouts; matching it as a plain key would swallow them.
		if (event.metaState and KeyEvent.META_ALT_RIGHT_ON != 0) return false
		return dispatch(Keystroke.from(event), request, context)
	}

	/**
	 * Runs the best-ranked enabled command bound to [stroke] in the contexts [request] makes active.
	 *
	 * Candidates whose target is unknown or whose arguments fail the command's schema are skipped.
	 * [context] is built at most once, and only if some candidate needs it.
	 *
	 * @return True if a command ran.
	 */
	fun dispatch(
		stroke: Keystroke,
		request: KeyDispatchRequest,
		context: () -> CommandContext,
	): Boolean {
		val candidates = keymap().candidates(stroke, activeContexts(request), request.focusIsTextInput)
		val commandContext by lazy(LazyThreadSafetyMode.NONE, context)
		for (binding in candidates) {
			val command = commands(binding.target)
			if (command == null) {
				log.warn("No command or action found for key binding target={}", binding.target)
				continue
			}
			val arguments = validArguments(command, binding) ?: continue
			if (command.isEnabled(commandContext, arguments)) {
				command.run(commandContext, arguments)
				return true
			}
		}
		return false
	}

	private fun activeContexts(request: KeyDispatchRequest): Set<ShortcutContext> =
		if (request.hasModal) {
			setOf(ShortcutContext.APP_GLOBAL, ShortcutContext.MODAL)
		} else {
			setOf(ShortcutContext.APP_GLOBAL, request.screen)
		}

	private fun validArguments(
		command: Command,
		binding: Keybinding,
	): CommandArguments? =
		when (val validation = command.argumentSchema.validate(binding.rawArguments)) {
			is CommandArgumentValidation.Valid -> {
				validation.arguments
			}

			is CommandArgumentValidation.Invalid -> {
				if (reportedInvalidBindings.add(binding)) {
					log.warn("Skipping key binding for {}: {}", binding.target, validation.reason)
				}
				null
			}
		}

	private companion object {
		private val log = LoggerFactory.getLogger(KeyShortcutDispatcher::class.java)
	}
}
