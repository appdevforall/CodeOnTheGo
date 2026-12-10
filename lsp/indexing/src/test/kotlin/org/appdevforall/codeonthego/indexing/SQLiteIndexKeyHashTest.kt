package org.appdevforall.codeonthego.indexing

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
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

/**
 * ADFA-7485 format 10: rows are keyed by a hash of the key, a key is stored without its prefix
 * field's value, and a prefix-searchable field is indexed with COLLATE NOCASE.
 */
@RunWith(RobolectricTestRunner::class)
class SQLiteIndexKeyHashTest {
	data class Entry(
		override val key: String,
		override val sourceId: String,
		val name: String,
		val owner: String?,
	) : Indexable

	private fun descriptor(prefixField: String?) =
		object : IndexDescriptor<Entry> {
			override val name = TABLE
			override val fields = listOf(IndexField(NAME, prefixSearchable = true), IndexField(OWNER, sparse = true))
			override val restoredFields = listOf(NAME, OWNER)
			override val keyPrefixField = prefixField

			override fun fieldValues(entry: Entry) = mapOf(NAME to entry.name, OWNER to entry.owner)

			override fun serialize(entry: Entry) = ByteArray(0)

			override fun deserialize(bytes: ByteArray): Entry = throw UnsupportedOperationException("needs its columns")

			override fun deserialize(
				bytes: ByteArray,
				key: String,
				sourceId: String,
				restored: Map<String, String?>,
			) = Entry(key, sourceId, restored.getValue(NAME)!!, restored.getValue(OWNER))
		}

	private val context = ApplicationProvider.getApplicationContext<Context>()

	private fun open(prefixField: String? = OWNER) =
		SQLiteIndex(descriptor = descriptor(prefixField), context = context, dbName = DB_NAME, formatVersion = 1)

	@After
	fun tearDown() {
		context.deleteDatabase(DB_NAME)
	}

	@Test
	fun `the key hash is pinned, since databases built elsewhere store it`() {
		assertThat(SQLiteIndex.keyHash("")).isEqualTo(EMPTY_HASH)
		assertThat(SQLiteIndex.keyHash("java.lang.String")).isEqualTo(STRING_HASH)
		assertThat(SQLiteIndex.keyHash("a")).isNotEqualTo(SQLiteIndex.keyHash("b"))
	}

	@Test
	fun `a key that starts with its prefix is stored without it and reads back whole`() =
		runTest {
			val member = Entry("com.example.Foo.bar", JAR, "bar", owner = "com.example.Foo")
			open().use {
				it.insert(member)

				assertThat(it.get(member.key)).isEqualTo(member)
				assertThat(it.query(IndexQuery.bySource(JAR)).toList()).containsExactly(member)
			}
			assertThat(storedKeys()).containsExactly(".bar")
		}

	@Test
	fun `a key that does not start with its prefix is stored whole and reads back`() =
		runTest {
			val odd = Entry("other.Key", JAR, "x", owner = "com.example.Foo")
			val topLevel = Entry("com.example.Top", JAR, "Top", owner = null)
			open().use {
				it.insert(odd)
				it.insert(topLevel)

				assertThat(it.get(odd.key)).isEqualTo(odd)
				assertThat(it.get(topLevel.key)).isEqualTo(topLevel)
			}
			assertThat(storedKeys()).containsExactly("\u0001other.Key", "com.example.Top")
		}

	@Test
	fun `without a key prefix field every key is stored whole`() =
		runTest {
			val member = Entry("com.example.Foo.bar", JAR, "bar", owner = "com.example.Foo")
			open(prefixField = null).use {
				it.insert(member)
				assertThat(it.get(member.key)).isEqualTo(member)
			}
			assertThat(storedKeys()).containsExactly("com.example.Foo.bar")
		}

	@Test
	fun `a key prefix field must be restored`() {
		val descriptor =
			object : IndexDescriptor<Entry> by descriptor(OWNER) {
				override val restoredFields = listOf(NAME)
			}
		val error = assertThrows(IllegalArgumentException::class.java) { SQLiteIndex(descriptor, context, DB_NAME, 1) }
		assertThat(error).hasMessageThat().contains("must be restored")
	}

	@Test
	fun `a key lookup returns only the row whose rebuilt key matches, though another shares its hash`() =
		runTest {
			val entry = Entry("com.example.Foo.bar", JAR, "bar", owner = "com.example.Foo")
			val other = Entry("com.example.Foo.baz", JAR2, "baz", owner = "com.example.Foo")
			open().use {
				it.insert(entry)
				it.insert(other)
			}
			// Give the other source's row the first key's hash, as a collision would.
			SQLiteDatabase.openDatabase(context.getDatabasePath(DB_NAME).path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
				db.execSQL("UPDATE $TABLE SET _khash = ? WHERE _key = '.baz'", arrayOf<Any>(SQLiteIndex.keyHash(entry.key)))
			}
			open().use {
				assertThat(it.query(IndexQuery(key = entry.key)).toList()).containsExactly(entry)
				assertThat(it.query(IndexQuery(key = entry.key, sourceId = JAR2)).toList()).isEmpty()
			}
		}

