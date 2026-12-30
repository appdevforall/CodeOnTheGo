package org.appdevforall.sqlitedebugger.engine

import java.util.UUID

/**
 * [DebugEngine] over the JNI layer of libsqlitedbg.so. Needs requery's libsqlite3x.so in the process:
 * the extension runs inside it, on connections it opens after [install]. Call [install] before
 * anything else; the native state is per process, so every instance shares it.
 */
class NativeDebugEngine : DebugEngine {
	override val runId: String get() = RUN_ID

	/**
	 * Loads requery's SQLite and the debugger's library and registers the extension. Connections
	 * opened before this are never seen, so call it as early as the process allows. Calling it
	 * again, on any instance, does nothing.
	 *
	 * @throws DebugEngineException if SQLite refuses the extension.
	 * @throws UnsatisfiedLinkError if a library is missing.
	 */
	fun install() {
		synchronized(lock) {
			if (installed) return
			System.loadLibrary("sqlite3x")
			System.loadLibrary("sqlitedbg")
			val rc = NativeBridge.install()
			if (rc != 0) {
				throw DebugEngineException(
					if (rc < 0) DebugEngineException.SQLITE_MISUSE else rc,
					if (rc < 0) "libsqlite3x.so is not loaded" else "sqlite3_auto_extension failed with $rc",
				)
			}
			installed = true
		}
	}

	override fun connections(): List<AppConnection> {
		val result = NativeBridge.connections()

		@Suppress("UNCHECKED_CAST")
		val paths = result[1] as Array<String>
		val meta = result[0] as LongArray
		return paths.indices.map { i ->
			val m = i * META_PER_CONNECTION
			AppConnection(
				id = meta[m],
				path = paths[i],
				readOnly = meta[m + 1] != 0L,
				closing = meta[m + 2] != 0L,
				openedAtEpochNanos = meta[m + 3],
				openThreadId = meta[m + 4],
			)
		}
	}

	override fun readEvents(
		after: Long,
		maxBytes: Int,
	): EventBatch {
		val buffer = ByteArray(maxBytes.coerceIn(1, MAX_READ_BYTES))
		val out = LongArray(4)
		NativeBridge.readEvents(after, buffer, out)
		return EventBatch(
			events = EventDecoder.decode(buffer, out[2].toInt()),
			next = out[0],
			dropped = out[1],
			reset = out[3] != 0L,
		)
	}

	/** For [StatementBreakpoints]: [sqlite3] is an app connection that this thread is using. */
	fun tableAccess(
		sqlite3: Long,
		sql: String,
	): List<TableAccess> {
		val result = NativeBridge.tableAccess(sqlite3, sql)
		val verbs = result[0] as IntArray

		@Suppress("UNCHECKED_CAST")
		val names = result[1] as Array<String?>
		return verbs.indices.map { TableAccess(TableVerb.entries[verbs[it]], names[it * 3]!!, names[it * 3 + 1], names[it * 3 + 2]) }
	}

	/** For [StatementBreakpoints], as [tableAccess]. */
	fun parameterColumns(
		sqlite3: Long,
		sql: String,
		count: Int,
	): List<ParameterColumn?> {
		val names = NativeBridge.parameterColumns(sqlite3, sql, count) ?: return emptyList()
		return List(count) { i -> names[i * 2 + 1]?.let { ParameterColumn(names[i * 2], it) } }
	}

	/** For [StatementBreakpoints], as [tableAccess]. */
	fun explainStatement(
		sqlite3: Long,
		sql: String,
	): StatementExplanation {
		val parts = NativeBridge.explainStatement(sqlite3, sql.toByteArray(Charsets.UTF_8), StatementExplanation.MAX_TREE_BYTES)
		val plan =
			parts.drop(2).chunked(3) { (id, parent, detail) ->
				PlanStep(id?.toIntOrNull() ?: 0, parent?.toIntOrNull() ?: 0, detail.orEmpty())
			}
		return StatementExplanation(parts[0], plan, parts[1])
	}

	/** For [StatementBreakpoints], as [tableAccess]. */
	fun changedRows(
		sqlite3: Long,
		sql: String,
	): Long? = NativeBridge.changedRows(sqlite3, sql.toByteArray(Charsets.UTF_8)).takeIf { it >= 0 }

