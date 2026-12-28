package org.appdevforall.codeonthego.plugins.services

import java.io.IOException

/**
 * Reads and edits the IDE's keyboard shortcuts: the built-in defaults and the user's
 * `keybindings.json`, which overrides them. The file format is documented in `docs/keybindings.md`.
 *
 * Reading needs no permission. [writeUserEntries] needs
 * [org.appdevforall.codeonthego.plugins.PluginPermission.KEYMAP_WRITE]. Every method touches disk or
 * the IDE's registries, so call them off the main thread.
 */
interface IdeKeymapService {
	/**
	 * The commands and actions a binding can target, sorted by ID. Actions are listed only once
	 * registered: the editor's actions appear after an editor screen has opened. File-tree actions
	 * are never listed, since a key press cannot run them. A binding may still name an ID not
	 * listed here, such as a plugin's action that has not registered yet.
	 */
	fun getBindableTargets(): List<KeymapTarget>

	/** The built-in bindings, in the order they take effect. The user's entries override them. */
	fun getDefaultBindings(): List<KeymapBinding>

	/**
	 * The entries of the user's `keybindings.json`, in file order, and what was wrong with it.
	 * An absent file reads as no entries and no problems.
	 *
	 * @throws IOException if the file exists but cannot be read
	 */
	@Throws(IOException::class)
	fun getUserKeymap(): UserKeymap

	/**
	 * Replaces the user's `keybindings.json` with [entries] and applies them at once. Nothing is
	 * written when any entry is invalid: the result then lists the problems and [KeymapWriteResult.saved]
	 * is false. Entries that the previous file held but [getUserKeymap] could not read are dropped.
	 *
	 * @throws SecurityException if the plugin lacks the `keymap.write` permission
	 * @throws IOException if the file cannot be written
	 */
	@Throws(IOException::class)
	fun writeUserEntries(entries: List<KeymapUserEntry>): KeymapWriteResult
}

/** Where a binding fires. When a dialog is open only [GLOBAL] and [MODAL] bindings fire. */
enum class KeymapContext(
	/** The name used in `keybindings.json`'s `when` array. */
	val fileName: String,
) {
	GLOBAL("global"),
	MAIN("main"),
	EDITOR("editor"),
	MODAL("modal"),
}

/**
 * A key and the command it runs.
 *
 * @property key One keystroke in file notation: lowercase modifiers, then the key name, joined
 * with `+`, such as `ctrl+shift+e`. Modifiers come in the order ctrl, shift, alt, meta.
 * @property command A command or action ID.
 * @property arguments Arguments for a command: strings, numbers (as [Double]) and booleans.
 * @property contexts Where the binding fires. Never empty.
 * @property inTextInput Whether it fires while a text field has focus.
 */
data class KeymapBinding(
	val key: String,
	val command: String,
	val arguments: Map<String, Any?> = emptyMap(),
	val contexts: Set<KeymapContext> = setOf(KeymapContext.GLOBAL),
	val inTextInput: Boolean = false,
)

/** One entry of the user's keymap file. */
sealed interface KeymapUserEntry {
	/** Adds [binding]; it overrides any default on the same key. */
	data class Add(
		val binding: KeymapBinding,
	) : KeymapUserEntry

	/**
	 * Removes the default binding of [command] on [key].
	 *
	 * @property contexts The contexts to remove it from, or null for all of them.
	 */
	data class Remove(
		val key: String,
		val command: String,
		val contexts: Set<KeymapContext>? = null,
	) : KeymapUserEntry
}

/**
 * The user's keymap file as read.
 *
 * @property entries The entries that were valid, in file order.
 * @property problems What was rejected. A problem with no entry index means the whole file was
 * rejected and [entries] is empty.
 */
data class UserKeymap(
	val entries: List<KeymapUserEntry>,
	val problems: List<KeymapIssue>,
)

/**
 * One thing wrong with a keymap.
 *
 * @property entryIndex Zero-based index of the offending entry, or null when it concerns the whole file.
 * @property message What is wrong, worded for the user.
 */
data class KeymapIssue(
	val entryIndex: Int?,
	val message: String,
)

/**
 * The outcome of [IdeKeymapService.writeUserEntries].
 *
 * @property saved Whether the file was written and applied.
 * @property problems Why it was not, when [saved] is false. Empty otherwise. When the file was
 * written but could not be read back, [saved] is false, the defaults alone are in effect, and the
 * next successful reload applies the file.
 */
data class KeymapWriteResult(
	val saved: Boolean,
	val problems: List<KeymapIssue>,
)

/**
 * Something a binding can run.
 *
 * @property id The ID a binding names.
 * @property title Human-readable name. May be empty for an action that has no label.
 * @property kind Whether it is a command or an action.
 * @property parameters The arguments it accepts. Always empty for an action.
 */
data class KeymapTarget(
	val id: String,
	val title: String,
	val kind: Kind,
	val parameters: List<KeymapParameter>,
) {
	/** What kind of target it is. */
	enum class Kind {
		/** An `ide.command.*` command or a plugin command; may take arguments. */
		COMMAND,

		/** A menu or toolbar action; takes no arguments. */
		ACTION,
	}
}

/**
 * One argument a command accepts.
 *
 * @property name The key in the binding's `args`.
 * @property type The kind of value.
 * @property allowedValues The accepted strings when [type] is [Type.ONE_OF]; empty otherwise.
 * @property isRequired Whether a binding must supply it.
 */
data class KeymapParameter(
	val name: String,
	val type: Type,
	val allowedValues: List<String>,
	val isRequired: Boolean,
) {
	/** The kind of value an argument takes. */
	enum class Type {
		/** Any string. */
		TEXT,

		/** A number with no fractional part. */
		WHOLE_NUMBER,

		/** True or false. */
		FLAG,

		/** One of [allowedValues]. */
		ONE_OF,
	}
}
