package org.appdevforall.codeonthego.indexing

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.appdevforall.codeonthego.indexing.api.IndexDescriptor
import org.appdevforall.codeonthego.indexing.api.IndexField
import org.appdevforall.codeonthego.indexing.api.IndexQuery
import org.appdevforall.codeonthego.indexing.api.Indexable
import org.appdevforall.codeonthego.indexing.api.PathLink
import org.appdevforall.codeonthego.indexing.api.indexQuery
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/** ADFA-7441: one source exported to a file and imported into another index. */
@RunWith(RobolectricTestRunner::class)
class SQLiteIndexExportImportTest {
	data class Entry(
		override val key: String,
		override val sourceId: String,
		val name: String,
		val pkg: String,
		val owner: String?,
		val kind: String,
		val note: String?,
	) : Indexable

	private object Descriptor : IndexDescriptor<Entry> {
		override val name = TABLE
		override val fields =
			listOf(
				IndexField(NAME, prefixSearchable = true),
				IndexField(PKG, interned = true),
				IndexField(OWNER, sparse = true, interned = true),
				IndexField(KIND, selective = false, codes = mapOf("CLASS" to 1, "METHOD" to 2)),
				IndexField(NOTE, sparse = true),
			)
		override val restoredFields = listOf(NAME, PKG, OWNER, KIND, NOTE)
		override val keyPrefixField = OWNER

		override fun packageOf(entry: Entry) = entry.pkg

		override fun fieldValues(entry: Entry) =
			mapOf(NAME to entry.name, PKG to entry.pkg, OWNER to entry.owner, KIND to entry.kind, NOTE to entry.note)

		override fun serialize(entry: Entry) = "payload:${entry.key}".toByteArray()

		override fun deserialize(bytes: ByteArray): Entry = throw UnsupportedOperationException("needs its columns")

		override fun deserialize(
			bytes: ByteArray,
			key: String,
			sourceId: String,
			restored: Map<String, String?>,
		): Entry {
			check(String(bytes) == "payload:$key") { "payload ${String(bytes)} for $key" }

			fun field(name: String) = restored.getValue(name)
			return Entry(key, sourceId, field(NAME)!!, field(PKG)!!, field(OWNER), field(KIND)!!, field(NOTE))
		}
	}

	private val context = ApplicationProvider.getApplicationContext<Context>()
	private val file: File get() = File(context.cacheDir, "export.db")

	private fun open(
		db: String,
		format: Int = 1,
	) = SQLiteIndex(descriptor = Descriptor, context = context, dbName = db, formatVersion = format, contentIdentity = true)

	@After
	fun tearDown() {
		context.deleteDatabase(BUILT)
		context.deleteDatabase(PHONE)
		SQLiteDatabase.deleteDatabase(file)
	}

	private val entries =
		listOf(
			Entry("com.example.Foo", ID, "Foo", "com.example", null, "CLASS", null),
			Entry("com.example.Foo.bar", ID, "bar", "com.example", "com.example.Foo", "METHOD", "n1"),
			Entry("com.example.Foo.Inner", ID, "Inner", "com.example", "com.example.Foo", "CLASS", null),
			Entry("odd.Key", ID, "x", "com.example.sub", "com.example.Foo", "METHOD", null),
			Entry("\u0001starts.with.marker", ID, "y", "com.example.sub", null, "METHOD", null),
		)

	/** Builds [ID] from [entries] in a separate index, as the build does, and exports it to [file]. */
	private suspend fun export(format: Int = 1) {
		open(BUILT, format).use { built ->
			built.linkPaths(listOf(PathLink("/built/lib.jar", "s", ID)), 0L)
			built.insertSource(ID, ID, entries.asFlow())
			built.exportSource(ID, file)
		}
	}

