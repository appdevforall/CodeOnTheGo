package org.appdevforall.codeonthego.indexing

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.appdevforall.codeonthego.indexing.api.IndexDescriptor
import org.appdevforall.codeonthego.indexing.api.IndexField
import org.appdevforall.codeonthego.indexing.api.IndexQuery
import org.appdevforall.codeonthego.indexing.api.Indexable
import org.appdevforall.codeonthego.indexing.api.indexQuery
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** ADFA-7448: the compiled insert, the writing connection's settings, read-ahead and the log's truncation. */
@RunWith(RobolectricTestRunner::class)
class SQLiteIndexWriteSettingsTest {
	data class Entry(
		override val key: String,
		override val sourceId: String,
		val name: String,
		val kind: String = "CLASS",
		val receiver: String? = null,
		val padding: Int = 0,
	) : Indexable

	/** Called by [descriptor] before serializing each entry, on the writer's thread. */
	@Volatile
	private var onSerialize: (Entry) -> Unit = {}

	private val descriptor =
		object : IndexDescriptor<Entry> {
			override val name = "test_write"
			override val fields =
				listOf(
					IndexField(NAME, prefixSearchable = true),
					IndexField(KIND, selective = false, codes = mapOf("CLASS" to 1, "FUNCTION" to 2)),
					IndexField(RECEIVER, sparse = true),
				)

			override fun fieldValues(entry: Entry) = mapOf(NAME to entry.name, KIND to entry.kind, RECEIVER to entry.receiver)

			override fun serialize(entry: Entry): ByteArray {
				onSerialize(entry)
				val text = listOf(entry.key, entry.sourceId, entry.name, entry.kind, entry.receiver.orEmpty()).joinToString("|")
				return (text + "|" + "x".repeat(entry.padding)).toByteArray()
			}

			override fun deserialize(bytes: ByteArray): Entry {
				val (key, sourceId, name, kind, receiver, padding) = String(bytes).split("|")
				return Entry(key, sourceId, name, kind, receiver.ifEmpty { null }, padding.length)
			}
		}

	private operator fun <E> List<E>.component6() = this[5]

	private val context = ApplicationProvider.getApplicationContext<Context>()

	private fun open(settings: IndexWriteSettings = IndexWriteSettings()) =
		SQLiteIndex(descriptor = descriptor, context = context, dbName = DB_NAME, formatVersion = 1, writeSettings = settings)

	@After
	fun tearDown() {
		context.deleteDatabase(DB_NAME)
	}

	@Test
	fun `every column of a replaced row comes from the new entry`() =
		runTest {
			open().use {
				it.insert(Entry("k1", JAR_A, "Foo", kind = "FUNCTION", receiver = "Bar"))
				val replacement = Entry("k1", JAR_A, "Baz", receiver = "Qux")
				it.insert(replacement)

				assertThat(it.query(IndexQuery.bySource(JAR_A)).toList()).containsExactly(replacement)
				// Each column holds the new value...
				assertThat(it.query(indexQuery { eq(NAME, "Baz") }).toList()).containsExactly(replacement)
				assertThat(it.query(indexQuery { prefix(NAME, "baz") }).toList()).containsExactly(replacement)
				assertThat(it.query(indexQuery { eq(KIND, "CLASS") }).toList()).containsExactly(replacement)
				assertThat(it.query(indexQuery { eq(RECEIVER, "Qux") }).toList()).containsExactly(replacement)
				// ...and none the old one
				assertThat(it.query(indexQuery { prefix(NAME, "foo") }).toList()).isEmpty()
				assertThat(it.query(indexQuery { eq(KIND, "FUNCTION") }).toList()).isEmpty()
				assertThat(it.query(indexQuery { eq(RECEIVER, "Bar") }).toList()).isEmpty()
			}
		}

