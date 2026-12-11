package org.appdevforall.sqlitedebugger.engine

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class FakeDebugEngineTest {
	/**
	 * The fake fills a batch up to maxBytes as the native buffer does, so a test that sizes a batch to the
	 * byte gets the real cut. events.bin holds records the C layer wrote, a ROW event among them.
	 */
	@Test
	fun `a batch ends where the native records would`() {
		val bytes = checkNotNull(javaClass.getResourceAsStream("events.bin")).use { it.readBytes() }
		val events = EventDecoder.decode(bytes, bytes.size)
		assertThat(events.map { it.kind }).contains(EventKind.ROW)
		val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
		val recordBytes = mutableListOf<Int>()
		var offset = 0
		while (offset < bytes.size) {
			recordBytes += buffer.getInt(offset)
			offset += recordBytes.last()
		}
		assertThat(recordBytes).hasSize(events.size)

		val engine = FakeDebugEngine()
		events.forEach { engine.addEvent(it) }
		var upTo = 0
		recordBytes.forEachIndexed { i, size ->
			upTo += size
			assertThat(engine.readEvents(0, upTo).events).hasSize(i + 1)
			assertThat(engine.readEvents(0, upTo - 1).events).hasSize(i)
		}
	}

	/**
	 * The native STATEMENT's execution id is its own seq, so the fake's renumbering moves it along, and its
	 * ROW and PROFILE events with it. A ROW or PROFILE whose STATEMENT was not renumbered gets null, so its old
	 * id cannot match a new seq (#2332 review). Null ids and a STATEMENT's id that is not its own seq are left as
	 * given.
	 */
	@Test
	fun `renumbering a STATEMENT keeps its execution id equal to its seq and its events linked`() {
		val engine = FakeDebugEngine()

		fun event(
			kind: EventKind,
			seq: Long,
			executionId: Long?,
		) = Event(seq, kind, 1, 1, seq, null, "SELECT 1", false, false, executionId = executionId)
		engine.addEvent(event(EventKind.STATEMENT, 77, 77))
		engine.addEvent(event(EventKind.ROW, 78, 77))
		engine.addEvent(event(EventKind.STATEMENT, 79, null))
		engine.addEvent(event(EventKind.STATEMENT, 80, 77))
		engine.addEvent(event(EventKind.PROFILE, 81, 77))
		engine.addEvent(event(EventKind.ROW, 82, 50))
		engine.addEvent(event(EventKind.PROFILE, 83, null))
		// an older run's ROW whose id equals the seq STATEMENT 77 was renumbered to
		engine.addEvent(event(EventKind.ROW, 84, 1))
		engine.addEvent(event(EventKind.PROFILE, 85, 1))

		val events = engine.readEvents(0, Int.MAX_VALUE).events
		assertThat(events.map { it.seq }).containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L).inOrder()
		assertThat(events.map { it.executionId }).containsExactly(1L, 1L, null, 77L, 1L, null, null, null, null).inOrder()

		// a new process starts its own numbering: the old process's STATEMENT 77 links nothing there
		engine.restartProcess("run-2")
		engine.addEvent(event(EventKind.ROW, 90, 77))
		val afterRestart = engine.readEvents(0, Int.MAX_VALUE).events
		assertThat(afterRestart.single().executionId).isNull()
	}
}