	@Test
	fun `an imported source reads back the same entries, packages and key hashes as the one built`() =
		runTest {
			export()
			open(PHONE).use { phone ->
				phone.linkPaths(listOf(PathLink(PATH, "s", ID)), 0L)
				assertThat(phone.importSource(ID, ID, file)).isEqualTo(entries.size)

				val read = phone.query(IndexQuery.bySource(PATH)).toList()
				assertThat(read).containsExactlyElementsIn(entries.map { it.copy(sourceId = PATH) })
				for (entry in entries) assertThat(phone.get(entry.key)?.key).isEqualTo(entry.key)
				assertThat(phone.subpackages("com", listOf(PATH))).containsExactly("com.example")
				assertThat(phone.containsPackage("com.example.sub", listOf(PATH))).isTrue()
				assertThat(phone.sourceFingerprint(ID)).isEqualTo(ID)
			}
			assertThat(rawRows(PHONE, "SELECT _key, _khash FROM $TABLE")).isEqualTo(rawRows(BUILT, "SELECT _key, _khash FROM $TABLE"))
		}

	@Test
	fun `interned values get the importing index's ids`() =
		runTest {
			export()
			open(PHONE).use { phone ->
				// Another source first, so the phone's ids for the shared values differ from the file's.
				phone.linkPaths(listOf(PathLink("/other.jar", "s", "other")), 0L)
				phone.insertSource("other", "other", listOf(Entry("z.Z", "other", "Z", "z", "com.example.Foo", "CLASS", null)).asFlow())
				phone.linkPaths(listOf(PathLink(PATH, "s", ID)), 0L)
				phone.importSource(ID, ID, file)

				val members = phone.query(indexQuery { eq(OWNER, "com.example.Foo") }).map { it.key }.toList()
				assertThat(members).containsExactly("z.Z", "com.example.Foo.bar", "com.example.Foo.Inner", "odd.Key")
				assertThat(phone.query(indexQuery { eq(PKG, "com.example") }).count()).isEqualTo(3)
			}
			assertThat(rawRows(PHONE, "SELECT value FROM ${TABLE}_strings").distinct().size)
				.isEqualTo(rawRows(PHONE, "SELECT value FROM ${TABLE}_strings").size)
		}

	@Test
	fun `a name prefix query finds imported rows ignoring ASCII case`() =
		runTest {
			export()
			open(PHONE).use { phone ->
				phone.linkPaths(listOf(PathLink(PATH, "s", ID)), 0L)
				phone.importSource(ID, ID, file)
				assertThat(phone.query(indexQuery { prefix(NAME, "IN") }).map { it.key }.toList()).containsExactly("com.example.Foo.Inner")
			}
		}

	@Test
	fun `a file from another format is rejected and nothing is written`() =
		runTest {
			export(format = 2)
			open(PHONE).use { phone ->
				phone.linkPaths(listOf(PathLink(PATH, "s", ID)), 0L)
				val error = assertThrows(IllegalArgumentException::class.java) { runBlocking { phone.importSource(ID, ID, file) } }
				assertThat(error).hasMessageThat().contains("does not match")
				assertThat(phone.sourceFingerprint(ID)).isNull()
				assertThat(phone.query(IndexQuery.bySource(PATH)).toList()).isEmpty()
			}
		}

	@Test
	fun `an import replaces the source's earlier rows`() =
		runTest {
			export()
			open(PHONE).use { phone ->
				phone.linkPaths(listOf(PathLink(PATH, "s", ID)), 0L)
				phone.insertSource(ID, "old", listOf(Entry("gone.Gone", ID, "Gone", "gone", null, "CLASS", null)).asFlow())
				phone.importSource(ID, ID, file)

				assertThat(phone.get("gone.Gone")).isNull()
				assertThat(phone.containsPackage("gone", listOf(PATH))).isFalse()
				assertThat(phone.query(IndexQuery.bySource(PATH)).count()).isEqualTo(entries.size)
			}
		}

	/** Builds [ID] from [count] classes `p.C<n>` and exports it to [file]. */
	private suspend fun exportClasses(count: Int) {
		open(BUILT).use { built ->
			built.linkPaths(listOf(PathLink("/built/lib.jar", "s", ID)), 0L)
			built.insertSource(ID, ID, classes(count).asFlow())
			built.exportSource(ID, file)
		}
	}

	private fun classes(count: Int) = (0 until count).map { Entry("p.C$it", ID, "C$it", "p", null, "CLASS", null) }

	private fun phoneWithBatchesOf10() =
		SQLiteIndex(Descriptor, context, PHONE, 1, writeSettings = IndexWriteSettings(batchSize = 10), contentIdentity = true)