	@Test
	fun `a batch of entries with and without optional values reads back unchanged`() =
		runTest {
			val entries =
				(0 until 50).map { i ->
					Entry(
						key = "k$i",
						sourceId = if (i % 2 == 0) JAR_A else JAR_B,
						name = "Name$i",
						kind = if (i % 3 == 0) "FUNCTION" else "CLASS",
						receiver = if (i % 5 == 0) "R$i" else null,
					)
				}
			open(IndexWriteSettings(batchSize = 7)).use {
				it.insertAll(entries.asSequence())

				assertThat(it.query(IndexQuery.bySource(JAR_A)).toList() + it.query(IndexQuery.bySource(JAR_B)).toList())
					.containsExactlyElementsIn(entries)

				// The columns queries match on, not only the stored entry
				fun keys(query: IndexQuery) = it.query(query).map { entry -> entry.key }.toList()

				fun keysWhere(predicate: (Entry) -> Boolean) = entries.filter(predicate).map { entry -> entry.key }
				assertThat(keys(indexQuery { eq(KIND, "FUNCTION") }))
					.containsExactlyElementsIn(keysWhere { entry -> entry.kind == "FUNCTION" })
				assertThat(keys(indexQuery { eq(RECEIVER, "R5") })).containsExactly("k5")
				assertThat(keys(indexQuery { eq(NAME, "Name7") })).containsExactly("k7")
				assertThat(keys(indexQuery { prefix(NAME, "name1") }))
					.containsExactlyElementsIn(keysWhere { entry -> entry.name.startsWith("Name1") })
			}
		}

	@Test
	fun `the writing connection takes the checkpoint interval and cache size it is given`() =
		runTest {
			open(IndexWriteSettings(walAutocheckpointPages = 1234, cacheSizeKiB = 5000)).use {
				assertThat(it.writerPragma("wal_autocheckpoint")).isEqualTo("1234")
				assertThat(it.writerPragma("cache_size")).isEqualTo("-5000")
			}
		}

	@Test
	fun `the writing connection has secure delete off`() =
		runTest {
			// Robolectric's SQLite has secure delete on by default, so this fails if opening doesn't
			// turn it off.
			open().use { assertThat(it.writerPragma("secure_delete")).isEqualTo("0") }
		}

	@Test
	fun `configuring a connection turns secure delete off where it was on`() {
		// Starts from on, so this doesn't depend on the test SQLite's default as the test above does.
		// An in-memory database has one connection, which runs every statement here.
		val helper =
			FrameworkSQLiteOpenHelperFactory().create(
				SupportSQLiteOpenHelper.Configuration
					.builder(context)
					.name(null)
					.callback(
						object : SupportSQLiteOpenHelper.Callback(1) {
							override fun onCreate(db: SupportSQLiteDatabase) {}

							override fun onUpgrade(
								db: SupportSQLiteDatabase,
								oldVersion: Int,
								newVersion: Int,
							) {}
						},
					).build(),
			)
		helper.use {
			val db = it.writableDatabase

			fun secureDelete() = db.query("PRAGMA secure_delete").use { c -> if (c.moveToFirst()) c.getString(0) else null }
			db.query("PRAGMA secure_delete = ON").use { c -> c.moveToFirst() }
			assertThat(secureDelete()).isEqualTo("1")

			open().use { index -> index.configureConnection(db) }
			assertThat(secureDelete()).isEqualTo("0")
		}
	}

	@Test
	fun `the bulk settings reach the writing connection`() =
		runTest {
			open(IndexWriteSettings.BULK).use {
				assertThat(it.writerPragma("wal_autocheckpoint")).isEqualTo("10000")
				assertThat(it.writerPragma("cache_size")).isEqualTo("-8000")
			}
		}

	@Test
	fun `the scan reads ahead while the writer is busy`() {
		val batchSize = 2
		val readAhead = 4
		val produced = AtomicInteger()
		val writerBlocked = CountDownLatch(1)
		val releaseWriter = CountDownLatch(1)
		val writerResumed = AtomicBoolean()
		onSerialize = { entry ->
			if (entry.key == "k0") {
				writerBlocked.countDown()
				// Outlasts the wait below, so the scan can't catch up because the writer gave up waiting
				releaseWriter.await(60, TimeUnit.SECONDS)
				writerResumed.set(true)
			}
		}
		val entries =
			flow {
				repeat(20) { i ->
					produced.incrementAndGet()
					emit(Entry("k$i", JAR_A, "Name$i"))
				}
			}

		open(IndexWriteSettings(batchSize = batchSize, readAhead = readAhead)).use { index ->
			val insert = CoroutineScope(Dispatchers.Default).async { index.insertSource(JAR_A, "fp", entries) }
			try {
				assertThat(writerBlocked.await(10, TimeUnit.SECONDS)).isTrue()

				// The writer holds the first batch; the scan has filled the buffer behind it.
				val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
				while (produced.get() < batchSize + readAhead && System.nanoTime() < deadline) {
					Thread.sleep(10)
				}
				assertThat(produced.get()).isAtLeast(batchSize + readAhead)
				assertThat(writerResumed.get()).isFalse()
			} finally {
				releaseWriter.countDown()
				runBlocking { insert.await() }
			}

			val stored = runBlocking { index.query(IndexQuery.bySource(JAR_A)).map { it.key }.toList() }
			assertThat(stored).containsExactlyElementsIn((0 until 20).map { "k$it" })
		}
	}

