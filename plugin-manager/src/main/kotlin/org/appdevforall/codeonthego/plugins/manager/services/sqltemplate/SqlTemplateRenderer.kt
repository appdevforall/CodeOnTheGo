package org.appdevforall.codeonthego.plugins.manager.services.sqltemplate

import org.appdevforall.codeonthego.plugins.services.RoomSchema
import org.appdevforall.codeonthego.plugins.services.SqlTemplateException
import org.appdevforall.codeonthego.plugins.services.SqlTemplateFunction
import org.appdevforall.codeonthego.plugins.services.SqlTemplateService
import org.appdevforall.codeonthego.templates.ProjectTemplatePebble
import io.pebbletemplates.pebble.error.PebbleException
import io.pebbletemplates.pebble.extension.AbstractExtension
import io.pebbletemplates.pebble.extension.Filter
import io.pebbletemplates.pebble.extension.Function
import io.pebbletemplates.pebble.extension.NodeVisitorFactory
import io.pebbletemplates.pebble.operator.BinaryOperator
import io.pebbletemplates.pebble.template.EvaluationContext
import io.pebbletemplates.pebble.template.PebbleTemplate
import io.pebbletemplates.pebble.tokenParser.TokenParser
import java.io.StringWriter
import java.math.BigDecimal
import java.math.BigInteger
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.function.Supplier

/**
 * Renders a SQL template (ADFA-7302) with the project templates' Pebble settings ([ProjectTemplatePebble]), autoescaping
 * off, the two quoting filters, lazy variables and the caller's functions. Plain JVM, so it is unit-tested without Android.
 *
 * Pebble never looks at the interrupt flag, so in this engine only every body of a template checks for an interrupt
 * when it starts ([InterruptCheckVisitorFactory]: a loop's pass, a macro call, an include), `for` checks on every pass,
 * and `range` refuses more than [CappedRangeFunction.MAX_ELEMENTS] values. The strings and lists a template builds without
 * printing them are bounded too (see [SqlLimits]), and a template calls only getters,
 * none with arguments ([SqlMethodAccessValidator]).
 */
internal object SqlTemplateRenderer {
	/** The most characters a render writes, as the documentation pages' renderer allows. */
	const val MAX_RENDERED_CHARS = 4 * 1024 * 1024

	/** The deepest a caller's maps and lists may nest, as a Room schema file's JSON may (ProjectSqlFiles.MAX_JSON_DEPTH). */
	const val MAX_VALUE_DEPTH = 64

	/** The most entries a caller's maps and lists may hold in all, in one variable list or one function's result. */
	const val MAX_VALUE_ENTRIES = SqlLimits.MAX_ENTRIES

	/** Names a caller cannot use: what every render adds. */
	val RESERVED_VARIABLES = setOf("project", "render_time")

	/** Pebble's own functions (`max`, `min`, `range`; `block` and `parent` are parsed specially, `i18n` is an extension). */
	private val PEBBLE_FUNCTIONS = setOf("max", "min", "range", "block", "parent", "i18n")

	/** Pebble's literals, exactly as its ExpressionParser spells them: `true()` reads as the literal, never a call. */
	private val PEBBLE_LITERALS = setOf("true", "TRUE", "false", "FALSE", "null", "NULL", "none", "NONE")

	/** Pebble's word operators, exactly as its lexer spells them: `not(x)` reads as the operator, never a call. */
	private val PEBBLE_OPERATORS = setOf("and", "or", "not", "is", "contains", "equals")

	const val IDENT_FILTER = "sql_ident"
	const val LITERAL_FILTER = "sql_literal"

	private val NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")

	/** The filters this engine adds or replaces; a caller's function may not take one of these names (the API reserves them). */
	private val SQL_FILTERS: Map<String, Filter> =
		mapOf(
			IDENT_FILTER to IdentFilter,
			LITERAL_FILTER to LiteralFilter,
			"replace" to BoundedReplaceFilter,
			"join" to BoundedJoinFilter,
			"split" to BoundedSplitFilter,
		)