	override fun setClientConnected(connected: Boolean) = NativeBridge.setClientConnected(connected)

	override fun setRowCapture(
		maxRowsPerStatement: Int,
		maxValueBytes: Int,
		maxRowBytes: Int,
	) = NativeBridge.setRowCapture(maxRowsPerStatement, maxValueBytes, maxRowBytes)

	override fun openServerConnection(
		path: String,
		writable: Boolean,
	): ServerConnection = NativeServerConnection(NativeBridge.openServer(path.toByteArray(Charsets.UTF_8), writable))

	/** The per-connection calls [NativeServerConnection] makes into [NativeBridge]; a seam for tests. */
	internal interface ConnectionCalls {
		fun query(
			handle: Long,
			sql: String,
			args: Array<Any?>,
			names: Array<ByteArray>?,
			offset: Long,
			limits: QueryLimits,
			deadlineMillis: Long,
		): Array<Any?>

		fun suggestIndexes(
			handle: Long,
			sqlUtf8: ByteArray,
			sample: Int,
			deadlineMillis: Long,
		): Array<String?>

		fun interrupt(handle: Long): Boolean

		fun close(handle: Long)
	}

	private object NativeCalls : ConnectionCalls {
		override fun query(
			handle: Long,
			sql: String,
			args: Array<Any?>,
			names: Array<ByteArray>?,
			offset: Long,
			limits: QueryLimits,
			deadlineMillis: Long,
		): Array<Any?> =
			NativeBridge.query(
				handle,
				sql,
				args,
				names,
				offset,
				limits.maxRows,
				limits.maxTextBytes,
				limits.maxBlobBytes,
				limits.maxTotalBytes,
				deadlineMillis,
			)

		override fun suggestIndexes(
			handle: Long,
			sqlUtf8: ByteArray,
			sample: Int,
			deadlineMillis: Long,
		): Array<String?> = NativeBridge.suggestIndexes(handle, sqlUtf8, sample, deadlineMillis)

		override fun interrupt(handle: Long): Boolean = NativeBridge.interrupt(handle)

		override fun close(handle: Long) = NativeBridge.close(handle)
	}