	@Test
	fun `an import in several batches imports every row`() =
		runTest {
			for (count in listOf(25, 20)) {
				exportClasses(count)
				phoneWithBatchesOf10().use { phone ->
					phone.linkPaths(listOf(PathLink(PATH, "s", ID)), 0L)
					assertThat(phone.importSource(ID, ID, file)).isEqualTo(count)
					assertThat(phone.query(IndexQuery.bySource(PATH)).count()).isEqualTo(count)
					assertThat(phone.sourceFingerprint(ID)).isEqualTo(ID)
				}
				tearDown()
			}
		}

	@Test
	fun `an import reports the rows imported so far after each batch`() =
		runTest {
			exportClasses(25)
			phoneWithBatchesOf10().use { phone ->
				phone.linkPaths(listOf(PathLink(PATH, "s", ID)), 0L)
				val reported = mutableListOf<Int>()
				phone.importSource(ID, ID, file) { reported += it }
				assertThat(reported).containsExactly(10, 20, 25).inOrder()
			}
		}

	@Test
	fun `an import failing after a batch is not completed, and a scan afterwards replaces its rows`() =
		runTest {
			exportClasses(25)
			// The 15th row, in the second batch, names a package id the file has no string for, so importing it throws.
			SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
				db.execSQL("UPDATE rows SET f_pkg = 999999 WHERE rowid = (SELECT rowid FROM rows ORDER BY rowid LIMIT 1 OFFSET 14)")
			}
			phoneWithBatchesOf10().use { phone ->
				phone.linkPaths(listOf(PathLink(PATH, "s", ID)), 0L)
				phone.insertSource(ID, "old", listOf(Entry("gone.Gone", ID, "Gone", "gone", null, "CLASS", null)).asFlow())

				assertThrows(IllegalStateException::class.java) { runBlocking { phone.importSource(ID, ID, file) } }
				assertThat(phone.sourceFingerprint(ID)).isNull()
				assertThat(phone.get("gone.Gone")).isNotNull()
				assertThat(rawRows(PHONE, "SELECT _key FROM $TABLE WHERE _key LIKE 'p.C%'")).hasSize(10)

				phone.insertSource(ID, ID, listOf(Entry("p.Scanned", ID, "Scanned", "p", null, "CLASS", null)).asFlow())
				assertThat(phone.sourceFingerprint(ID)).isEqualTo(ID)
				assertThat(rawRows(PHONE, "SELECT _key FROM $TABLE")).containsExactly(listOf("p.Scanned"))
			}
		}

	@Test
	fun `a source that is not completely indexed cannot be exported`() =
		runTest {
			open(BUILT).use { built ->
				built.linkPaths(listOf(PathLink("/built/lib.jar", "s", ID)), 0L)
				val error = assertThrows(IllegalArgumentException::class.java) { runBlocking { built.exportSource(ID, file) } }
				assertThat(error).hasMessageThat().contains("not completely indexed")
			}
		}

	@Test
	fun `the exported file holds no key hash, source number or generation`() =
		runTest {
			export()
			val columns =
				SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
					db.rawQuery("PRAGMA table_info(rows)", null).use { c -> buildList { while (c.moveToNext()) add(c.getString(1)) } }
				}
			assertThat(columns).containsExactly("_key", "f_name", "f_pkg", "f_owner", "f_kind", "f_note", "_payload").inOrder()
			assertThat(rawRows(file.path, "SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'rows'")).isEmpty()
		}

	private fun rawRows(
		db: String,
		sql: String,
	): List<List<String?>> {
		val path = if (db.startsWith("/")) db else context.getDatabasePath(db).path
		return SQLiteDatabase
			.openDatabase(path, null, SQLiteDatabase.OPEN_READONLY)
			.use { d ->
				d.rawQuery(sql, null).use { c ->
					buildList { while (c.moveToNext()) add((0 until c.columnCount).map { c.getString(it) }) }
				}
			}.sortedBy { it.toString() }
	}

	private companion object {
		const val BUILT = "export_built.db"
		const val PHONE = "export_phone.db"
		const val TABLE = "test_export"
		const val ID = "c1:0123456789abcdef0123456789abcdef"
		const val PATH = "/phone/somewhere/lib.jar"

		const val NAME = "name"
		const val PKG = "pkg"
		const val OWNER = "owner"
		const val KIND = "kind"
		const val NOTE = "note"
	}
}