	/**
	 * Renders [text] (the template [name], for messages). [variables] must already include the reserved ones.
	 *
	 * The render runs on a daemon thread, and the time limit interrupts it. The variables are checked on that thread too, so
	 * an Iterable that never ends its walk is stopped by the time limit. The template's loops, macros and includes
	 * honour that, but a caller's function that ignores the interrupt keeps running on that thread after this throws (the
	 * approved behaviour: nothing can force a thread to stop), so the function's effects go on until it returns.
	 *
	 * @throws SqlTemplateException for anything the template or a function did wrong, or the time limit
	 * @throws IllegalArgumentException for a bad name, value type or time limit
	 */
	fun render(
		name: String,
		text: String,
		variables: Map<String, Any?>,
		functions: Map<String, SqlTemplateFunction>,
		timeoutMillis: Long,
	): String {
		require(timeoutMillis in 1..SqlTemplateService.MAX_TIMEOUT_MILLIS) {
			"timeoutMillis must be from 1 to ${SqlTemplateService.MAX_TIMEOUT_MILLIS}, not $timeoutMillis"
		}
		for (fn in functions.keys) {
			require(NAME.matches(fn)) { "\"$fn\" is not a valid function name: use ASCII letters, digits and _" }
			require(fn !in PEBBLE_FUNCTIONS && fn !in SQL_FILTERS && fn !in PEBBLE_LITERALS && fn !in PEBBLE_OPERATORS) {
				"\"$fn\" is a built-in name"
			}
		}

		val scope = RenderScope()
		val engine =
			ProjectTemplatePebble
				.engineBuilder()
				.autoEscaping(false)
				.cacheActive(false)
				.maxRenderedSize(MAX_RENDERED_CHARS)
				// Lets SqlExtension replace `+` and `~` with the checked ones (SqlLimits).
				.allowOverrideCoreOperators(true)
				// Pebble's default lets a template call any method with arguments, such as l.addAll(l), past every SqlLimits cap.
				.methodAccessValidator(SqlMethodAccessValidator)
				.extension(SqlExtension(functions, scope))
				.build()
		val task =
			FutureTask {
				// Checked copies: an Iterable that can be walked once is walked only here, and the template walks the copy.
				val checker = Checker(scope)
				val checkedVariables = LinkedHashMap<String, Any?>()
				try {
					for ((key, value) in variables) checkedVariables[key] = checker.checked(value, key)
				} catch (e: IllegalArgumentException) {
					throw BadVariable(e)
				}
				val template = engine.getTemplate(text)
				val out = StringWriter()
				// Writable at the top only: `{% set %}` on a caller's name replaces its binding there (Pebble's ScopeChain.set
				// writes to the scope that holds the name).
				template.evaluate(out, LazyMap(checkedVariables, scope, writable = true))
				out.toString()
			}
		val thread = Thread(task, "sql-template-render")
		thread.isDaemon = true
		scope.thread = thread
		thread.start()
		try {
			return task.get(timeoutMillis, TimeUnit.MILLISECONDS)
		} catch (e: TimeoutException) {
			// Ended before the interrupt: a function that catches it can no longer read a value it kept.
			scope.ended = true
			task.cancel(true)
			throw SqlTemplateException("$name: the render did not finish within $timeoutMillis ms", null)
		} catch (e: InterruptedException) {
			scope.ended = true
			task.cancel(true)
			throw e
		} catch (e: ExecutionException) {
			val cause = e.cause
			if (cause is BadVariable) throw cause.cause
			throw failure(name, cause ?: e)
		} finally {
			// Returned, failed or timed out: a lazy value a function kept can no longer be read (RenderScope).
			scope.ended = true
		}
	}

	/**
	 * The render that owns the lazy values ([Lazy]) and the views of the maps and lists the template built ([readOnly]): they
	 * are read only on its [thread] and only until it [ended], so a map or list a function kept cannot call a supplier later
	 * or from another thread, nor race the template on a holder.
	 */
	private class RenderScope {
		@Volatile var thread: Thread? = null

		@Volatile var ended = false

		fun checkReadable(where: String) {
			if (ended || Thread.currentThread() !== thread) {
				throw IllegalStateException(
					"$where was read after its render ended or from another thread: a template value is valid only during the " +
						"render, on its thread",
				)
			}
		}
	}

	private fun failure(
		name: String,
		cause: Throwable,
	): SqlTemplateException {
		var t: Throwable? = cause
		// A caller's exception can have a cause chain that loops (initCause allows A -> B -> A): each one is looked at once.
		val seen: MutableSet<Throwable> = Collections.newSetFromMap(IdentityHashMap())
		while (t != null && seen.add(t)) {
			if (t is FunctionFailure) return SqlTemplateException("$name: ${t.message}", t.cause)
			if (t is QuoteFailure) return SqlTemplateException("$name: ${t.message}", t)
			t = t.cause
		}
		// PebbleException's message names the template's line; a template is its own name here (StringLoader), so leave
		// the template text out of it.
		val message =
			if (cause is PebbleException) {
				buildString {
					append(cause.pebbleMessage ?: cause.javaClass.simpleName)
					cause.lineNumber?.let { append(" (line ").append(it).append(')') }
				}
			} else {
				cause.message ?: cause.javaClass.name
			}
		return SqlTemplateException("$name: $message", cause)
	}

