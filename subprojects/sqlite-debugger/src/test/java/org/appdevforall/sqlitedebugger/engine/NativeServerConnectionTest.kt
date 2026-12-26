package org.appdevforall.sqlitedebugger.engine

import org.appdevforall.sqlitedebugger.engine.NativeDebugEngine.ConnectionCalls
import org.appdevforall.sqlitedebugger.engine.NativeDebugEngine.NativeServerConnection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Drives the real [NativeServerConnection] over a fake of the native calls it makes. */
class NativeServerConnectionTest {
	/**
	 * Native `query` and `interrupt` as the JNI layer behaves: `interrupt` finds the query only after `query` has
	 * registered it ([registered]); a registered query that is interrupted ends with SQLITE_INTERRUPT.
	 */
	private class FakeCalls : ConnectionCalls {
		val queryCalls = AtomicInteger()
		val interruptCalls = AtomicInteger()

		/** Released once for each [interrupt] that found no query. */
		val missed = Semaphore(0)

		/** Counted down when [query] is entered. */
		val entered = CountDownLatch(1)

		/** [query] waits for this before it registers, if set: the window between its start and its registration. */
		@Volatile var beforeRegister: CountDownLatch? = null

		/** A registered [query] waits for an interrupt, if set. */
		@Volatile var blockUntilInterrupted = false

		@Volatile private var registered = false
		private val interrupted = CountDownLatch(1)

		override fun query(
			handle: Long,
			sql: String,
			args: Array<Any?>,
			names: Array<ByteArray>?,
			offset: Long,
			limits: QueryLimits,
			deadlineMillis: Long,
		): Array<Any?> {
			queryCalls.incrementAndGet()
			entered.countDown()
			beforeRegister?.await(WAIT_S, TimeUnit.SECONDS)
			registered = true
			try {
				if (blockUntilInterrupted && !interrupted.await(WAIT_S, TimeUnit.SECONDS)) fail("the query was never interrupted")
				if (interrupted.count == 0L) {
					throw DebugEngineException(DebugEngineException.SQLITE_INTERRUPT, "interrupted")
				}
			} finally {
				registered = false
			}
			val rows = ArrayList<Array<Any?>>(listOf(arrayOf<Any?>(1L)))
			return arrayOf<Any?>(arrayOf("c"), rows, longArrayOf(0L, 0L), arrayOf<String?>(null))
		}

		/** As [query]: an index analysis, interruptible once registered. */
		override fun suggestIndexes(
			handle: Long,
			sqlUtf8: ByteArray,
			sample: Int,
			deadlineMillis: Long,
		): Array<String?> {
			query(handle, "", emptyArray(), null, 0, QueryLimits(1, 0, 0, 1), deadlineMillis)
			return arrayOf("candidates")
		}

		override fun interrupt(handle: Long): Boolean {
			interruptCalls.incrementAndGet()
			if (!registered) {
				missed.release()
				return false
			}
			interrupted.countDown()
			return true
		}

		override fun close(handle: Long) = Unit
	}

	private val calls = FakeCalls()
	private val conn = NativeServerConnection(7L, calls)
	private val limits = QueryLimits(10, 100, 100, 1000)

	private fun query() = conn.query("select 1", emptyList(), null, 0, limits, 0)

	private class Running(
		block: () -> Any?,
	) {
		@Volatile var result: Any? = null
		val thread = Thread { result = runCatching(block).let { it.getOrNull() ?: it.exceptionOrNull() } }.also { it.start() }

		fun finishesWithin(ms: Long): Boolean {
			thread.join(ms)
			return !thread.isAlive
		}
	}

	private fun assertInterrupted(result: Any?) {
		assertTrue(result.toString(), result is DebugEngineException)
		assertEquals(DebugEngineException.SQLITE_INTERRUPT, (result as DebugEngineException).sqliteCode)
	}

