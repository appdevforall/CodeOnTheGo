package org.appdevforall.codeonthego.plugins.manager.services.sqltemplate

import io.pebbletemplates.pebble.error.PebbleException
import io.pebbletemplates.pebble.extension.Filter
import io.pebbletemplates.pebble.extension.NodeVisitor
import io.pebbletemplates.pebble.extension.core.SplitFilter
import io.pebbletemplates.pebble.lexer.Token
import io.pebbletemplates.pebble.node.RenderableNode
import io.pebbletemplates.pebble.node.SetNode
import io.pebbletemplates.pebble.node.expression.AddExpression
import io.pebbletemplates.pebble.node.expression.ConcatenateExpression
import io.pebbletemplates.pebble.node.expression.Expression
import io.pebbletemplates.pebble.operator.Associativity
import io.pebbletemplates.pebble.operator.BinaryOperator
import io.pebbletemplates.pebble.operator.BinaryOperatorImpl
import io.pebbletemplates.pebble.operator.BinaryOperatorType
import io.pebbletemplates.pebble.parser.Parser
import io.pebbletemplates.pebble.template.EvaluationContext
import io.pebbletemplates.pebble.template.EvaluationContextImpl
import io.pebbletemplates.pebble.template.PebbleTemplate
import io.pebbletemplates.pebble.template.PebbleTemplateImpl
import io.pebbletemplates.pebble.tokenParser.TokenParser
import java.util.regex.Pattern

/**
 * The memory bounds of an SQL-template render (ADFA-7302). The output cap only counts what a template prints, so a
 * template could still grow a string or a list that it never prints (`{% set s = s ~ s %}` in a loop reaches
 * hundreds of MB in milliseconds) and take down the IDE's process. In this engine every value a template builds by `~`,
 * `+`, `{% set %}`, `replace` or `join` is checked against these limits, and the render fails with a message. Nor can a
 * template grow a value by calling its methods (`l.addAll(l)`): it calls only getters ([SqlMethodAccessValidator]).
 *
 * Not covered, so a template can still run the app out of memory by: chaining filters in one expression (nothing is checked
 * between them, so `|base64encode` repeated 20 times on a 2 Mi string exhausts the heap, and `|urlencode` repeated 200 times
 * takes seconds to do so); nesting a list in itself through literals (`[l, l]` again and again), which exhausts the heap when
 * it is printed or joined (`{{ l }}`, `l ~ ''`); a filter that grows its input by a constant factor (`nl2br`, `urlencode`,
 * `base64`) making a string up to about six times the limit for one step, as does a string with several `#{...}`
 * interpolations; and `block()` or `parent()` used directly in an argument.
 */
internal object SqlLimits {
	/** The longest string a template may build; the same as the output cap. */
	const val MAX_STRING_CHARS = SqlTemplateRenderer.MAX_RENDERED_CHARS

	/** The most entries a list or map a template builds may hold. */
	const val MAX_ENTRIES = 1_000_000

	fun fail(
		message: String,
		lineNumber: Int,
		self: PebbleTemplate?,
	): Nothing = throw PebbleException(null, message, lineNumber, self?.name)

	/** Fails when [value] is a string, list, array or map past the limits; returns it otherwise. */
	fun <T> check(
		value: T,
		lineNumber: Int,
		self: PebbleTemplate?,
	): T {
		when (value) {
			is CharSequence -> {
				if (value.length > MAX_STRING_CHARS) {
					fail("a string of ${value.length} characters is too long: the most is $MAX_STRING_CHARS", lineNumber, self)
				}
			}

			is Collection<*> -> {
				if (value.size > MAX_ENTRIES) {
					fail("a list of ${value.size} entries is too long: the most is $MAX_ENTRIES", lineNumber, self)
				}
			}

			// Pebble's `split` returns an array; its slices and merges can too.
			is Array<*>, is IntArray, is LongArray, is ByteArray, is ShortArray,
			is CharArray, is BooleanArray, is FloatArray, is DoubleArray,
			-> {
				val size =
					java.lang.reflect.Array
						.getLength(value)
				if (size > MAX_ENTRIES) fail("a list of $size entries is too long: the most is $MAX_ENTRIES", lineNumber, self)
			}

			is Map<*, *> -> {
				if (value.size > MAX_ENTRIES) {
					fail("a map of ${value.size} entries is too long: the most is $MAX_ENTRIES", lineNumber, self)
				}
			}
		}
		return value
	}

