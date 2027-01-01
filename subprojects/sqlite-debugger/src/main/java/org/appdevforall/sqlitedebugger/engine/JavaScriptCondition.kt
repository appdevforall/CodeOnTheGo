package org.appdevforall.sqlitedebugger.engine

import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/** What a script can use besides the statement's values: the functions behind `db.query` and the others that `sqlitedbg_js.c` gives it. */
fun interface JavaScriptHost {
	/**
	 * Called on the thread that evaluates. [args] and the result are null, [Long], [Double], [String], [Boolean] or [ByteArray], the
	 * result also an array of those.
	 */
	fun call(
		name: String,
		args: Array<Any?>,
	): Any?
}

/** The functions of `sqlitedbg_js.c`, each of which answers with a letter and maybe a text. */
internal object JavaScriptBridge {
	init {
		System.loadLibrary("sqlitedbgjs")
	}

	/** `1`, or `E` and what is wrong with [source]. Runs none of it. */
	@JvmStatic
	external fun check(source: ByteArray): ByteArray

	/** Called by C: `[an error's message or null, the result]`. Throws nothing. */
	@JvmStatic
	fun call(
		host: JavaScriptHost,
		name: String,
		args: Array<Any?>,
	): Array<Any?> =
		try {
			arrayOf(null, host.call(name, args))
		} catch (t: Throwable) {
			arrayOf(t.message ?: t.toString(), null)
		}

	/**
	 * `1` if it is true, `0` if not or if it asks for a value the statement lacks, `T` if it took too long or was stopped, or `E` and an
	 * error. [limitMs] can be 0 for none. [run] is for [stop].
	 */
	@JvmStatic
	external fun evaluate(
		source: ByteArray,
		args: Array<Any?>,
		names: Array<Any?>,
		stored: Array<Any?>,
		host: JavaScriptHost,
		limitMs: Int,
		run: Long,
	): ByteArray

	/** Ends the evaluation with this number if it runs. A script that waits for another's end is not stopped: call it again. */
	@JvmStatic
	external fun stop(run: Long)
}

/** Runs a [JavaScriptCondition]. */
interface JavaScript {
	/** What is wrong with [source], or null. */
	fun check(source: String): String?

	/**
	 * Runs [block], which calls [evaluate], once no other thread's script runs: there is one engine.
	 *
	 * @param limitMs how long it may wait; 0 for as long as [wanted]. Another's script can wait for a lock that this thread has.
	 * @throws IllegalStateException if it waited that long.
	 * @throws ConditionStoppedException if it is not [wanted] any more.
	 */
	fun <T> exclusively(
		limitMs: Int,
		wanted: () -> Boolean,
		block: () -> T,
	): T = block()

	/**
	 * @param values by the column each goes with, for `values.price`.
	 * @param limitMs 0 for none.
	 * @param run a number of its own, above 0, for [stop].
	 * @throws ConditionTooSlowException
	 * @throws IllegalStateException with the message of a JavaScript error.
	 */
	fun evaluate(
		source: String,
		args: List<Any?>,
		values: Map<String, Any?>,
		host: JavaScriptHost,
		limitMs: Int,
		run: Long,
	): Boolean

	/** Ends a script from another thread; [evaluate] then throws. */
	fun stop(run: Long)
}

object QuickJs : JavaScript {
	private const val CHECK_WAIT_MS = 5_000

	private val lock = ReentrantLock(true)

	override fun check(source: String): String? {
		val answer = exclusively(CHECK_WAIT_MS, { true }) { text(JavaScriptBridge.check(source.toByteArray(Charsets.UTF_8))) }
		return if (answer.startsWith("E")) answer.drop(1) else null
	}

	override fun <T> exclusively(
		limitMs: Int,
		wanted: () -> Boolean,
		block: () -> T,
	): T {
		val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(limitMs.toLong())
		var interrupted = false
		try {
			while (true) {
				try {
					if (lock.tryLock(50, TimeUnit.MILLISECONDS)) break
				} catch (e: InterruptedException) {
					// The app's, for its own next wait.
					interrupted = true
				}
				if (!wanted()) throw ConditionStoppedException()
				check(limitMs == 0 || System.nanoTime() < end) { "another thread's script was still running after $limitMs ms" }
			}
		} finally {
			if (interrupted) Thread.currentThread().interrupt()
		}
		return try {
			block()
		} finally {
			lock.unlock()
		}
	}

	override fun evaluate(
		source: String,
		args: List<Any?>,
		values: Map<String, Any?>,
		host: JavaScriptHost,
		limitMs: Int,
		run: Long,
	): Boolean {
		val names = values.keys.toTypedArray<Any?>()
		val stored = values.values.toTypedArray()
		val text = source.toByteArray(Charsets.UTF_8)
		val answer = text(JavaScriptBridge.evaluate(text, args.toTypedArray(), names, stored, host, limitMs, run))
		return when (answer[0]) {
			'1' -> true
			'0' -> false
			'T' -> throw ConditionTooSlowException(limitMs)
			else -> throw IllegalStateException(answer.drop(1))
		}
	}

	override fun stop(run: Long) = JavaScriptBridge.stop(run)

	private fun text(answer: ByteArray) = String(answer, Charsets.UTF_8)
}

/** A JavaScript expression on a statement (ADFA-7872): `values.price > 100 && /^a/.test(args[1])`. */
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

/**
 * For a script's `stack()`: class, method, file or null and line or null of each call that led to the statement, the innermost first,
 * without the debugger's and requery's own.
 */
internal fun callersOf(trace: Array<StackTraceElement>): Array<Any?> {
	val own = listOf("org.appdevforall.sqlitedebugger.", "org.appdevforall.sqliterewrite.", "io.requery.")
	return trace
		.dropWhile { frame -> own.any { frame.className.startsWith(it) } }
		.map { arrayOf(it.className, it.methodName, it.fileName, it.lineNumber.toLong().takeIf { line -> line > 0 }) }
		.toTypedArray()
}
