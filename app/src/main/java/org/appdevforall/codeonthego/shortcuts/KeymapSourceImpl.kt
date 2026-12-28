package org.appdevforall.codeonthego.shortcuts

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.actions.ActionItem
import org.appdevforall.codeonthego.actions.ActionsRegistry
import org.appdevforall.codeonthego.commands.Command
import org.appdevforall.codeonthego.commands.CommandParameterType
import org.appdevforall.codeonthego.plugins.manager.services.KeymapSource
import org.appdevforall.codeonthego.plugins.services.KeymapBinding
import org.appdevforall.codeonthego.plugins.services.KeymapContext
import org.appdevforall.codeonthego.plugins.services.KeymapIssue
import org.appdevforall.codeonthego.plugins.services.KeymapParameter
import org.appdevforall.codeonthego.plugins.services.KeymapTarget
import org.appdevforall.codeonthego.plugins.services.KeymapUserEntry
import org.appdevforall.codeonthego.plugins.services.KeymapWriteResult
import org.appdevforall.codeonthego.plugins.services.UserKeymap
import java.util.concurrent.ConcurrentHashMap

/**
 * The [KeymapSource] plugins read and edit the keymap through.
 *
 * @param store The keymap in effect, its defaults, and the user file.
 * @param commands The registered commands.
 * @param actions The registered actions as (ID, label) pairs.
 */
class KeymapSourceImpl(
	private val store: KeymapStore,
	private val commands: () -> List<Command>,
	private val actions: () -> List<Pair<String, String>>,
) : KeymapSource {
	override fun bindableTargets(): List<KeymapTarget> {
		val commandTargets =
			commands().map { command ->
				KeymapTarget(command.id, command.title, KeymapTarget.Kind.COMMAND, parametersOf(command))
			}
		val actionTargets =
			actions().map { (id, label) -> KeymapTarget(id, label, KeymapTarget.Kind.ACTION, emptyList()) }
		return (commandTargets + actionTargets).distinctBy { it.id }.sortedBy { it.id }
	}

	override fun defaultBindings(): List<KeymapBinding> =
		store.defaults.entries
			.filterIsInstance<KeymapEntry.Add>()
			.map { it.binding.toApi() }

	override fun userKeymap(): UserKeymap {
		val file = store.userFile()
		if (file == null || !file.exists()) return UserKeymap(emptyList(), emptyList())
		val result = store.parser.parse(file.readText(), LAYER_NAME)
		return UserKeymap(result.layer.entries.map { it.toApi() }, result.problems.map { it.toApi() })
	}

	override fun writeUserEntries(entries: List<KeymapUserEntry>): KeymapWriteResult {
		val text =
			when (val written = KeymapFileWriter.write(entries)) {
				is KeymapFileWriter.Result.Text -> written.text
				is KeymapFileWriter.Result.Rejected -> return KeymapWriteResult(false, listOf(written.issue))
			}
		val problems = store.parser.parse(text, LAYER_NAME).problems
		if (problems.isNotEmpty()) return KeymapWriteResult(false, problems.map { it.toApi() })
		val report =
			store.replaceUserFile(text)
				?: return KeymapWriteResult(false, listOf(KeymapIssue(null, "the IDE home directory is not known yet")))
		// The file is replaced by now, but a failed reload left the defaults alone in effect.
		if (report.problems.isNotEmpty()) return KeymapWriteResult(false, report.problems.map { it.toApi() })
		return KeymapWriteResult(true, emptyList())
	}

	private fun parametersOf(command: Command): List<KeymapParameter> =
		command.argumentSchema.parameters.map { parameter ->
			val (type, allowed) =
				when (val kind = parameter.type) {
					CommandParameterType.Text -> KeymapParameter.Type.TEXT to emptyList()
					CommandParameterType.WholeNumber -> KeymapParameter.Type.WHOLE_NUMBER to emptyList()
					CommandParameterType.Flag -> KeymapParameter.Type.FLAG to emptyList()
					is CommandParameterType.OneOf -> KeymapParameter.Type.ONE_OF to kind.values.sorted()
				}
			KeymapParameter(parameter.name, type, allowed, parameter.isRequired)
		}

	private companion object {
		const val LAYER_NAME = "user"
	}
}

/**
 * Every action registered in this process so far, as (ID, label) pairs: the live registry plus
 * [SeenActions]. The registry's per-location maps are not thread-safe and the UI changes them on
 * the main thread, so they are read there. File-tree actions are left out: they act on a tree
 * node, which a key press never supplies, so a binding to one would do nothing. Never call this
 * on the main thread: it would block waiting for itself.
 */
fun registeredActions(): List<Pair<String, String>> =
	runBlocking(Dispatchers.Main) {
		SeenActions.remember(ActionsRegistry.getInstance())
		SeenActions.all()
	}

/**
 * The actions seen registered in this process, by ID. The editor clears its toolbar and file-tab
 * actions whenever it pauses, and the main screen its own, and one of them is always paused while
 * a plugin's settings screen is open, so the live registry alone would miss them. Call
 * [remember] on the main thread, where the registry is changed.
 */