	/** The checked copy of one function result or supplier value ([Checker.checked]). */
	private fun checked(
		value: Any?,
		where: String,
		scope: RenderScope,
	): Any? = Checker(scope).checked(value, where)

	/**
	 * Checks the documented types before the template reads a value, so a wrong one fails the call (or the function or
	 * supplier that gave it), and returns the value with each map and Iterable copied (a map to a map, an Iterable to a
	 * list): the template reads only the copy, so an Iterable that can be walked once, such as a stream's, is walked once,
	 * here. Suppliers are checked when read. A map or list that holds itself, nesting past [MAX_VALUE_DEPTH], or more than
	 * [MAX_VALUE_ENTRIES] entries in all (an endless Iterable, say) is refused with an IllegalArgumentException, not a
	 * StackOverflowError or a walk that never ends. One checker counts the entries of everything it checks, and stops once
	 * its render is interrupted or ended (a function that swallows the interrupt clears the flag, but not [RenderScope.ended]).
	 */
	private class Checker(
		private val scope: RenderScope,
	) {
		private var entries = 0

		/** The maps and lists being copied, by identity: a cyclic list's own hashCode would never return. */
		private val open: MutableSet<Any> = Collections.newSetFromMap(IdentityHashMap())

		fun checked(
			value: Any?,
			where: String,
			depth: Int = 0,
		): Any? =
			when (value) {
				null, is String, is Number, is Boolean, is RoomSchema, is Supplier<*> -> {
					value
				}

				is Map<*, *>, is Iterable<*> -> {
					require(depth < MAX_VALUE_DEPTH) { "$where: maps and lists nest more than $MAX_VALUE_DEPTH deep" }
					require(open.add(value)) { "$where: the value holds itself" }
					try {
						// Explicit iterators: the interrupt is checked before each call into the caller's map, iterator or entry
						// (entries, iterator, hasNext, next, getKey, getValue), so once the render is stopped none of them is
						// called again.
						notStopped()
						if (value is Map<*, *>) {
							val copy = LinkedHashMap<String, Any?>()
							val entrySet = value.entries
							notStopped()
							val entries = entrySet.iterator()
							while (notStopped() && entries.hasNext()) {
								notStopped()
								val entry = entries.next()
								count(where)
								val k = entry.key
								notStopped()
								val v = entry.value
								require(k is String) { "$where: a map key must be a String, not ${k?.javaClass?.name}" }
								copy[k] = checked(v, "$where.$k", depth + 1)
							}
							copy
						} else {
							val copy = ArrayList<Any?>()
							val values = (value as Iterable<*>).iterator()
							while (notStopped() && values.hasNext()) {
								notStopped()
								val v = values.next()
								count(where)
								copy += checked(v, "$where[${copy.size}]", depth + 1)
							}
							copy
						}
					} finally {
						open.remove(value)
					}
				}

				else -> {
					throw IllegalArgumentException("$where: a ${value.javaClass.name} cannot be a template value")
				}
			}

		/** Throws [RenderStopped] once the render is stopped or ended, else returns true, so it can lead a loop's condition. */
		private fun notStopped(): Boolean {
			if (scope.ended || Thread.currentThread().isInterrupted) throw RenderStopped()
			return true
		}

		private fun count(where: String) {
			// A stopped render takes no more of the caller's entries (an iterator that ignores the interrupt would go on).
			notStopped()
			require(++entries <= MAX_VALUE_ENTRIES) { "$where: maps and lists hold more than $MAX_VALUE_ENTRIES entries in all" }
		}
	}

	/** Carries a variable's [IllegalArgumentException] from the render thread to the caller, unchanged. */
	private class BadVariable(
		override val cause: IllegalArgumentException,
	) : RuntimeException(cause)