	val binaryOperators: List<BinaryOperator> =
		listOf(
			BinaryOperatorImpl("+", 40, { BoundedAdd() }, BinaryOperatorType.NORMAL, Associativity.LEFT),
			BinaryOperatorImpl("~", 110, { BoundedConcatenate() }, BinaryOperatorType.NORMAL, Associativity.LEFT),
		)
}

/** Pebble's `+` (numbers, strings, lists), with the result checked. */
internal class BoundedAdd : AddExpression() {
	override fun evaluate(
		self: PebbleTemplateImpl,
		context: EvaluationContextImpl,
	): Any? = SqlLimits.check(super.evaluate(self, context), lineNumber, self)
}

/** Pebble's `~`, with the result checked. */
internal class BoundedConcatenate : ConcatenateExpression() {
	override fun evaluate(
		self: PebbleTemplateImpl,
		context: EvaluationContextImpl,
	): String = SqlLimits.check(super.evaluate(self, context), lineNumber, self)
}

/** Pebble's `set` tag, except that the value it stores is checked. The project templates keep Pebble's own tag. */
internal class BoundedSetTokenParser : TokenParser {
	override fun getTag(): String = "set"

	override fun parse(
		token: Token,
		parser: Parser,
	): RenderableNode {
		val stream = parser.stream
		val lineNumber = token.lineNumber
		stream.next()
		val name = parser.expressionParser.parseNewVariableName()
		stream.expect(Token.Type.PUNCTUATION, "=")
		val value = parser.expressionParser.parseExpression()
		stream.expect(Token.Type.EXECUTE_END)
		return SetNode(lineNumber, name, CheckedExpression(value))
	}

	private class CheckedExpression(
		private val inner: Expression<*>,
	) : Expression<Any?> {
		override fun evaluate(
			self: PebbleTemplateImpl?,
			context: EvaluationContextImpl?,
		): Any? = SqlLimits.check(inner.evaluate(self, context), inner.lineNumber, self)

		override fun getLineNumber(): Int = inner.lineNumber

		override fun accept(visitor: NodeVisitor?) {
			inner.accept(visitor)
		}
	}
}

/**
 * Pebble's `replace` filter, but it refuses a result past [SqlLimits.MAX_STRING_CHARS] before building it, and checks for
 * an interrupt before each pair, as a map of many pairs on a long string runs for a while.
 */
internal object BoundedReplaceFilter : Filter {
	private val NAMES = listOf("replace_pairs")

	override fun getArgumentNames(): List<String> = NAMES

	override fun apply(
		input: Any?,
		args: Map<String, Any?>,
		self: PebbleTemplate?,
		context: EvaluationContext?,
		lineNumber: Int,
	): Any? {
		if (input == null) return null
		val pairs =
			args["replace_pairs"]
				?: throw PebbleException(null, "The argument 'replace_pairs' is required.", lineNumber, self?.name)
		var data = input.toString()
		for ((k, v) in pairs as Map<*, *>) {
			if (Thread.currentThread().isInterrupted) throw RenderStopped()
			val target = k.toString()
			val replacement = v.toString()
			var count = 0L
			if (target.isEmpty()) {
				count = data.length + 1L
			} else {
				var at = data.indexOf(target)
				while (at >= 0) {
					count++
					at = data.indexOf(target, at + target.length)
				}
			}
			val size = data.length + count * (replacement.length - target.length)
			if (size > SqlLimits.MAX_STRING_CHARS) {
				val most = SqlLimits.MAX_STRING_CHARS
				SqlLimits.fail("replace would make a string of $size characters: the most is $most", lineNumber, self)
			}
			data = data.replace(target, replacement)
		}
		return data
	}
}

/**
 * Pebble's `join` filter, but it stops at [SqlLimits.MAX_STRING_CHARS] characters. A list or map inside the list is
 * written the way Java does (`[a, b]`, `{k=v}`), also with the limit applied, so a list nested in itself ends too.
 */
internal object BoundedJoinFilter : Filter {
	private val NAMES = listOf("separator")

	override fun getArgumentNames(): List<String> = NAMES

