package org.appdevforall.codeonthego.indexing.jvm

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.appdevforall.codeonthego.indexing.SQLiteIndex
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.time.Duration.Companion.minutes

/** The size check: the same symbols in the current format and in a format 5 replica, by pages in use (ADFA-7436, ADFA-7439). */
@RunWith(RobolectricTestRunner::class)
class SymbolIndexSizeTest {
	private val context = ApplicationProvider.getApplicationContext<Context>()

	@After
	fun tearDown() {
		context.deleteDatabase(CURRENT_DB)
		context.deleteDatabase(FORMAT_5_DB)
	}

	@Test
	fun `the current format stores the fixed JARs in at most 70 percent of format 5's space`() =
		runTest(timeout = 10.minutes) {
			val jars = listOf(testClasspathJar(Unit::class.java), testClasspathJar(org.junit.Test::class.java))
			val sources = jars.mapIndexed { i, jar -> sourceIdOf(i) to CombinedJarScanner.scan(jar.toPath(), sourceIdOf(i)).toList() }

			SQLiteIndex(JvmSymbolDescriptor, context, CURRENT_DB, JvmSymbolIndex.FORMAT_VERSION).use { index ->
				for ((sourceId, symbols) in sources) index.insertSource(sourceId, "fp", symbols.asFlow())
			}
			writeFormat5(sources)

			val current = usedBytes(CURRENT_DB)
			val format5 = usedBytes(FORMAT_5_DB)
			println("ADFA-7439 size: ${rows(CURRENT_DB)} rows, format 5 $format5, current format $current bytes")
			assertThat(rows(CURRENT_DB)).isEqualTo(rows(FORMAT_5_DB))
			assertThat(current * 100).isAtMost(format5 * 70)
		}

	private fun writeFormat5(sources: List<Pair<String, List<JvmSymbol>>>) {
		val file = context.getDatabasePath(FORMAT_5_DB)
		file.parentFile?.mkdirs()
		SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
			FORMAT_5_DDL.forEach(db::execSQL)
			val packages = HashSet<Pair<String, String>>()
			db.beginTransaction()
			try {
				for ((sourceId, symbols) in sources) {
					db.insert(
						"jvm_symbols_sources",
						null,
						ContentValues().apply {
							put("_source_id", sourceId)
							put("_fingerprint", "fp")
						},
					)
					for (s in symbols) {
						val row = ContentValues()
						row.put("_key", s.key)
						row.put("_source_id", sourceId)
						for ((field, value) in JvmSymbolDescriptor.fieldValues(s)) {
							// Format 5 had no completion flag (ADFA-7439).
							if (field != JvmSymbolDescriptor.KEY_COMPLETION) row.put("f_$field", value)
						}
						row.put("f_name_lower", s.shortName.lowercase())
						row.put("_payload", JvmSymbolDescriptor.serialize(s) + ByteArray(format5Extra(s)))
						db.insertWithOnConflict("jvm_symbols", null, row, SQLiteDatabase.CONFLICT_REPLACE)
						var pkg = JvmSymbolDescriptor.packageOf(s)?.takeIf { it.isNotEmpty() }
						while (pkg != null && packages.add(sourceId to pkg)) {
							val parent = pkg.substringBeforeLast('.', "")
							val cv =
								ContentValues().apply {
									put("_source_id", sourceId)
									put("name", pkg)
									put("parent", parent)
								}
							db.insertWithOnConflict("jvm_symbols_packages", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
							pkg = parent.takeIf { it.isNotEmpty() }
						}
					}
				}
				db.setTransactionSuccessful()
			} finally {
				db.endTransaction()
			}
		}
	}

	/** Bytes format 5's payload also held: four proto3 string fields, empty ones omitted. */
	private fun format5Extra(s: JvmSymbol): Int = listOf(s.key, s.shortName, s.packageName, s.sourceId).sumOf { stringField(it) }

	private fun stringField(value: String): Int {
		val n = value.toByteArray().size // tag, a 1- or 2-byte length (n < 16 KiB), the bytes
		return if (n == 0) 0 else 1 + (if (n < 128) 1 else 2) + n
	}

	private fun <R> open(
		name: String,
		block: (SQLiteDatabase) -> R,
	): R = SQLiteDatabase.openDatabase(context.getDatabasePath(name).path, null, SQLiteDatabase.OPEN_READWRITE).use(block)

	private fun usedBytes(name: String): Long =
		open(name) { db ->
			fun pragma(p: String) =
				db.rawQuery("PRAGMA $p", null).use { c ->
					check(c.moveToFirst())
					c.getLong(0)
				}
			(pragma("page_count") - pragma("freelist_count")) * pragma("page_size")
		}

	private fun rows(name: String): Long =
		open(name) { db ->
			db.rawQuery("SELECT COUNT(*) FROM jvm_symbols", null).use { c ->
				check(c.moveToFirst())
				c.getLong(0)
			}
		}

	private companion object {
		const val CURRENT_DB = "size_current.db"
		const val FORMAT_5_DB = "size_format5.db"

		/** 111 characters, the J7 library index's average JAR path. */
		fun sourceIdOf(i: Int) = "/" + "d".repeat(101) + "/lib$i.jar"
	}
}