	/** A checked value as the template sees it: a supplier is read (once, by its holder), maps and lists are wrapped in turn. */
	private fun wrap(
		value: Any?,
		where: String,
		scope: RenderScope,
	): Any? =
		when (value) {
			is Map<*, *> -> {
				@Suppress("UNCHECKED_CAST")
				LazyMap(value as Map<String, Any?>, scope, where = where)
			}

			is Iterable<*> -> {
				// a checked copy already, so a List
				LazyList(value as? List<Any?> ?: value.toList(), where, scope)
			}

			else -> {
				value
			}
		}

	/**
	 * Resolves a supplier the first time it is read and keeps the value. Read only on its render's thread while that render
	 * runs ([RenderScope]): any other read throws IllegalStateException and leaves the holder as it was.
	 */
	private class Lazy(
		private var value: Any?,
		private val where: String,
		private val scope: RenderScope,
		/** True for a value the template set itself: kept as it is, never resolved or wrapped. */
		private var read: Boolean = false,
	) {
		fun get(): Any? {
			scope.checkReadable(where)
			if (!read) {
				val v = value
				if (v is Supplier<*>) {
					// A stopped render calls no more suppliers (a join or loop over lazy values would go on otherwise).
					if (Thread.currentThread().isInterrupted) throw RenderStopped()
					val got =
						try {
							v.get()
						} catch (e: Exception) {
							throw FunctionFailure("the value of $where failed: ${e.message ?: e.javaClass.name}", e)
						}
					// A supplier's value may not itself be a supplier: it would print as its toString().
					if (got is Supplier<*>) throw FunctionFailure("$where: a supplier's value cannot be a supplier", null)
					val copy =
						try {
							checked(got, where, scope)
						} catch (e: IllegalArgumentException) {
							throw FunctionFailure(e.message ?: "bad value", e)
						}
					value = wrap(copy, where, scope)
				} else {
					value = wrap(v, where, scope)
				}
				read = true
			}
			return value
		}
	}

	/**
	 * A map whose values are read lazily; Pebble reaches a variable through [get] and [containsKey]. Read-only, except that
	 * the top-level variables are [writable]: `{% set %}` on a caller's name lands here and replaces the binding without
	 * reading the old value. Its entries compare and hash by key and value (Map.Entry's contract), reading a value only
	 * when asked.
	 */
	private class LazyMap(
		source: Map<String, Any?>,
		private val scope: RenderScope,
		private val writable: Boolean = false,
		/** The map's own path in error messages (`m`, `f(...)`), or empty for the top-level variables. */
		private val where: String = "",
	) : java.util.AbstractMap<String, Any?>() {
		private val lazies = LinkedHashMap<String, Lazy>().apply { for ((k, v) in source) put(k, Lazy(v, path(k), scope)) }

		private fun path(key: String) = if (where.isEmpty()) key else "$where.$key"

		override fun containsKey(key: String?): Boolean = lazies.containsKey(key)

		override fun get(key: String?): Any? = lazies[key]?.get()

		override fun put(
			key: String,
			value: Any?,
		): Any? {
			if (!writable) throw UnsupportedOperationException("a template value is read-only")
			// The old value is not returned, so a supplier the template replaces is never called.
			lazies[key] = Lazy(value, path(key), scope, read = true)
			return null
		}

		override val entries: MutableSet<MutableMap.MutableEntry<String, Any?>>
			get() =
				object : java.util.AbstractSet<MutableMap.MutableEntry<String, Any?>>() {
					override val size get() = lazies.size

					override fun iterator(): MutableIterator<MutableMap.MutableEntry<String, Any?>> {
						val inner = lazies.entries.iterator()
						return object : MutableIterator<MutableMap.MutableEntry<String, Any?>> {
							override fun hasNext() = inner.hasNext()

							override fun next(): MutableMap.MutableEntry<String, Any?> = LazyEntry(inner.next())

							override fun remove() = throw UnsupportedOperationException("a template value is read-only")
						}
					}
				}

		private class LazyEntry(
			private val e: Map.Entry<String, Lazy>,
		) : MutableMap.MutableEntry<String, Any?> {
			override val key get() = e.key
			override val value get() = e.value.get()

			override fun setValue(newValue: Any?): Any? = throw UnsupportedOperationException("a template value is read-only")

			override fun equals(other: Any?) = other is Map.Entry<*, *> && key == other.key && value == other.value

			override fun hashCode() = key.hashCode() xor (value?.hashCode() ?: 0)

			override fun toString() = "$key=$value"
		}
	}

	private class LazyList(
		source: List<Any?>,
		where: String,
		scope: RenderScope,
	) : AbstractList<Any?>() {
		private val lazies = source.mapIndexed { i, v -> Lazy(v, "$where[$i]", scope) }

		override val size get() = lazies.size

		override fun get(index: Int): Any? = lazies[index].get()
	}