	@Test fun aQueryWithNoInterruptReturnsItsResultAndNeverCallsInterrupt() {
		val r = query()
		assertEquals(listOf("c"), r.columns)
		assertEquals(listOf(listOf<Any?>(1L)), r.rows)
		assertFalse(r.hasMore)
		assertEquals(1, calls.queryCalls.get())
		assertEquals(0, calls.interruptCalls.get())
	}

	/** Reverting b690bab7ba (the `pendingInterrupt` flag): the query reaches the bridge and returns a result. */
	@Test fun aCancelBeforeTheQueryRegistersIsNotLostAndTheQueryNeverReachesNative() {
		conn.interrupt()
		try {
			query()
			fail("the query ran although it was interrupted before it started")
		} catch (e: DebugEngineException) {
			assertInterrupted(e)
		}
		assertEquals(0, calls.queryCalls.get())
		assertEquals("no native query was running to interrupt", 0, calls.interruptCalls.get())
	}

	/** Reverting the retry loop of b4591881d7 to a single attempt: interrupt() gives up, the query then blocks for good. */
	@Test(timeout = 20_000)
	fun aCancelInTheWindowBeforeNativeRegistersTheQueryIsRetriedUntilItLands() {
		val window = CountDownLatch(1)
		calls.beforeRegister = window
		calls.blockUntilInterrupted = true
		val q = Running { query() }
		assertTrue("the query never started", calls.entered.await(5, TimeUnit.SECONDS))
		val i = Running { conn.interrupt() }
		try {
			assertTrue("interrupt() did not retry after a miss", calls.missed.tryAcquire(2, 5, TimeUnit.SECONDS))
			assertTrue("interrupt() returned while the query was still unregistered", i.thread.isAlive)
		} finally {
			window.countDown()
		}
		assertTrue("the query was not interrupted once it registered", q.finishesWithin(5_000))
		assertInterrupted(q.result)
		assertTrue("interrupt() never returned", i.finishesWithin(5_000))
	}

	/** Reverting `querying = false` in query's finally: interrupt() would retry forever and never be recorded as pending. */
	@Test(timeout = 20_000)
	fun anInterruptAfterTheQueryReturnedReturnsAtOnceWithoutCallingNative() {
		query()
		val i = Running { conn.interrupt() }
		assertTrue("interrupt() spun after the query had returned", i.finishesWithin(5_000))
		assertEquals(0, calls.interruptCalls.get())
	}

	/** Reverting the body of clearInterrupt: the stale cancel makes the next query throw. */
	@Test fun clearInterruptDropsACancelLeftByAFinishedCallSoTheNextCallRuns() {
		conn.interrupt()
		conn.clearInterrupt()
		val r = query()
		assertNotNull(r)
		assertEquals(1, calls.queryCalls.get())
	}

	/** The cancel is consumed by the query it cancels; the one after runs. */
	@Test fun aKeptCancelCancelsExactlyOneQuery() {
		conn.interrupt()
		try {
			query()
			fail("expected the kept cancel")
		} catch (e: DebugEngineException) {
			assertInterrupted(e)
		}
		assertEquals(1, query().rows.size)
	}

	/** ADFA-7558 on suggest_indexes: reverting its `interruptible` wrap leaves the cancel pending and the analysis running. */
	@Test(timeout = 20_000)
	fun anInterruptStopsARunningIndexAnalysis() {
		calls.blockUntilInterrupted = true
		val s = Running { conn.suggestIndexes("select 1", 0, 0) }
		assertTrue("the analysis never started", calls.entered.await(5, TimeUnit.SECONDS))
		conn.interrupt()
		assertTrue("the analysis was not interrupted", s.finishesWithin(5_000))
		assertInterrupted(s.result)
	}

	@Test fun aCancelBeforeTheIndexAnalysisStartsIsKeptAndItNeverReachesNative() {
		conn.interrupt()
		assertInterrupted(runCatching { conn.suggestIndexes("select 1", 0, 0) }.exceptionOrNull())
		assertEquals(0, calls.queryCalls.get())
	}

	private companion object {
		const val WAIT_S = 10L
	}
}