object SeenActions {
	private val labels = ConcurrentHashMap<String, String>()

	/**
	 * Records every action [registry] holds now, except file-tree actions. A later label for the
	 * same ID replaces the earlier.
	 */
	fun remember(registry: ActionsRegistry) {
		ActionItem.Location.entries.filter { it != ActionItem.Location.EDITOR_FILE_TREE }.forEach { location ->
			registry.getActions(location).values.forEach { labels[it.id] = it.label }
		}
	}

	/** The recorded actions as (ID, label) pairs. */
	fun all(): List<Pair<String, String>> = labels.map { (id, label) -> id to label }
}

internal fun ShortcutContext.toApi(): KeymapContext = KeymapContext.entries.first { KEYMAP_CONTEXT_NAMES[it.fileName] == this }

private fun Keybinding.toApi(): KeymapBinding =
	KeymapBinding(
		key = KeystrokeNotation.format(sequence.strokes.single()),
		command = target,
		arguments = rawArguments,
		contexts = contexts.map { it.toApi() }.toSet(),
		inTextInput = firesInTextInput,
	)

private fun KeymapEntry.toApi(): KeymapUserEntry =
	when (this) {
		is KeymapEntry.Add -> {
			KeymapUserEntry.Add(binding.toApi())
		}

		is KeymapEntry.Remove -> {
			KeymapUserEntry.Remove(
				key = KeystrokeNotation.format(sequence.strokes.single()),
				command = target,
				contexts = contexts?.map { it.toApi() }?.toSet(),
			)
		}
	}

private fun KeymapProblem.toApi(): KeymapIssue = KeymapIssue(entryIndex, message)

/** Writes user entries as the text of a `keybindings.json`, in the form [KeymapFileParser] reads. */
internal object KeymapFileWriter {
	/** The written text, or why an entry cannot be written. */
	sealed interface Result {
		/** The file's text. */
		data class Text(
			val text: String,
		) : Result

		/** An entry cannot be written as given. */
		data class Rejected(
			val issue: KeymapIssue,
		) : Result
	}

	// serializeNulls keeps a null argument in the text, so the parser still sees its name.
	private val gson =
		GsonBuilder()
			.setPrettyPrinting()
			.disableHtmlEscaping()
			.serializeNulls()
			.create()

	/** Writes [entries]; a binding's `when` is left out when it is only `global`, its default. */
	fun write(entries: List<KeymapUserEntry>): Result {
		val bindings = JsonArray()
		entries.forEachIndexed { index, entry ->
			val json =
				when (entry) {
					is KeymapUserEntry.Add -> {
						// The file marks a removal with a leading "-", so an Add cannot start with one.
						if (entry.binding.command.startsWith("-")) return removalPrefixed(index, entry.binding.command)
						addEntry(entry.binding) ?: return rejected(index, entry.binding)
					}

					is KeymapUserEntry.Remove -> {
						removeEntry(entry)
					}
				}
			bindings.add(json)
		}
		val file =
			JsonObject().apply {
				addProperty("version", 1)
				add("bindings", bindings)
			}
		return Result.Text(gson.toJson(file) + "\n")
	}

	private fun addEntry(binding: KeymapBinding): JsonObject? {
		val args = JsonObject()
		for ((name, value) in binding.arguments) {
			args.add(name, primitiveOf(value) ?: return null)
		}
		return JsonObject().apply {
			addProperty("key", binding.key)
			addProperty("command", binding.command)
			if (args.size() > 0) add("args", args)
			if (binding.contexts != setOf(KeymapContext.GLOBAL)) add("when", contextsOf(binding.contexts))
			if (binding.inTextInput) addProperty("inTextInput", true)
		}
	}

	private fun removeEntry(entry: KeymapUserEntry.Remove): JsonObject =
		JsonObject().apply {
			addProperty("key", entry.key)
			addProperty("command", "-" + entry.command)
			entry.contexts?.let { add("when", contextsOf(it)) }
		}

	private fun contextsOf(contexts: Set<KeymapContext>): JsonArray =
		JsonArray().apply {
			KeymapContext.entries.filter { it in contexts }.forEach { add(it.fileName) }
		}

	private fun primitiveOf(value: Any?) =
		when (value) {
			null -> JsonNull.INSTANCE

			is String -> JsonPrimitive(value)

			is Boolean -> JsonPrimitive(value)

			// JSON has no NaN or infinity; Gson would write a bare token that reads back as a string.
			is Double -> if (value.isFinite()) JsonPrimitive(value) else null

			is Float -> if (value.isFinite()) JsonPrimitive(value) else null

			is Number -> JsonPrimitive(value)

			else -> null
		}

	private fun removalPrefixed(
		index: Int,
		command: String,
	): Result = Result.Rejected(KeymapIssue(index, "command \"$command\" must not start with \"-\"; remove a binding with a Remove entry"))

	private fun rejected(
		index: Int,
		binding: KeymapBinding,
	): Result {
		val name =
			binding.arguments.entries
				.first { primitiveOf(it.value) == null }
				.key
		return Result.Rejected(KeymapIssue(index, "argument \"$name\" must be a string, finite number, boolean or null"))
	}
}
