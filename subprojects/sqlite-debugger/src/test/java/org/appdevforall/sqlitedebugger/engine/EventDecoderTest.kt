package org.appdevforall.sqlitedebugger.engine

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class EventDecoderTest {
	// events.bin is what sqlitedbg_read_events copied out in sqlitedbg_test.c (test.sh --update-fixture);
	// events.tsv is the same records as the C struct reads them: seq, kind, connection, thread, time,
	// duration, flags, rows, changes, execution id, the four counters, then the SQL or, for a row, its values (see write_row_data there).
	private val bytes = resource("events.bin")
	private val table =
		String(resource("events.tsv"), Charsets.UTF_8)
			.trimEnd('\n')
			.split('\n')
			.map { it.split('\t', limit = 15) }

	private fun resource(name: String): ByteArray =
		checkNotNull(javaClass.getResourceAsStream(name)) { "missing fixture $name" }.use { it.readBytes() }

	@Test
	fun `decodes every field of the record the C layer wrote`() {
		val events = EventDecoder.decode(bytes, bytes.size)

		assertThat(events).hasSize(table.size)
		events.zip(table).forEach { (event, row) ->
			assertThat(event.seq).isEqualTo(row[0].toLong())
			assertThat(event.kind.nativeValue).isEqualTo(row[1].toInt())
			assertThat(event.connectionId).isEqualTo(row[2].toLong())
			assertThat(event.threadId).isEqualTo(row[3].toLong())
			assertThat(event.timeEpochNanos).isEqualTo(row[4].toLong())
			assertThat(event.durationNanos).isEqualTo(if (event.kind == EventKind.PROFILE) row[5].toLong() else null)
			assertThat(event.truncated).isEqualTo(row[6].toInt() and 1 != 0)
			assertThat(event.expanded).isEqualTo(row[6].toInt() and 2 != 0)
			assertThat(event.rowsCut).isEqualTo(row[6].toInt() and 4 != 0)
			assertThat(event.rows).isEqualTo(row[7].toLong().takeIf { it >= 0 })
			assertThat(event.changes).isEqualTo(row[8].toLong().takeIf { it >= 0 })
			assertThat(event.executionId).isEqualTo(row[9].toLong().takeIf { it != 0L && event.kind != EventKind.CLOSE })
			val counters = row.subList(10, 14).map { it.toLong().takeIf { n -> n != 0xffffffffL } }
			val decoded = event.counters?.let { listOf(it.fullScanSteps, it.sorts, it.autoIndexRows, it.vmSteps) }
			assertThat(decoded).isEqualTo(counters.takeIf { event.kind == EventKind.PROFILE })
			if (event.kind == EventKind.ROW) {
				assertThat(event.sql).isEmpty()
				assertRow(event.row, row[14])
			} else {
				assertThat(event.row).isNull()
				assertThat(event.sql).isEqualTo(row[14])
			}
		}
	}

	// row is "<columns>/<kept>|" and then each value: a type letter (i, f, t, b, n), "*" if cut, ":" and
	// the value (decimal, %.17g, text, lowercase hex, nothing for NULL).
	private fun assertRow(
		actual: RowValues?,
		row: String,
	) {
		checkNotNull(actual)
		val (counts, values) = row.split('|', limit = 2)
		val (columns, kept) = counts.split('/').map { it.toInt() }
		assertThat(actual.columnCount).isEqualTo(columns)
		assertThat(actual.values).hasSize(kept)
		values.split(',').forEachIndexed { i, token ->
			val (type, text) = token.split(':', limit = 2)
			assertThat(i in actual.cutIndexes).isEqualTo(type.endsWith("*"))
			val value = actual.values[i]
			when (type.trimEnd('*')) {
				"i" -> assertThat(value).isEqualTo(text.toLong())
				"f" -> assertThat(value).isEqualTo(text.toDouble())
				"t" -> assertThat(value).isEqualTo(text)
				"b" -> assertThat((value as ByteArray).joinToString("") { "%02x".format(it) }).isEqualTo(text)
				"n" -> assertThat(value).isNull()
				else -> error("unknown type $type")
			}
		}
	}

	@Test
	fun `the fixture covers every kind and flag and a wide id`() {
		val events = EventDecoder.decode(bytes, bytes.size)

		assertThat(events.map { it.kind }.toSet()).containsExactlyElementsIn(EventKind.values().toList())
		assertThat(events.any { it.truncated }).isTrue()
		assertThat(events.any { it.expanded }).isTrue()
		assertThat(events.any { it.rowsCut }).isTrue()
		assertThat(events.any { (it.changes ?: 0) > 0 }).isTrue()
		// a row with every type, and a cut TEXT and BLOB
		val row = checkNotNull(events.single { it.kind == EventKind.ROW }.row)
		assertThat(row.values.map { it?.javaClass })
			.containsExactly(
				Long::class.javaObjectType,
				Double::class.javaObjectType,
				String::class.java,
				ByteArray::class.java,
				null,
			).inOrder()
		assertThat(row.cutIndexes).containsExactly(2, 3)
		// and their whole sizes: "héllo" is 6 bytes of UTF-8, x'0a0b0c0d0e' 5 (the BLOB keeps none)
		assertThat(row.cutSizes).containsExactly(2, 6, 3, 5)
		assertThat(events.any { it.sql.startsWith("--") }).isTrue()
		// multi-byte text survives, including a character outside the BMP
		assertThat(events.any { it.sql.contains("héllo € 😀") }).isTrue()
		assertThat(events.map { it.seq }).isInOrder()
	}

	@Test
	fun `the header is 96 bytes and the execution id sits at offset 72`() {
		assertThat(EventDecoder.HEADER_BYTES).isEqualTo(96)
		val copy = bytes.copyOf()
		ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN).putLong(72, 77)
		assertThat(EventDecoder.decode(copy, copy.size).first().executionId).isEqualTo(77)
	}

	@Test
	fun `each counter is read from its own field, past Int range, and unknown on its own`() {
		val profile = EventDecoder.decode(bytes, bytes.size).indexOfFirst { it.kind == EventKind.PROFILE }
		val copy = bytes.copyOf()
		val buffer = ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN)
		var at = 0
		repeat(profile) { at += buffer.getInt(at) }
		buffer
			.putInt(at + 80, 11)
			.putInt(at + 84, 12)
			.putInt(at + 88, -1)
			.putInt(at + 92, -2)
		assertThat(EventDecoder.decode(copy, copy.size)[profile].counters)
			.isEqualTo(StatementCounters(fullScanSteps = 11, sorts = 12, autoIndexRows = null, vmSteps = 4294967294))
	}

	@Test
	fun `the fixture's ROW and PROFILE events carry their STATEMENT's id`() {
		val events = EventDecoder.decode(bytes, bytes.size)

		var run: Long? = null
		for (event in events) {
			when {
				event.kind == EventKind.STATEMENT && event.sql.startsWith("-- ") -> {
					assertThat(event.executionId).isNull()
				}

				event.kind == EventKind.STATEMENT -> {
					assertThat(event.executionId).isEqualTo(event.seq)
					run = event.seq
				}

				event.kind == EventKind.CLOSE -> {
					assertThat(event.executionId).isNull()
				}

				else -> {
					assertThat(event.executionId).isEqualTo(run)
				}
			}
		}
		assertThat(events.single { it.kind == EventKind.ROW }.executionId).isNotNull()
	}

	@Test
	fun `ROW records decode their own execution ids`() {
		fun rowRecord(
			seq: Long,
			executionId: Long,
		): ByteArray {
			// the header, then an empty row: columns 0, kept 0
			val record = ByteBuffer.allocate(EventDecoder.HEADER_BYTES + EventDecoder.ROW_HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
			record.putInt(0, record.capacity())
			record.putInt(4, EventKind.ROW.nativeValue)
			record.putLong(8, seq)
			record.putInt(52, EventDecoder.ROW_HEADER_BYTES)
			record.putLong(56, 1)
			record.putLong(64, -1)
			record.putLong(72, executionId)
			return record.array()
		}
		val both = rowRecord(5, 77) + rowRecord(6, 91) + rowRecord(7, 0)

		assertThat(EventDecoder.decode(both, both.size).map { it.executionId }).containsExactly(77L, 91L, null).inOrder()
	}

	@Test
	fun `a record with a 72-byte header is refused`() {
		// a producer built before interface version 4: header 72 bytes, no data
		val old = ByteBuffer.allocate(72).order(ByteOrder.LITTLE_ENDIAN)
		old.putInt(0, 72)
		old.putInt(4, EventKind.CLOSE.nativeValue)

		assertThrows(IllegalArgumentException::class.java) { EventDecoder.decode(old.array(), 72) }
	}

	@Test
	fun `a prefix ending on a record boundary decodes to those records`() {
		val firstRecordBytes = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getInt(0)

		assertThat(EventDecoder.decode(bytes, firstRecordBytes)).hasSize(1)
		assertThat(EventDecoder.decode(bytes, 0)).isEmpty()
	}

	@Test
	fun `a cut-off record is refused`() {
		val firstRecordBytes = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getInt(0)

		assertThrows(IllegalArgumentException::class.java) { EventDecoder.decode(bytes, firstRecordBytes - 8) }
		assertThrows(IllegalArgumentException::class.java) { EventDecoder.decode(bytes, EventDecoder.HEADER_BYTES - 1) }
		assertThrows(IllegalArgumentException::class.java) { EventDecoder.decode(bytes, bytes.size + 1) }
	}

	@Test
	fun `a malformed header is refused`() {
		fun patched(
			offset: Int,
			value: Int,
		): ByteArray {
			val copy = bytes.copyOf()
			ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN).putInt(offset, value)
			return copy
		}

		// record_bytes not a multiple of 8, smaller than the header, and an unknown kind
		for (broken in listOf(patched(0, 60), patched(0, 48), patched(4, 9), patched(4, 0))) {
			assertThrows(IllegalArgumentException::class.java) { EventDecoder.decode(broken, broken.size) }
		}
		// sql_bytes longer than the record holds
		val big = patched(52, 100000)
		assertThrows(IllegalArgumentException::class.java) { EventDecoder.decode(big, big.size) }
		val negative = patched(52, -1)
		assertThrows(IllegalArgumentException::class.java) { EventDecoder.decode(negative, negative.size) }
	}

	@Test
	fun `a malformed row is refused`() {
		val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
		var offset = 0
		while (buffer.getInt(offset + 4) != EventKind.ROW.nativeValue) offset += buffer.getInt(offset)
		val data = offset + EventDecoder.HEADER_BYTES

		fun patched(
			at: Int,
			value: Int,
		): ByteArray {
			val copy = bytes.copyOf()
			ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN).putInt(at, value)
			return copy
		}

		// kept above columns; its stored bytes past the row;
		// an unknown type in the first value's type byte (and its neighbours left alone)
		val first = data + 8
		for (broken in listOf(
			patched(data + 4, 99),
			patched(first + 4, 100000),
			patched(first, 9),
		)) {
			assertThrows(IllegalArgumentException::class.java) { EventDecoder.decode(broken, broken.size) }
		}
		// stored and full both 4: the value is not cut, so it is the width check that refuses it
		val narrow = patched(first + 4, 4).also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putInt(first + 8, 4) }
		val e = assertThrows(IllegalArgumentException::class.java) { EventDecoder.decode(narrow, narrow.size) }
		assertThat(e.message).contains("number 0 is 4 bytes")
	}

	@Test
	fun `a number or null that claims to be cut is refused`() {
		// One ROW record: the 96-byte header, the row header (1 column, 1 value kept), one value header,
		// then 8 bytes of value data (none for NULL), padded to a multiple of 8.
		fun rowWithValue(
			type: Int,
			stored: Int,
			full: Int,
		): ByteArray {
			val data = EventDecoder.ROW_HEADER_BYTES + EventDecoder.ROW_VALUE_BYTES + stored
			val record = ByteBuffer.allocate((EventDecoder.HEADER_BYTES + data + 7) and 7.inv()).order(ByteOrder.LITTLE_ENDIAN)
			record.putInt(0, record.capacity())
			record.putInt(4, EventKind.ROW.nativeValue)
			record.putLong(8, 1)
			record.putInt(52, data)
			record.putLong(56, 1)
			record.putLong(64, -1)
			val row = EventDecoder.HEADER_BYTES
			record.putInt(row, 1)
			record.putInt(row + 4, 1)
			val value = row + EventDecoder.ROW_HEADER_BYTES
			record.put(value, type.toByte())
			record.put(value + 1, if (full > stored) 1 else 0)
			record.putInt(value + 4, stored)
			record.putInt(value + 8, full)
			return record.array()
		}
		// whole values decode, so the refusals below are down to full_bytes
		val integer = rowWithValue(1, 8, 8)
		assertThat(
			EventDecoder
				.decode(integer, integer.size)
				.single()
				.row!!
				.values,
		).containsExactly(0L)
		val nothing = rowWithValue(5, 0, 0)
		assertThat(
			EventDecoder
				.decode(nothing, nothing.size)
				.single()
				.row!!
				.values,
		).containsExactly(null)
		// INTEGER and FLOAT with 8 stored of 9, and NULL with 0 stored of 1, each flagged cut
		for (broken in listOf(rowWithValue(1, 8, 9), rowWithValue(2, 8, 9), rowWithValue(5, 0, 1))) {
			assertThrows(IllegalArgumentException::class.java) { EventDecoder.decode(broken, broken.size) }
		}
	}

	// One ROW record holding one TEXT value of 0 stored bytes of 1, flagged cut with cutByte, with reserved set.
	private fun cutTextRow(
		cutByte: Int,
		reserved: Int,
	): ByteArray {
		val data = EventDecoder.ROW_HEADER_BYTES + EventDecoder.ROW_VALUE_BYTES
		val record = ByteBuffer.allocate((EventDecoder.HEADER_BYTES + data + 7) and 7.inv()).order(ByteOrder.LITTLE_ENDIAN)
		record.putInt(0, record.capacity())
		record.putInt(4, EventKind.ROW.nativeValue)
		record.putLong(8, 1)
		record.putInt(52, data)
		record.putLong(56, 1)
		record.putLong(64, -1)
		val row = EventDecoder.HEADER_BYTES
		record.putInt(row, 1)
		record.putInt(row + 4, 1)
		val value = row + EventDecoder.ROW_HEADER_BYTES
		record.put(value, 3)
		record.put(value + 1, cutByte.toByte())
		record.putShort(value + 2, reserved.toShort())
		record.putInt(value + 4, 0)
		record.putInt(value + 8, 1)
		return record.array()
	}

	@Test
	fun `a cut flag other than 0 or 1 is refused`() {
		val valid = cutTextRow(1, 0)
		val row = EventDecoder.decode(valid, valid.size).single().row!!
		assertThat(row.values).containsExactly("")
		for (cutByte in listOf(2, 0xff)) {
			val broken = cutTextRow(cutByte, 0)
			val e = assertThrows(IllegalArgumentException::class.java) { EventDecoder.decode(broken, broken.size) }
			assertThat(e.message).contains("cut=$cutByte")
		}
	}

	@Test
	fun `a value with a non-zero reserved field is refused`() {
		for (reserved in listOf(1, 0x100)) {
			val broken = cutTextRow(1, reserved)
			val e = assertThrows(IllegalArgumentException::class.java) { EventDecoder.decode(broken, broken.size) }
			assertThat(e.message).contains("reserved=$reserved")
		}
	}

	@Test
	fun `a row with more values than its bytes hold is refused before they are read`() {
		val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
		var offset = 0
		while (buffer.getInt(offset + 4) != EventKind.ROW.nativeValue) offset += buffer.getInt(offset)
		val data = offset + EventDecoder.HEADER_BYTES
		val huge = bytes.copyOf()
		ByteBuffer
			.wrap(huge)
			.order(ByteOrder.LITTLE_ENDIAN)
			.putInt(data, Int.MAX_VALUE)
			.putInt(data + 4, Int.MAX_VALUE)

		// columns = kept = Int.MAX_VALUE passes the kept <= columns check; sizing the value list from it threw
		// OutOfMemoryError before the first value's check could refuse the row
		val e = assertThrows(IllegalArgumentException::class.java) { EventDecoder.decode(huge, huge.size) }
		assertThat(e.message).contains("kept=${Int.MAX_VALUE}")
	}
}