	internal class NativeServerConnection(
		private var handle: Long,
		private val calls: ConnectionCalls = NativeCalls,
	) : ServerConnection {
		/** Guards [handle] against [close] while [interrupt] uses it from another thread. */
		private val state = Any()

		/** From before [NativeBridge.query] or [NativeBridge.suggestIndexes] is called until it returns; set under [state]. */
		@Volatile private var querying = false

		/** An [interrupt] that came while no query was running, for the next [query] or [suggestIndexes]. Under [state]. */
		private var pendingInterrupt = false

		/** Runs [block], a native call [interrupt] can reach, after taking a pending interrupt. */
		private fun <T> interruptible(block: () -> T): T {
			synchronized(state) {
				if (pendingInterrupt) {
					pendingInterrupt = false
					throw DebugEngineException(DebugEngineException.SQLITE_INTERRUPT, "the query was cancelled")
				}
				querying = true
			}
			try {
				return block()
			} finally {
				querying = false
			}
		}

		override fun query(
			sql: String,
			args: List<Any?>,
			argNames: List<String>?,
			offset: Long,
			limits: QueryLimits,
			deadlineMillis: Long,
		): QueryResult {
			check(handle != 0L) { "the connection is closed" }
			require(offset >= 0) { "offset $offset is negative" }
			require(argNames == null || argNames.size == args.size) { "${argNames?.size} names for ${args.size} args" }
			limits.requireValid()
			val bound = Array(args.size) { bindable(args[it]) }
			val names = argNames?.map { it.toByteArray(Charsets.UTF_8) }?.toTypedArray()
			val result = interruptible { calls.query(handle, sql, bound, names, offset, limits, deadlineMillis) }

			return rowsOf(result)
		}

		/** The first four elements of what [NativeBridge.query] and [NativeBridge.execute] return. */
		private fun rowsOf(result: Array<Any?>): QueryResult {
			@Suppress("UNCHECKED_CAST")
			val columns = (result[0] as Array<String>).asList()

			@Suppress("UNCHECKED_CAST")
			val rows = (result[1] as List<Array<Any?>>).map { it.asList() }
			val counts = result[2] as LongArray
			val cut = HashSet<Long>()
			for (i in 2 until counts.size) cut += counts[i]
			@Suppress("UNCHECKED_CAST")
			val declaredTypes = (result[3] as Array<String?>).asList()
			return QueryResult(
				columns,
				rows,
				truncatedCells = counts[0].toInt(),
				hasMore = counts[1] != 0L,
				truncatedCellIndexes = cut,
				declaredTypes = declaredTypes,
			)
		}

		override fun suggestIndexes(
			sql: String,
			sample: Int,
			deadlineMillis: Long,
		): IndexSuggestions {
			check(handle != 0L) { "the connection is closed" }
			require(sample in 0..100) { "sample $sample outside 0..100" }
			val utf8 = sql.toByteArray(Charsets.UTF_8)
			val r = interruptible { calls.suggestIndexes(handle, utf8, sample, deadlineMillis) }
			val statements = (0 until (r.size - 1) / 3).map { i -> StatementSuggestion(r[1 + 3 * i] ?: "", r[2 + 3 * i], r[3 + 3 * i]) }
			return IndexSuggestions(r[0], statements)
		}

		override fun execute(
			sql: String,
			args: List<Any?>,
			argNames: List<String>?,
			limits: QueryLimits,
			deadlineMillis: Long,
		): ExecuteResult {
			check(handle != 0L) { "the connection is closed" }
			require(argNames == null || argNames.size == args.size) { "${argNames?.size} names for ${args.size} args" }
			require(limits.maxRows > 0 && limits.maxTextBytes >= 0 && limits.maxBlobBytes >= 0 && limits.maxTotalBytes > 0) {
				"bad limits $limits"
			}
			val result =
				NativeBridge.execute(
					handle,
					sql,
					Array(args.size) { bindable(args[it]) },
					argNames?.map { it.toByteArray(Charsets.UTF_8) }?.toTypedArray(),
					limits.maxRows,
					limits.maxTextBytes,
					limits.maxBlobBytes,
					limits.maxTotalBytes,
					deadlineMillis,
				)
			val counts = result[4] as LongArray
			return ExecuteResult(
				changes = counts[0],
				lastInsertRowid = counts[1].takeIf { it != Long.MIN_VALUE },
				rows = rowsOf(result),
			)
		}

		override fun parseTree(
			sql: String,
			maxBytes: Int,
		): String? {
			check(handle != 0L) { "the connection is closed" }
			return NativeBridge.parseTree(handle, sql, maxBytes)
		}

		override fun interrupt() {
			synchronized(state) {
				if (handle == 0L) return
				if (!querying) {
					pendingInterrupt = true
					return
				}
			}
			// The native side only reaches a call once NativeBridge.query or suggestIndexes has registered it, a few
			// microseconds after querying is set: retry across that gap. It ends when the query returns.
			while (true) {
				synchronized(state) {
					if (handle == 0L || !querying || calls.interrupt(handle)) return
				}
				try {
					Thread.sleep(1)
				} catch (e: InterruptedException) {
					Thread.currentThread().interrupt()
					return
				}
			}
		}

		override fun clearInterrupt() {
			synchronized(state) { pendingInterrupt = false }
		}

		override fun close() {
			synchronized(state) {
				val h = handle
				handle = 0
				if (h != 0L) calls.close(h)
			}
		}

		private fun bindable(value: Any?): Any? =
			when (value) {
				null, is Long, is Double, is String, is ByteArray -> value
				is Int -> value.toLong()
				is Short -> value.toLong()
				is Byte -> value.toLong()
				is Float -> value.toDouble()
				else -> throw IllegalArgumentException("cannot bind a ${value.javaClass.name}")
			}
	}

	private companion object {
		const val META_PER_CONNECTION = 5
		const val MAX_READ_BYTES = 16 shl 20

		/** Random per process, as the event numbers restart at 1 in each; shared by every instance, like the native state. */
		val RUN_ID: String = UUID.randomUUID().toString()

		val lock = Any()
		var installed = false
	}
}