	/** Carries a function's failure, with its name, past Pebble's own wrapping. */
	private class FunctionFailure(
		message: String,
		cause: Throwable?,
	) : RuntimeException(message, cause)

	/** A value a quoting filter refused. */
	private class QuoteFailure(
		message: String,
	) : RuntimeException(message)

	private class SqlExtension(
		private val callerFunctions: Map<String, SqlTemplateFunction>,
		private val scope: RenderScope,
	) : AbstractExtension() {
		override fun getFilters(): Map<String, Filter> = SQL_FILTERS

		override fun getBinaryOperators(): List<BinaryOperator> = SqlLimits.binaryOperators

		// An extension's tag and function replace Pebble's core ones of the same name (ExtensionRegistry.put).
		override fun getTokenParsers(): List<TokenParser> = listOf(InterruptibleForTokenParser(), BoundedSetTokenParser())

		override fun getNodeVisitors(): List<NodeVisitorFactory> = listOf(InterruptCheckVisitorFactory)

		override fun getFunctions(): Map<String, Function> =
			callerFunctions.mapValues { (name, fn) -> CallerFunction(name, fn, scope) as Function } + ("range" to CappedRangeFunction)
	}

	private class CallerFunction(
		private val name: String,
		private val fn: SqlTemplateFunction,
		private val scope: RenderScope,
	) : Function {
		// null: Pebble passes the arguments by position, keyed "0", "1"...
		override fun getArgumentNames(): List<String>? = null

		override fun execute(
			args: Map<String, Any?>,
			self: PebbleTemplate?,
			context: EvaluationContext?,
			lineNumber: Int,
		): Any? {
			if (Thread.currentThread().isInterrupted) {
				throw FunctionFailure("$name was not called: the render was stopped", InterruptedException())
			}
			val named = args.keys.filterNot { key -> key.all { it.isDigit() } }
			if (named.isNotEmpty()) {
				throw FunctionFailure("$name(...) at line $lineNumber: named arguments (${named.joinToString()}) are not supported", null)
			}
			// A list or map the template built (a literal, say) reaches the function read-only, as a caller's does.
			val positional = (0 until args.size).map { readOnly(args[it.toString()], scope) }
			val result =
				try {
					fn.call(positional)
				} catch (e: Exception) {
					throw FunctionFailure("$name(...) at line $lineNumber failed: ${e.message ?: e.javaClass.name}", e)
				}
			val copy =
				try {
					checked(result, "$name(...)", scope)
				} catch (e: IllegalArgumentException) {
					throw FunctionFailure(e.message ?: "bad value", e)
				}
			// A supplier is read here as a variable's is: once, with the value checked.
			return Lazy(copy, "$name(...)", scope).get()
		}
	}

	/**
	 * [value] with each map and list in it seen through a read-only view, made as it is read (no copy, so a list a template
	 * nested in itself many times costs nothing here). The caller's own values are read-only already. A view's values are
	 * read only on its render's thread while that render runs, as a lazy value's are ([RenderScope]).
	 */
	private fun readOnly(
		value: Any?,
		scope: RenderScope,
	): Any? =
		when (value) {
			is LazyMap, is LazyList -> value
			is Map<*, *> -> ReadOnlyMap(value, scope)
			is List<*> -> ReadOnlyList(value, scope)
			else -> value
		}

	private class ReadOnlyList(
		private val source: List<*>,
		private val scope: RenderScope,
	) : AbstractList<Any?>() {
		override val size get() = source.size

		override fun get(index: Int): Any? {
			scope.checkReadable("[$index]")
			return readOnly(source[index], scope)
		}
	}

	private class ReadOnlyMap(
		private val source: Map<*, *>,
		private val scope: RenderScope,
	) : AbstractMap<Any?, Any?>() {
		override fun containsKey(key: Any?) = source.containsKey(key)

		override fun get(key: Any?): Any? {
			// A key the map does not hold answers null, as a caller's map does (LazyMap).
			if (!source.containsKey(key)) return null
			scope.checkReadable("$key")
			return readOnly(source[key], scope)
		}

		override val entries: Set<Map.Entry<Any?, Any?>>
			get() =
				object : AbstractSet<Map.Entry<Any?, Any?>>() {
					override val size get() = source.size

					override fun iterator(): Iterator<Map.Entry<Any?, Any?>> {
						val inner = source.entries.iterator()
						return object : Iterator<Map.Entry<Any?, Any?>> {
							override fun hasNext() = inner.hasNext()

							override fun next(): Map.Entry<Any?, Any?> = ReadOnlyEntry(inner.next(), scope)
						}
					}
				}
	}