	@Test
	fun `optimize truncates the write-ahead log`() =
		runTest {
			val wal = File(context.getDatabasePath(DB_NAME).path + "-wal")
			open(IndexWriteSettings(walAutocheckpointPages = 10_000)).use {
				it.insertAll((0 until 1000).map { i -> Entry("k$i", JAR_A, "Name$i", padding = 2000) }.asSequence())
				assertThat(wal.length()).isGreaterThan(1_000_000L)

				it.optimize()

				assertThat(wal.length()).isEqualTo(0L)
				assertThat(it.size()).isEqualTo(1000)
			}
		}

	@Test
	fun `a read-ahead smaller than a batch is refused`() {
		assertThrows(IllegalArgumentException::class.java) { IndexWriteSettings(batchSize = 100, readAhead = 50) }
	}

	@Test
	fun `the build settings keep the journal in memory and never sync, and the defaults keep the write-ahead log`() =
		runTest {
			open(IndexWriteSettings.BUILD).use {
				assertThat(it.writerPragma("journal_mode")).isEqualTo("memory")
				assertThat(it.writerPragma("synchronous")).isEqualTo("0")
			}
			// Robolectric's SQLite gives a connection without a write-ahead log these values anyway, so this
			// pins only the result; the J7 run checks the build's speed (ADFA-7441).
			context.deleteDatabase(DB_NAME)
			open().use { assertThat(it.writerPragma("journal_mode")).isEqualTo("wal") }
		}

	@Test
	fun `a database that is not durable cannot have a write-ahead log`() {
		assertThrows(IllegalArgumentException::class.java) { IndexWriteSettings(durable = false) }
	}

	/** The `CREATE INDEX` statements of the test table, read through a connection of their own. */
	private fun tableIndexes(): Set<String> =
		SQLiteDatabase.openDatabase(context.getDatabasePath(DB_NAME).path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
			db
				.rawQuery("SELECT sql FROM sqlite_master WHERE type = 'index' AND tbl_name = 'test_write' AND sql IS NOT NULL", null)
				.use { c -> buildSet { while (c.moveToNext()) add(c.getString(0)) } }
		}

	@Test
	fun `deferred table indexes are left out until created, then match an index that does not defer them`() =
		runTest {
			open().use { it.insert(Entry("k0", JAR_A, "Plain")) }
			val created = tableIndexes()
			assertThat(created).isNotEmpty()
			context.deleteDatabase(DB_NAME)

			open(IndexWriteSettings(deferTableIndexes = true)).use { index ->
				index.insert(Entry("k1", JAR_A, "Late"))
				assertThat(tableIndexes()).isEmpty()

				index.createTableIndexes()

				assertThat(tableIndexes()).isEqualTo(created)
				assertThat(index.query(indexQuery { prefix(NAME, "late") }).toList()).hasSize(1)
			}
		}

	@Test
	fun `an index opened without deferring creates the table indexes a deferred one left out`() =
		runTest {
			open(IndexWriteSettings(deferTableIndexes = true)).use { it.insert(Entry("k1", JAR_A, "Late")) }
			assertThat(tableIndexes()).isEmpty()

			open().use { }

			assertThat(tableIndexes()).isNotEmpty()
		}

	private companion object {
		const val DB_NAME = "write_settings_test.db"
		const val NAME = "name"
		const val KIND = "kind"
		const val RECEIVER = "receiver"
		const val JAR_A = "/libs/a.jar"
		const val JAR_B = "/libs/b.jar"
	}
}