	@Test
	fun `the primary key is the source and the key hash, and no lowercased column is stored`() =
		runTest {
			open().use { it.insert(Entry("k", JAR, "Foo", owner = null)) }

			val columns =
				rawRows("PRAGMA table_info($TABLE)") { it.getString(1) to it.getInt(5) }
			assertThat(columns.filter { it.second > 0 }.sortedBy { it.second }.map { it.first })
				.containsExactly("_sid", "_khash")
				.inOrder()
			assertThat(columns.map { it.first }).doesNotContain("f_${NAME}_lower")
		}

	@Test
	fun `a name match uses the NOCASE index and folds ASCII case only, in any locale`() =
		runTest {
			val ascii = Entry("k1", JAR, "FooBar", owner = null)
			val accented = Entry("k2", JAR, "Éclair", owner = null)
			open().use {
				it.insert(ascii)
				it.insert(accented)

				val exact = indexQuery { eq(NAME, "foobar") }
				assertThat(it.explainQuery(exact)).contains("$NAME_INDEX (f_name=?)")
				assertThat(it.query(exact).toList()).isEmpty()
				val prefix = indexQuery { prefix(NAME, "FOOB") }
				assertThat(it.explainQuery(prefix)).contains("$NAME_INDEX (f_name>? AND f_name<?)")
				assertThat(it.query(prefix).toList()).containsExactly(ascii)

				// NOCASE folds ASCII only, unlike ICU's locale-dependent lower(), so a prebuilt index agrees.
				assertThat(it.query(indexQuery { prefix(NAME, "éc") }).toList()).isEmpty()
				assertThat(it.query(indexQuery { prefix(NAME, "ÉC") }).toList()).containsExactly(accented)
				assertThat(it.query(indexQuery { eq(NAME, "Éclair") }).toList()).containsExactly(accented)
				assertThat(it.query(indexQuery { anyOf(NAME, listOf("éclair", "FooBar")) }).toList()).containsExactly(ascii)
			}
		}

	@Test
	fun `the name index is on the NOCASE collation, not on lower()`() =
		runTest {
			open().use { it.insert(Entry("k", JAR, "Foo", owner = null)) }

			val sql = rawRows("SELECT sql FROM sqlite_master WHERE name = '$NAME_INDEX'") { it.getString(0) }.single()
			assertThat(sql).contains("f_name COLLATE NOCASE")
			assertThat(sql).doesNotContain("lower(")
		}

	@Test
	fun `a key equal to its prefix, or whose rest starts with U+0001, reads back whole`() =
		runTest {
			val owner = "com.example.Foo"
			val same = Entry(owner, JAR, "Foo", owner = owner)
			val marked = Entry("$owner\u0001x", JAR, "x", owner = owner)
			val leading = Entry("\u0001top", JAR, "top", owner = null)
			open().use {
				it.insert(same)
				it.insert(marked)
				it.insert(leading)

				assertThat(it.get(same.key)).isEqualTo(same)
				assertThat(it.get(marked.key)).isEqualTo(marked)
				assertThat(it.get(leading.key)).isEqualTo(leading)
			}
			assertThat(storedKeys()).containsExactly("", "\u0001$owner\u0001x", "\u0001\u0001top")
		}

	@Test
	fun `a prefix with a character between Z and a matches exactly, ignoring ASCII case`() =
		runTest {
			val names = listOf("a_b", "A_c", "a[b", "a^b", "a`b", "x@y", "x[y", "aZ", "az", "a{")
			open().use { index ->
				names.forEachIndexed { i, name -> index.insert(Entry("k$i", JAR, name, owner = null)) }

				fun matches(prefix: String) = index.query(indexQuery { prefix(NAME, prefix) }).toList().map { it.name }

				assertThat(matches("a_")).containsExactly("a_b", "A_c")
				assertThat(matches("A[")).containsExactly("a[b")
				assertThat(matches("a^")).containsExactly("a^b")
				assertThat(matches("a`")).containsExactly("a`b")
				assertThat(matches("x@")).containsExactly("x@y")
				assertThat(matches("AZ")).containsExactly("aZ", "az")
			}
		}

	@Test
	fun `distinctValues rejects a key, which only a decoded row can check`() {
		open().use { index ->
			assertThrows(IllegalArgumentException::class.java) {
				index.distinctValues(NAME, indexQuery { key = "com.example.Foo.bar" })
			}
		}
	}

	@Test
	fun `asciiLowercase folds only A to Z`() {
		assertThat(SQLiteIndex.asciiLowercase("AbZÉİ")).isEqualTo("abzÉİ")
		assertThat(SQLiteIndex.asciiLowercase("abc")).isEqualTo("abc")
	}

	private fun storedKeys(): List<String> = rawRows("SELECT _key FROM $TABLE") { it.getString(0) }

	private fun <R> rawRows(
		sql: String,
		read: (android.database.Cursor) -> R,
	): List<R> =
		SQLiteDatabase.openDatabase(context.getDatabasePath(DB_NAME).path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
			db.rawQuery(sql, null).use { c -> buildList { while (c.moveToNext()) add(read(c)) } }
		}

	private companion object {
		const val DB_NAME = "key_hash_test.db"
		const val TABLE = "test_key_hash"
		const val NAME_INDEX = "idx_test_key_hash_f_name_lower"
		const val NAME = "name"
		const val OWNER = "owner"
		const val JAR = "/libs/a.jar"
		const val JAR2 = "/libs/b.jar"

		// FNV-1a 64 then MurmurHash3's fmix64, computed independently in Python.
		const val EMPTY_HASH = -1166397803181037274L
		const val STRING_HASH = 7146754697112755313L
	}
}
