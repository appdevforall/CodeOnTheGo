package org.appdevforall.codeonthego.shortcuts

import android.view.KeyEvent
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import org.appdevforall.codeonthego.commands.Command
import org.appdevforall.codeonthego.commands.CommandArgumentValidation
import org.slf4j.LoggerFactory

/**
 * One thing wrong with a keymap file, worded for the user.
 *
 * @property entryIndex Zero-based index in the `bindings` array, or null when the whole file is rejected.
 * @property message What is wrong, naming the offending value.
 */
data class KeymapProblem(
	val entryIndex: Int?,
	val message: String,
)

/**
 * The outcome of parsing a keymap file.
 *
 * @property layer The valid entries. Empty when the whole file was rejected.
 * @property problems Everything that was rejected, in file order.
 */
data class KeymapParseResult(
	val layer: KeymapLayer,
	val problems: List<KeymapProblem>,
)

/**
 * Turns the text of a user's `keybindings.json` into a [KeymapLayer].
 *
 * A bad entry is skipped and reported while the rest still apply; a bad file as a whole is rejected.
 *
 * @param commands Looks up a command by id. An unfound id with the built-in `ide.command.` prefix
 * is reported as unknown, because every built-in command registers before any keymap loads. Any
 * other unfound id keeps its entry, because its action or plugin may register later; its
 * arguments are validated when the binding fires.
 */
class KeymapFileParser(
	private val commands: (String) -> Command?,
) {
	/**
	 * Parses [json] into a layer called [layerName].
	 *
	 * @return The layer of valid entries and the problems found.
	 */
	fun parse(
		json: String,
		layerName: String,
	): KeymapParseResult {
		val bindings =
			try {
				bindingsOf(JsonParser.parseString(json))
			} catch (e: JsonParseException) {
				return rejected(layerName, "keymap file is not valid JSON: ${e.message}")
			} catch (e: IllegalArgumentException) {
				return rejected(layerName, e.message.orEmpty())
			}

		val entries = mutableListOf<KeymapEntry>()
		val problems = mutableListOf<KeymapProblem>()
		bindings.forEachIndexed { index, element ->
			try {
				entries += parseEntry(element)
			} catch (e: IllegalArgumentException) {
				problems += KeymapProblem(index, e.message.orEmpty())
			}
		}
		logUnresolvedTargets(entries)
		return KeymapParseResult(KeymapLayer(layerName, entries), problems)
	}

	private fun logUnresolvedTargets(entries: List<KeymapEntry>) {
		val unresolved =
			entries
				.filterIsInstance<KeymapEntry.Add>()
				.map { it.binding.target }
				.filter { commands(it) == null }
				.distinct()
		if (unresolved.isNotEmpty()) {
			log.info("Keymap binds ids not registered yet, kept for later: {}", unresolved)
		}
	}

	private fun rejected(
		layerName: String,
		message: String,
	) = KeymapParseResult(KeymapLayer(layerName, emptyList()), listOf(KeymapProblem(null, message)))

	private fun bindingsOf(root: JsonElement): JsonArray {
		require(root.isJsonObject) { "keymap file must be a JSON object" }
		val file = root.asJsonObject
		val version = file.get("version")
		require(version != null && version.isJsonPrimitive && version.asString == "1") {
			"unsupported keymap version ${version ?: "(missing)"}, expected 1"
		}
		val bindings = file.get("bindings")
		require(bindings != null && bindings.isJsonArray) { "\"bindings\" must be an array" }
		return bindings.asJsonArray
	}

	private fun parseEntry(element: JsonElement): KeymapEntry {
		require(element.isJsonObject) { "entry must be an object" }
		val entry = element.asJsonObject
		val sequence = KeystrokeNotation.parseSequence(stringField(entry, "key"))
		val command = stringField(entry, "command")
		val contexts = contextsOf(entry)
		return if (command.startsWith("-")) {
			val target = command.removePrefix("-")
			require(target.isNotEmpty()) { "command \"-\" names nothing to remove" }
			KeymapEntry.Remove(sequence, target, contexts)
		} else {
			val arguments = argumentsOf(entry)
			validateArguments(command, arguments)
			val firesInTextInput = booleanField(entry, "inTextInput")
			KeymapEntry.Add(
				Keybinding(sequence, command, arguments, contexts ?: setOf(ShortcutContext.APP_GLOBAL), firesInTextInput),
			)
		}
	}

	private fun stringField(
		entry: JsonObject,
		name: String,
	): String {
		val value = entry.get(name)
		require(value != null) { "entry has no \"$name\"" }
		require(value.isJsonPrimitive && value.asJsonPrimitive.isString) { "\"$name\" must be a string" }
		return value.asString
	}

	private fun booleanField(
		entry: JsonObject,
		name: String,
	): Boolean {
		val value = entry.get(name) ?: return false
		require(value.isJsonPrimitive && value.asJsonPrimitive.isBoolean) { "\"$name\" must be true or false" }
		return value.asBoolean
	}

	private fun contextsOf(entry: JsonObject): Set<ShortcutContext>? {
		val names = entry.get("when") ?: return null
		require(names.isJsonArray) { "\"when\" must be an array of context names" }
		val contexts =
			names.asJsonArray.map { name ->
				val text = (name as? JsonPrimitive)?.takeIf { it.isString }?.asString
				requireNotNull(text?.let(KEYMAP_CONTEXT_NAMES::get)) {
					"unknown context $name, expected one of ${KEYMAP_CONTEXT_NAMES.keys.joinToString()}"
				}
			}
		require(contexts.isNotEmpty()) { "\"when\" must name at least one context" }
		return contexts.toSet()
	}

	private fun argumentsOf(entry: JsonObject): Map<String, Any?> {
		val args = entry.get("args") ?: return emptyMap()
		require(args.isJsonObject) { "\"args\" must be an object" }
		return args.asJsonObject.entrySet().associate { (name, value) -> name to plainValue(name, value) }
	}

	private fun plainValue(
		name: String,
		value: JsonElement,
	): Any? {
		if (value.isJsonNull) return null
		require(value.isJsonPrimitive) { "argument \"$name\" must be a string, number or boolean" }
		val primitive = value.asJsonPrimitive
		return when {
			primitive.isBoolean -> primitive.asBoolean
			primitive.isNumber -> primitive.asDouble
			else -> primitive.asString
		}
	}

	private fun validateArguments(
		commandId: String,
		arguments: Map<String, Any?>,
	) {
		val command = commands(commandId)
		if (command == null) {
			require(!commandId.startsWith(BUILT_IN_COMMAND_PREFIX)) { "unknown command \"$commandId\"" }
			return
		}
		val validation = command.argumentSchema.validate(arguments)
		if (validation is CommandArgumentValidation.Invalid) {
			throw IllegalArgumentException("invalid arguments for \"$commandId\": ${validation.reason}")
		}
	}

	private companion object {
		const val BUILT_IN_COMMAND_PREFIX = "ide.command."

		val log = LoggerFactory.getLogger(KeymapFileParser::class.java)
	}
}