	/** An entry of a [ReadOnlyMap]: its value is read only when asked, and only while its render runs. */
	private class ReadOnlyEntry(
		private val e: Map.Entry<*, *>,
		private val scope: RenderScope,
	) : Map.Entry<Any?, Any?> {
		override val key get() = e.key
		override val value: Any?
			get() {
				scope.checkReadable("$key")
				return readOnly(e.value, scope)
			}

		override fun equals(other: Any?) = other is Map.Entry<*, *> && key == other.key && value == other.value

		override fun hashCode() = (key?.hashCode() ?: 0) xor (value?.hashCode() ?: 0)

		override fun toString() = "$key=$value"
	}

	private object IdentFilter : Filter {
		override fun getArgumentNames(): List<String>? = null

		override fun apply(
			input: Any?,
			args: Map<String, Any?>?,
			self: PebbleTemplate?,
			context: EvaluationContext?,
			lineNumber: Int,
		): Any = quoteIdentifier(input, lineNumber)
	}

	private object LiteralFilter : Filter {
		override fun getArgumentNames(): List<String>? = null

		override fun apply(
			input: Any?,
			args: Map<String, Any?>?,
			self: PebbleTemplate?,
			context: EvaluationContext?,
			lineNumber: Int,
		): Any = quoteLiteral(input, lineNumber)
	}

	/** `"name"`, with each `"` doubled. Only a string: a number or null as a name is a template mistake. */
	fun quoteIdentifier(
		input: Any?,
		lineNumber: Int = 0,
	): String {
		if (input !is String) throw QuoteFailure("$IDENT_FILTER at line $lineNumber needs a string, not ${describe(input)}")
		// SQLite reads SQL text only up to a NUL, so one would cut the statement short.
		if ('\u0000' in input) throw QuoteFailure("$IDENT_FILTER at line $lineNumber: the name holds a NUL character")
		return "\"" + input.replace("\"", "\"\"") + "\""
	}

	/** A SQL literal that reads back as [input]. */
	fun quoteLiteral(
		input: Any?,
		lineNumber: Int = 0,
	): String =
		when (input) {
			null -> {
				"NULL"
			}

			is String -> {
				if ('\u0000' in input) {
					throw QuoteFailure("$LITERAL_FILTER at line $lineNumber: the string holds a NUL character")
				}
				"'" + input.replace("'", "''") + "'"
			}

			is Boolean -> {
				if (input) "1" else "0"
			}

			is Long, is Int, is Short, is Byte -> {
				signed(input.toString())
			}

			is BigInteger -> {
				// SQLite reads a longer integer literal as a REAL, so it would come back rounded.
				if (input.bitLength() > 63) {
					throw QuoteFailure("$LITERAL_FILTER at line $lineNumber: $input does not fit SQLite's 64-bit INTEGER")
				}
				signed(input.toString())
			}

			is Double, is Float -> {
				val d = (input as Number).toDouble()
				if (d.isNaN() || d.isInfinite()) throw QuoteFailure("$LITERAL_FILTER at line $lineNumber: $d has no SQL literal")
				// Kotlin writes 1.0E10, which SQLite reads as a REAL; a whole number keeps its ".0", so it stays a REAL.
				signed(d.toString())
			}

			is BigDecimal -> {
				// Scale 0 writes bare digits, which SQLite reads as an integer literal: past 64 bits it becomes a rounded REAL.
				// Any other scale writes a '.' or an exponent, which SQLite reads as the REAL it is.
				if (input.scale() == 0 && input.unscaledValue().bitLength() > 63) {
					throw QuoteFailure("$LITERAL_FILTER at line $lineNumber: $input does not fit SQLite's 64-bit INTEGER")
				}
				signed(input.toString())
			}

			else -> {
				throw QuoteFailure("$LITERAL_FILTER at line $lineNumber cannot quote ${describe(input)}")
			}
		}

	/** A negative number in parentheses: spliced after a minus, a bare `-5` would read as the comment `--`. */
	private fun signed(number: String) = if (number.startsWith("-")) "($number)" else number

	private fun describe(value: Any?) = if (value == null) "null" else "a ${value.javaClass.simpleName}"
}
