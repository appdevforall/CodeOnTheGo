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
	 * The native STATEMENT's execution id is its own seq, so the fake's renumbering moves it along. Null ids
	 * and the parent ids of other kinds are left as given.
	 */
	@Test
	fun `renumbering a STATEMENT keeps its execution id equal to its seq`() {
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

		val events = engine.readEvents(0, Int.MAX_VALUE).events
		assertThat(events.map { it.seq }).containsExactly(1L, 2L, 3L, 4L).inOrder()
		assertThat(events.map { it.executionId }).containsExactly(1L, 77L, null, 77L).inOrder()
	}
}
