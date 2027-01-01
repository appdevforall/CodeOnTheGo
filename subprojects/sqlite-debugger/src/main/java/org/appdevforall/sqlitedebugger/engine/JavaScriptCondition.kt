package org.appdevforall.sqlitedebugger.engine

import java.util.Locale

/** The functions of `sqlitedbg_js.c`, each of which answers with a letter and maybe a text. */
internal object JavaScriptBridge {
	init {
		System.loadLibrary("sqlitedbgjs")
	}

	/** `1`, or `E` and what is wrong with [source]. Runs none of it. */
	@JvmStatic
	external fun check(source: ByteArray): ByteArray

	/** `1` if it is true, `0` if not or if it asks for a value the statement lacks, `T` if it took too long, or `E` and an error. */
	@JvmStatic
	external fun evaluate(
		source: ByteArray,
		args: Array<Any?>,
		names: Array<Any?>,
		stored: Array<Any?>,
		limitMs: Int,
	): ByteArray
}

/** A breakpoint's condition did not end in time. */
class ConditionTooSlowException(
	limitMs: Int,
) : Exception("it did not end within $limitMs ms")

/** Runs a [JavaScriptCondition], with the values of one statement and nothing else. */
interface JavaScript {
	/** What is wrong with [source], or null. */
	fun check(source: String): String?

	/**
	 * @param values by the column each goes with, for `values.price`.
	 * @throws ConditionTooSlowException
	 * @throws IllegalStateException with the message of a JavaScript error.
	 */
	fun evaluate(
		source: String,
		args: List<Any?>,
		values: Map<String, Any?>,
	): Boolean
}

object QuickJs : JavaScript {
	private const val LIMIT_MS = 1_000

	override fun check(source: String): String? {
		val answer = text(JavaScriptBridge.check(source.toByteArray(Charsets.UTF_8)))
		return if (answer.startsWith("E")) answer.drop(1) else null
	}

	override fun evaluate(
		source: String,
		args: List<Any?>,
		values: Map<String, Any?>,
	): Boolean {
		val names = values.keys.toTypedArray<Any?>()
		val stored = values.values.toTypedArray()
		val answer = text(JavaScriptBridge.evaluate(source.toByteArray(Charsets.UTF_8), args.toTypedArray(), names, stored, LIMIT_MS))
		return when (answer[0]) {
			'1' -> true
			'0' -> false
			'T' -> throw ConditionTooSlowException(LIMIT_MS)
			else -> throw IllegalStateException(answer.drop(1))
		}
	}

	private fun text(answer: ByteArray) = String(answer, Charsets.UTF_8)
}

/** A JavaScript expression on the values a statement binds (ADFA-7872): `values.price > 100 && /^a/.test(args[1])`. */
class JavaScriptCondition(
	val text: String,
) {
	init {
		require(text.isNotBlank()) { "is blank." }
	}

	/** Only then is SQLite asked for the columns. */
	val usesColumns = "values" in text

	/** Each of [args] as requery binds it. */
	fun args(args: List<Any?>): List<Any?> = args.map(StatementExpression::asBound)

	/** The first of [args] for each column, by its name in lower case, as `:price` of a [StatementExpression] has it. */
	fun values(
		args: List<Any?>,
		columns: List<ParameterColumn?>,
		typeOf: (ParameterColumn) -> String?,
	): Map<String, Any?> {
		val values = LinkedHashMap<String, Any?>()
		columns.forEachIndexed { i, column ->
			val name = column?.column?.lowercase(Locale.ROOT)
			if (name != null && i < args.size && name !in values) {
				values[name] = StatementExpression.asStored(StatementExpression.asBound(args[i]), typeOf(column))
			}
		}
		return values
	}
}