	override fun apply(
		input: Any?,
		args: Map<String, Any?>,
		self: PebbleTemplate?,
		context: EvaluationContext?,
		lineNumber: Int,
	): Any? {
		if (input == null) return null
		val glue = args["separator"] as String?
		val items: Iterable<*> =
			when {
				input.javaClass.isArray -> {
					List(
						java.lang.reflect.Array
							.getLength(input),
					) {
						java.lang.reflect.Array
							.get(input, it)
					}
				}

				input is Collection<*> -> {
					input
				}

				else -> {
					throw PebbleException(
						null,
						"The 'join' filter expects that the input is either a collection or an array.",
						lineNumber,
						self?.name,
					)
				}
			}
		val out = StringBuilder()
		var first = true
		for (item in items) {
			if (!first && glue != null) out.append(glue)
			first = false
			append(out, item, 0, lineNumber, self)
			// After each item, so the last one counts too.
			if (out.length > SqlLimits.MAX_STRING_CHARS) {
				SqlLimits.fail("join would make a string past ${SqlLimits.MAX_STRING_CHARS} characters", lineNumber, self)
			}
		}
		return out.toString()
	}

	private fun append(
		out: StringBuilder,
		value: Any?,
		depth: Int,
		lineNumber: Int,
		self: PebbleTemplate?,
	) {
		if (out.length > SqlLimits.MAX_STRING_CHARS || depth > MAX_DEPTH) {
			SqlLimits.fail("join would make a string past ${SqlLimits.MAX_STRING_CHARS} characters, or nested too deep", lineNumber, self)
		}
		when (value) {
			is Collection<*> -> {
				out.append('[')
				var first = true
				for (v in value) {
					if (!first) out.append(", ")
					first = false
					append(out, v, depth + 1, lineNumber, self)
				}
				out.append(']')
			}

			is Map<*, *> -> {
				out.append('{')
				var first = true
				for ((k, v) in value) {
					if (!first) out.append(", ")
					first = false
					append(out, k, depth + 1, lineNumber, self)
					out.append('=')
					append(out, v, depth + 1, lineNumber, self)
				}
				out.append('}')
			}

			else -> {
				out.append(value)
			}
		}
	}

	private const val MAX_DEPTH = 64
}

/**
 * Pebble's `split` filter (its delimiter is a regular expression, as `String.split` takes), but it refuses a result of more
 * than [SqlLimits.MAX_ENTRIES] pieces before building them: `s | split('')` on a 4 Mi string would build 4 million
 * Strings, well over 100 MB, before any check of the stored value could run. An empty delimiter is counted without
 * allocating (one piece per character); any other delimiter is split with a limit of MAX_ENTRIES + 2, so at most that many
 * pieces are built, and fails when more than MAX_ENTRIES come back. With a limit of 0 Java drops trailing empty pieces, so
 * a string whose pieces pass the limit only through trailing empty ones is refused too. Everything else is Pebble's own.
 */
internal object BoundedSplitFilter : Filter {
	private val core = SplitFilter()

	override fun getArgumentNames(): List<String> = core.argumentNames

	override fun apply(
		input: Any?,
		args: Map<String, Any?>,
		self: PebbleTemplate?,
		context: EvaluationContext?,
		lineNumber: Int,
	): Any? {
		val delimiter = args["delimiter"] as? String
		val limit = (args["limit"] as? Number)?.toInt()
		// Up to MAX_ENTRIES + 1 pieces cannot pass the limit by more than the one the check below allows for.
		val unbounded = limit == null || limit <= 0 || limit > SqlLimits.MAX_ENTRIES + 1
		if (input is String && delimiter != null && unbounded) {
			val most = SqlLimits.MAX_ENTRIES
			if (delimiter.isEmpty()) {
				if (input.length > most) tooMany(lineNumber, self)
			} else if (Pattern.compile(delimiter).split(input, most + 2).size > most) {
				tooMany(lineNumber, self)
			}
		}
		return core.apply(input, args, self, context, lineNumber)
	}

	private fun tooMany(
		lineNumber: Int,
		self: PebbleTemplate?,
	): Nothing =
		SqlLimits.fail(
			"split would make a list of more than ${SqlLimits.MAX_ENTRIES} entries: the most is ${SqlLimits.MAX_ENTRIES}",
			lineNumber,
			self,
		)
}
