package org.appdevforall.sqlitedebugger.engine

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger

/**
 * A [DebugEngine] for JVM tests of the server (ADFA-7136): connections and events are set by the
 * test, and each query is answered by [answer]. It keeps the real engine's rules that the server
 * relies on: cursors and dropped counts, and refusing to open a path no app connection has open.
 */
class FakeDebugEngine(
	var answer: (path: String, writable: Boolean, sql: String, args: List<Any?>) -> QueryResult = { _, _, _, _ ->
		QueryResult(emptyList(), emptyList(), 0, false)
	},
	/** Answers [ServerConnection.execute] on a writable connection; a read-only one refuses, as the authorizer does. */
	var executeAnswer: (path: String, sql: String, args: List<Any?>) -> ExecuteResult = { _, _, _ -> ExecuteResult(0, null) },
) : DebugEngine {
	var rawPage: (path: String, sql: String) -> QueryResult? = { _, _ -> null }

	val appConnections = mutableListOf<AppConnection>()

	/** Answers suggestIndexes: the path and the SQL. */
	var suggestAnswer: (path: String, sql: String) -> IndexSuggestions = { _, _ -> IndexSuggestions(null, emptyList()) }

	/** Answers parseTree: the path and the SQL. */
	var treeAnswer: (path: String, sql: String) -> String? = { _, _ -> null }

	/** The sample of the last suggestIndexes. */
	var lastSample: Int? = null
		private set

	override var runId = "run-1"
		private set

	/** What a new app process looks like to a client: another [runId], and the event numbers start again at 1. */
	fun restartProcess(newRunId: String) {
		runId = newRunId
		buffered.clear()
		lastSeq = 0
		renumbered.clear()
	}

	/** Events still in the buffer, oldest first; [lastSeq] counts every event made. */
	private val buffered = ArrayDeque<Event>()
	private var lastSeq = 0L

	/** The new seq of each STATEMENT [addEvent] renumbered, by its old seq. */
	private val renumbered = HashMap<Long, Long>()

	var clientConnected = false
		private set

	/** Each setRowCapture call, in order: rows per statement, value bytes, row bytes. */
	val rowCaptureCalls = mutableListOf<Triple<Int, Int, Int>>()

	/** The limits of the last execute. */
	var lastExecuteLimits: QueryLimits? = null
		private set

	/** The SQL and limits of each query, in order. */
	val queries = mutableListOf<Pair<String, QueryLimits>>()

	/** The argNames of the last query: null when its args were bound by position. */
	var lastArgNames: List<String>? = null
		private set

	val openedServerConnections = mutableListOf<Pair<String, Boolean>>()

	/** How many times the server asked to open one, counted before any refusal: [openedServerConnections] holds only successes. */
	var openAttempts = 0
		private set

	/**
	 * When set, each query waits on it before answering. [ServerConnection.interrupt] opens it for the
	 * query waiting on it, which then fails with SQLITE_INTERRUPT, as the native one does.
	 */
	@Volatile var queryGate: CountDownLatch? = null

	/** Released by each query that starts waiting on [queryGate]. */
	val queriesWaiting = Semaphore(0)

	/** Interrupts that reached a running query. */
	val interrupts = AtomicInteger()

	/** Runs at the start of each query, before it takes a pending interrupt: a test seam for a cancel that comes just then. */
	@Volatile var beforeQuery: (() -> Unit)? = null

	/** How many server connections were closed. */
	var closedServerConnections = 0
		private set

	fun addEvent(
		kind: EventKind,
		sql: String,
		connectionId: Long = 1,
		durationNanos: Long? = null,
		executionId: Long? = null,
	) {
		lastSeq++
		buffered.addLast(
			Event(lastSeq, kind, connectionId, 1, lastSeq, durationNanos, sql, false, clientConnected, executionId = executionId),
		)
	}

	/** Adds the event [make] builds for the next number, for the kinds and fields [addEvent] does not set. */
	fun addEvent(make: (seq: Long) -> Event) {
		lastSeq++
		buffered.addLast(make(lastSeq))
	}

	/** Adds [event] as the next one, numbered after the events before it whatever its own [Event.seq]. */
	fun addEvent(event: Event) {
		lastSeq++
		// A native STATEMENT's execution id is its own seq: keep it so when the seq changes, and move the ROW and
		// PROFILE events added after it that name its old seq along with it. A ROW or PROFILE whose STATEMENT was
		// not added this way gets null, as its old id could equal a new seq and link it to the wrong run. Other
		// ids, null or a STATEMENT's that is not its own seq, stay as given.
		val own = event.kind == EventKind.STATEMENT && event.executionId == event.seq
		if (own) renumbered[event.seq] = lastSeq
		val child = event.kind == EventKind.ROW || event.kind == EventKind.PROFILE
		val id = if (child) event.executionId?.let { renumbered[it] } else event.executionId
		buffered.addLast(event.copy(seq = lastSeq, executionId = if (own) lastSeq else id))
	}

	/** Drops the [count] oldest buffered events, as a full native buffer would. */
	fun dropOldest(count: Int) = repeat(count) { buffered.removeFirstOrNull() }

	/**
	 * A record's data as [EventDecoder] reads it: the SQL, or a ROW event's values, each with its header.
	 * TEXT is measured by re-encoding it, which matches the native size only for valid UTF-8.
	 */
	private fun dataBytes(event: Event): Int {
		val row = event.row ?: return event.sql.toByteArray().size
		return EventDecoder.ROW_HEADER_BYTES + row.values.sumOf { EventDecoder.ROW_VALUE_BYTES + cellBytes(it).toInt() }
	}

	private fun cellBytes(value: Any?): Long =
		when (value) {
			is String -> value.toByteArray().size.toLong()
			is ByteArray -> value.size.toLong()
			is Long, is Int, is Double -> 8
			else -> 0
		}

	override fun connections() = appConnections.toList()

	override fun readEvents(
		after: Long,
		maxBytes: Int,
	): EventBatch {
		val reset = after >= lastSeq + 1
		if (reset) return readEvents(0, maxBytes).copy(reset = true)
		val oldest = buffered.firstOrNull()?.seq ?: (lastSeq + 1)
		val dropped = (oldest - 1 - after).coerceAtLeast(0)
		val events = mutableListOf<Event>()
		var bytes = 0
		for (event in buffered) {
			if (event.seq <= after) continue
			// the native record: the header, then its data padded to 8 bytes
			val size = EventDecoder.HEADER_BYTES + (dataBytes(event) + 7) / 8 * 8
			if (bytes + size > maxBytes) break
			bytes += size
			events += event
		}
		return EventBatch(events, events.lastOrNull()?.seq ?: maxOf(after, oldest - 1), dropped)
	}

	override fun setClientConnected(connected: Boolean) {
		clientConnected = connected
	}

	override fun setRowCapture(
		maxRowsPerStatement: Int,
		maxValueBytes: Int,
		maxRowBytes: Int,
	) {
		rowCaptureCalls += Triple(maxRowsPerStatement, maxValueBytes, maxRowBytes)
	}

	override fun openServerConnection(
		path: String,
		writable: Boolean,
	): ServerConnection {
		openAttempts++
		if (path != ":memory:" && appConnections.isEmpty()) {
			throw DebugEngineException(DebugEngineException.SQLITE_MISUSE, "no app connection has opened yet")
		}
		if (path != ":memory:" && appConnections.none { it.path == path }) {
			throw DebugEngineException(14, "unable to open database file: $path") // SQLITE_CANTOPEN
		}
		openedServerConnections += path to writable
		return object : ServerConnection {
			private var closed = false

			// As the native connection: an interrupt while no query runs is kept for the next query.
			private val state = Any()
			private var querying = false
			private var pendingInterrupt = false
			private var waitingOn: CountDownLatch? = null

			@Volatile private var interrupted = false

			override fun interrupt() {
				synchronized(state) {
					if (!querying) {
						pendingInterrupt = true
						return
					}
					interrupted = true
					interrupts.incrementAndGet()
					waitingOn?.countDown()
				}
			}

			override fun clearInterrupt() {
				synchronized(state) { pendingInterrupt = false }
			}

			override fun query(
				sql: String,
				args: List<Any?>,
				argNames: List<String>?,
				offset: Long,
				limits: QueryLimits,
				deadlineMillis: Long,
			): QueryResult {
				check(!closed) { "closed" }
				// the native engine's check, so a limit it refuses fails here too
				limits.requireValid()
				lastArgNames = argNames
				queries += sql to limits
				beforeQuery?.invoke()
				synchronized(state) {
					if (pendingInterrupt) {
						pendingInterrupt = false
						throw DebugEngineException(DebugEngineException.SQLITE_INTERRUPT, "the query was cancelled")
					}
					querying = true
					interrupted = false
				}
				try {
					return answerQuery(sql, args, offset, limits)
				} finally {
					synchronized(state) {
						querying = false
						waitingOn = null
					}
				}
			}

			private fun answerQuery(
				sql: String,
				args: List<Any?>,
				offset: Long,
				limits: QueryLimits,
			): QueryResult {
				queryGate?.let { gate ->
					synchronized(state) { waitingOn = gate }
					queriesWaiting.release()
					if (!interrupted) gate.await()
					if (interrupted) throw DebugEngineException(DebugEngineException.SQLITE_INTERRUPT, "the query was cancelled")
				}
				// A page exactly as given, for an answer the paging rule below cannot produce (an empty page with hasMore).
				rawPage(path, sql)?.let { return it }
				val all = answer(path, writable, sql, args)
				val skip = offset.toInt().coerceAtMost(all.rows.size)
				val rest = all.rows.drop(skip)
				// the native rule: the first row always goes in, then rows while the total stays within the budget
				var taken = 0
				var total = 0L
				for (row in rest) {
					if (taken >= limits.maxRows) break
					val bytes = row.sumOf { cellBytes(it) }
					if (taken > 0 && total + bytes > limits.maxTotalBytes) break
					total += bytes
					taken++
				}
				val columns = all.columns.size
				val cut =
					all.truncatedCellIndexes
						.map { it - skip.toLong() * columns }
						.filter { it >= 0 && it < taken.toLong() * columns }
						.toSet()
				return all.copy(
					rows = rest.take(taken),
					hasMore = rest.size > taken,
					truncatedCells = if (all.truncatedCellIndexes.isEmpty()) all.truncatedCells else cut.size,
					truncatedCellIndexes = cut,
				)
			}

			override fun execute(
				sql: String,
				args: List<Any?>,
				argNames: List<String>?,
				limits: QueryLimits,
				deadlineMillis: Long,
			): ExecuteResult {
				check(!closed) { "closed" }
				lastArgNames = argNames
				lastExecuteLimits = limits
				if (!writable) throw DebugEngineException(DebugEngineException.SQLITE_AUTH, "not authorized")
				return executeAnswer(path, sql, args)
			}

			override fun suggestIndexes(
				sql: String,
				sample: Int,
				deadlineMillis: Long,
			): IndexSuggestions {
				check(!closed) { "closed" }
				lastSample = sample
				return suggestAnswer(path, sql)
			}

			override fun parseTree(
				sql: String,
				maxBytes: Int,
			): String? {
				check(!closed) { "closed" }
				check(!writable) { "parseTree needs a read-only connection" }
				return treeAnswer(path, sql)
			}

			override fun close() {
				if (!closed) closedServerConnections++
				closed = true
			}
		}
	}
}