/** The context names a keymap file's `when` array uses. */
internal val KEYMAP_CONTEXT_NAMES =
	mapOf(
		"global" to ShortcutContext.APP_GLOBAL,
		"main" to ShortcutContext.MAIN,
		"editor" to ShortcutContext.EDITOR,
		"modal" to ShortcutContext.MODAL,
	)

internal object KeystrokeNotation {
	private val MODIFIER_NAMES = setOf("ctrl", "shift", "alt", "meta")

	fun parseSequence(text: String): KeySequence {
		val strokes = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
		require(strokes.isNotEmpty()) { "\"key\" is empty" }
		require(strokes.size == 1) { "key sequences are not supported yet: \"$text\"" }
		return KeySequence(listOf(parseStroke(strokes[0])))
	}

	private fun parseStroke(text: String): Keystroke {
		val tokens = text.lowercase().split("+")
		require(tokens.none { it.isEmpty() }) { "malformed key \"$text\"" }
		val modifierNames = tokens.dropLast(1)
		val unknown = modifierNames.firstOrNull { it !in MODIFIER_NAMES }
		require(unknown == null) { "unknown modifier \"$unknown\" in \"$text\"" }
		val modifiers =
			KeyModifiers(
				ctrl = "ctrl" in modifierNames,
				shift = "shift" in modifierNames,
				alt = "alt" in modifierNames,
				meta = "meta" in modifierNames,
			)
		return Keystroke(keyCodeOf(tokens.last()), modifiers)
	}

	// Reflection rather than KeyEvent.keyCodeFromString: that call is native, and returns nothing
	// under Robolectric, so the lookup could not be unit tested.
	private val keyCodesByName: Map<String, Int> by lazy {
		KeyEvent::class.java.fields
			.filter { it.name.startsWith("KEYCODE_") && it.type == Int::class.javaPrimitiveType }
			.associate { it.name to it.getInt(null) }
	}

	private fun keyCodeOf(name: String): Int {
		val code = keyCodesByName["KEYCODE_" + name.uppercase()]
		require(code != null && code != KeyEvent.KEYCODE_UNKNOWN) { "unknown key name \"$name\"" }
		return code
	}

	private val namesByKeyCode: Map<Int, String> by lazy {
		keyCodesByName.entries.associate { (name, code) -> code to name.removePrefix("KEYCODE_").lowercase() }
	}

	/**
	 * Writes [stroke] as [parseSequence] reads it: lowercase modifiers in the order ctrl, shift,
	 * alt, meta, then the key name.
	 *
	 * @throws IllegalArgumentException if the key code has no `KEYCODE_` name
	 */
	fun format(stroke: Keystroke): String {
		val name = namesByKeyCode[stroke.keyCode]
		require(name != null && stroke.keyCode != KeyEvent.KEYCODE_UNKNOWN) { "no key name for key code ${stroke.keyCode}" }
		val modifiers = stroke.modifiers
		val parts =
			listOfNotNull(
				"ctrl".takeIf { modifiers.ctrl },
				"shift".takeIf { modifiers.shift },
				"alt".takeIf { modifiers.alt },
				"meta".takeIf { modifiers.meta },
				name,
			)
		return parts.joinToString("+")
	}
}
