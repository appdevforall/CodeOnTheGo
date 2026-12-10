package org.appdevforall.codeonthego.shortcuts

import android.app.Application
import android.view.KeyEvent
import com.google.common.truth.Truth.assertThat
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

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class KeymapFileParserTest {
	private class FakeCommand(
		override val id: String,
		override val argumentSchema: CommandArgumentSchema,
	) : Command {
		override val title = id

		override fun isEnabled(
			context: CommandContext,
			arguments: CommandArguments,
		) = true

		override fun run(
			context: CommandContext,
			arguments: CommandArguments,
		) = Unit
	}

	private val tabSchema =
		CommandArgumentSchema(
			listOf(CommandParameter("tab", CommandParameterType.OneOf(setOf("buildOutput")), isRequired = true)),
		)

	private fun parserResolving(schema: CommandArgumentSchema?) = KeymapFileParser { id -> schema?.let { FakeCommand(id, it) } }

	private fun parse(
		json: String,
		parser: KeymapFileParser = parserResolving(null),
	) = parser.parse(json, "user")

	private fun fileWith(entry: String) = """{"version":1,"bindings":[$entry]}"""

	private fun ctrl(code: Int) = Keystroke(code, KeyModifiers(ctrl = true, shift = false, alt = false, meta = false))

	private fun sequenceOf(stroke: Keystroke) = KeySequence(listOf(stroke))

	private fun KeymapParseResult.onlyAdd(): KeymapEntry.Add {
		assertThat(problems).isEmpty()
		return layer.entries.single() as KeymapEntry.Add
	}

	private fun assertSkippedAtZero(entry: String) {
		val result = parse(fileWith(entry))
		assertThat(result.layer.entries).isEmpty()
		assertThat(result.problems).hasSize(1)
		assertThat(result.problems[0].entryIndex).isEqualTo(0)
	}

	@Test
	fun parsesAddEntry() {
		val result =
			parse(
				fileWith("""{"key":"ctrl+shift+e","command":"c","when":["editor"],"inTextInput":true}"""),
			)

		val binding = result.onlyAdd().binding
		val stroke = Keystroke(KeyEvent.KEYCODE_E, KeyModifiers(ctrl = true, shift = true, alt = false, meta = false))
		assertThat(binding.sequence).isEqualTo(sequenceOf(stroke))
		assertThat(binding.target).isEqualTo("c")
		assertThat(binding.contexts).containsExactly(ShortcutContext.EDITOR)
		assertThat(binding.firesInTextInput).isTrue()
		assertThat(result.problems).isEmpty()
		assertThat(result.layer.name).isEqualTo("user")
	}

	@Test
	fun keyNamesAreCaseInsensitive() {
		val upper = parse(fileWith("""{"key":"Ctrl+Shift+E","command":"c"}""")).onlyAdd().binding.sequence
		val lower = parse(fileWith("""{"key":"ctrl+shift+e","command":"c"}""")).onlyAdd().binding.sequence
		val escape = parse(fileWith("""{"key":"ESCAPE","command":"c"}""")).onlyAdd().binding.sequence

		assertThat(upper).isEqualTo(lower)
		assertThat(escape).isEqualTo(sequenceOf(Keystroke(KeyEvent.KEYCODE_ESCAPE, KeyModifiers.NONE)))
	}

	@Test
	fun defaultWhenIsGlobalForAdd() {
		val binding = parse(fileWith("""{"key":"ctrl+e","command":"c"}""")).onlyAdd().binding

		assertThat(binding.contexts).containsExactly(ShortcutContext.APP_GLOBAL)
		assertThat(binding.firesInTextInput).isFalse()
	}

	@Test
	fun contextNamesMapToContexts() {
		val binding =
			parse(fileWith("""{"key":"ctrl+e","command":"c","when":["global","main","editor","modal"]}"""))
				.onlyAdd()
				.binding

		assertThat(binding.contexts).containsExactlyElementsIn(ShortcutContext.values().toList())
	}

	@Test
	fun removalWithoutWhenIsEveryContext() {
		val result = parse(fileWith("""{"key":"ctrl+e","command":"-c"}"""))

		assertThat(result.layer.entries)
			.containsExactly(KeymapEntry.Remove(sequenceOf(ctrl(KeyEvent.KEYCODE_E)), "c", null))
	}

	@Test
	fun removalWithWhenKeepsContexts() {
		val result = parse(fileWith("""{"key":"ctrl+e","command":"-c","when":["main"]}"""))

		assertThat(result.layer.entries)
			.containsExactly(KeymapEntry.Remove(sequenceOf(ctrl(KeyEvent.KEYCODE_E)), "c", setOf(ShortcutContext.MAIN)))
	}

	@Test
	fun unknownVersionRejectsWholeFile() {
		val result = parse("""{"version":2,"bindings":[]}""")

		assertThat(result.layer.entries).isEmpty()
		assertThat(result.problems).hasSize(1)
		assertThat(result.problems[0].entryIndex).isNull()
	}

	@Test
	fun malformedJsonRejectsWholeFile() {
		val result = parse("{")

		assertThat(result.layer.entries).isEmpty()
		assertThat(result.problems).hasSize(1)
		assertThat(result.problems[0].entryIndex).isNull()
	}

	@Test
	fun missingBindingsArrayRejectsWholeFile() {
		val result = parse("""{"version":1}""")

		assertThat(result.layer.entries).isEmpty()
		assertThat(result.problems.single().entryIndex).isNull()
	}

	@Test
	fun invalidEntryIsSkippedOthersApply() {
		val result =
			parse(
				"""{"version":1,"bindings":[
					{"key":"ctrl+nokey","command":"c"},
					{"key":"ctrl+e","command":"c"}
				]}""",
			)

		assertThat(result.layer.entries).hasSize(1)
		assertThat(result.problems).hasSize(1)
		assertThat(result.problems[0].entryIndex).isEqualTo(0)
		assertThat(result.problems[0].message).isEqualTo("unknown key name \"nokey\"")
	}

	@Test
	fun missingKeyIsSkipped() = assertSkippedAtZero("""{"command":"c"}""")

	@Test
	fun missingCommandIsSkipped() = assertSkippedAtZero("""{"key":"ctrl+e"}""")

	@Test
	fun unknownContextIsSkipped() {
		assertSkippedAtZero("""{"key":"ctrl+e","command":"c","when":["bogus"]}""")
	}

	@Test
	fun nonArrayWhenIsSkipped() = assertSkippedAtZero("""{"key":"ctrl+e","command":"c","when":"editor"}""")

	@Test
	fun nonBooleanInTextInputIsSkipped() {
		assertSkippedAtZero("""{"key":"ctrl+e","command":"c","inTextInput":"yes"}""")
	}

	@Test
	fun digitKeyNamesResolveToDigitKeys() {
		val binding = parse(fileWith("""{"key":"alt+1","command":"c"}""")).onlyAdd().binding

		val altOnly = KeyModifiers(ctrl = false, shift = false, alt = true, meta = false)
		assertThat(binding.sequence).isEqualTo(sequenceOf(Keystroke(KeyEvent.KEYCODE_1, altOnly)))
	}

	@Test
	fun unknownNumericKeyNameIsSkipped() = assertSkippedAtZero("""{"key":"ctrl+99","command":"c"}""")

	@Test
	fun keySequenceIsSkipped() {
		val result = parse(fileWith("""{"key":"ctrl+k ctrl+s","command":"c"}"""))

		assertThat(result.layer.entries).isEmpty()
		assertThat(result.problems.single().message).contains("key sequences are not supported yet")
	}

	@Test
	fun argsValidatedWhenCommandResolves() {
		val result =
			parse(
				fileWith("""{"key":"ctrl+e","command":"c","args":{"tab":"filetre"}}"""),
				parserResolving(tabSchema),
			)

		assertThat(result.layer.entries).isEmpty()
		assertThat(result.problems.single().entryIndex).isEqualTo(0)
	}

	@Test
	fun validArgsAreKeptRaw() {
		val result =
			parse(
				fileWith("""{"key":"ctrl+e","command":"c","args":{"tab":"buildOutput"}}"""),
				parserResolving(tabSchema),
			)

		assertThat(result.onlyAdd().binding.rawArguments).containsExactly("tab", "buildOutput")
		assertThat(result.problems).isEmpty()
	}

	@Test
	fun argsOnActionAreInvalid() {
		val result =
			parse(
				fileWith("""{"key":"ctrl+e","command":"c","args":{"x":1}}"""),
				parserResolving(CommandArgumentSchema.NONE),
			)

		assertThat(result.layer.entries).isEmpty()
		assertThat(result.problems.single().entryIndex).isEqualTo(0)
	}

	@Test
	fun unresolvedCommandIsKept() {
		val result = parse(fileWith("""{"key":"ctrl+e","command":"c","args":{"n":1,"s":"x","b":true}}"""))

		assertThat(result.onlyAdd().binding.rawArguments).containsExactly("n", 1.0, "s", "x", "b", true)
		assertThat(result.problems).isEmpty()
	}

	/** Requirement: built-in commands register before any load, so an unresolved built-in ID is a typo. */
	@Test
	fun unknownBuiltInCommandIdIsReported() {
		val result = parse(fileWith("""{"key":"ctrl+e","command":"ide.command.sidebar.shw"}"""))

		assertThat(result.layer.entries).isEmpty()
		assertThat(result.problems.single().entryIndex).isEqualTo(0)
		assertThat(result.problems.single().message).isEqualTo("unknown command \"ide.command.sidebar.shw\"")
	}

	/** Requirement: an unresolved non-command ID is kept, because its action or plugin may register later. */
	@Test
	fun unresolvedNonCommandIdIsKept() {
		val result = parse(fileWith("""{"key":"ctrl+e","command":"plugin.action.later"}"""))

		assertThat(result.onlyAdd().binding.target).isEqualTo("plugin.action.later")
	}
}
