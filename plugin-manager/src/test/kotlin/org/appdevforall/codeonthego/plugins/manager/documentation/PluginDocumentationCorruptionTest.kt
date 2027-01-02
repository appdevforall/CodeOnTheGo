package org.appdevforall.codeonthego.plugins.manager.documentation

import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.plugins.PluginContext
import org.appdevforall.codeonthego.plugins.extensions.DocumentationExtension
import org.appdevforall.codeonthego.plugins.extensions.PluginTooltipEntry
import org.appdevforall.codeonthego.plugins.manager.pluginCategory
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile

/**
 * The plugin manager's read of documentation.db that hits SQLite's corruption error, as one during
 * an installer's rewrite of the file in place can, fails without deleting the file (ADFA-7399).
 * Android's default error handler would delete it. Nor does a check that fails lead to a write into
 * the file: mid-copy, that could leave the new file damaged.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class PluginDocumentationCorruptionTest {
	private val context = RuntimeEnvironment.getApplication()

	@Test
	fun `a check of a damaged documentation database leaves the file in place`() {
		val file = damagedTooltipDatabase()

		val installed = runBlocking { PluginDocumentationManager(context).isPluginDocumentationInstalled("example") }

		assertThat(installed).isFalse()
		assertThat(file.exists()).isTrue()
	}

	// A failed check is not "missing": the tooltips are not reinstalled into the damaged file.
	@Test
	fun `a verify whose check fails writes nothing to the file`() {
		damagedTooltipDatabase()
		val plugin = FakeDocumentationPlugin()

		val verified = runBlocking { PluginDocumentationManager(context).verifyAndRecreateDocumentation("example", plugin) }

		assertThat(verified).isFalse()
		assertThat(plugin.installsOffered).isEqualTo(0)
	}

	// The same for the verify of every plugin, at load.
	@Test
	fun `a verify of every plugin whose check fails writes nothing to the file`() {
		damagedTooltipDatabase()
		val plugin = FakeDocumentationPlugin()

		val recreated = runBlocking { PluginDocumentationManager(context).verifyAllPluginDocumentation(mapOf("example" to plugin)) }

		assertThat(recreated).isEqualTo(0)
		assertThat(plugin.installsOffered).isEqualTo(0)
	}

	// The same for Tier 3: the install would ask for the asset path a second time.
	@Test
	fun `a Tier 3 verify whose check fails writes nothing to the file`() {
		damagedDatabase(
			"CREATE TABLE Content (id INTEGER PRIMARY KEY, path TEXT)",
			"INSERT INTO Content (path) VALUES (hex(randomblob(2000)))",
		)
		val plugin = FakeDocumentationPlugin(tier3AssetPath = "docs")

		val verified =
			runBlocking {
				PluginDocumentationManager(context).verifyAndRecreateTier3Documentation("example", plugin, "/nonexistent.apk")
			}

		assertThat(verified).isFalse()
		assertThat(plugin.tier3PathReads).isEqualTo(1)
	}

	// The shipped file has no android_metadata and keeps a rollback journal. Android's read-write
	// open would add the table and write the locale into it, and on Android 9 (this test's SDK)
	// switch the file to WAL: writes before any check, into a file an installer may be copying.
	@Test
	fun `a check of a file like the shipped one writes nothing to it`() {
		val file = shippedLikeDatabase()
		val before = file.readBytes()
		// The header's file format bytes: 1 for a rollback journal, 2 for WAL.
		assertThat(listOf(before[18], before[19])).containsExactly(1.toByte(), 1.toByte())

		val installed = runBlocking { PluginDocumentationManager(context).isPluginDocumentationInstalled("example") }

		// Found, so the check did open and read the file.
		assertThat(installed).isTrue()
		assertThat(file.readBytes()).isEqualTo(before)
		assertThat(
			file.parentFile
				?.list()
				.orEmpty()
				.filter { it.startsWith("documentation.db-") },
		).isEmpty()
	}

	// The control for the test above: Android's own read-write open of the same file adds
	// android_metadata and switches the file to WAL, so that test's environment would show both.
	@Test
	fun `Android's own read-write open of a file like the shipped one writes to it`() {
		val file = shippedLikeDatabase()

		val metadataTables =
			SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
				DatabaseUtils.longForQuery(db, "SELECT count(*) FROM sqlite_master WHERE name = 'android_metadata'", null)
			}

		assertThat(metadataTables).isEqualTo(1L)
		val after = file.readBytes()
		assertThat(listOf(after[18], after[19])).containsExactly(2.toByte(), 2.toByte())
	}

	/** documentation.db as the shipped copy is, with the plugin's tooltip category. */
	private fun shippedLikeDatabase(): File {
		val file = documentationDatabase()
		openLikeTheShippedFile(file).use { db ->
			db.execSQL("CREATE TABLE TooltipCategories (id INTEGER PRIMARY KEY, category TEXT)")
			db.execSQL("INSERT INTO TooltipCategories (category) VALUES ('${pluginCategory("example")}')")
		}
		return file
	}

	// The check scans TooltipCategories, one row a page.
	private fun damagedTooltipDatabase(): File =
		damagedDatabase(
			"CREATE TABLE TooltipCategories (id INTEGER PRIMARY KEY, category TEXT)",
			"INSERT INTO TooltipCategories (category) VALUES (hex(randomblob(2000)))",
		)

	/** documentation.db with one table of 50 rows, [insert] each, and every page after the second zeroed. */
	private fun damagedDatabase(
		create: String,
		insert: String,
	): File {
		val file = documentationDatabase()
		openLikeTheShippedFile(file).use { db ->
			db.execSQL(create)
			repeat(50) { db.execSQL(insert) }
		}
		RandomAccessFile(file, "rw").use { raf ->
			raf.seek(16)
			val pageSize = raf.readUnsignedShort().let { if (it == 1) 65_536 else it }
			val from = 2L * pageSize
			raf.seek(from)
			raf.write(ByteArray((raf.length() - from).toInt()))
		}
		return file
	}

	private fun documentationDatabase(): File = context.getDatabasePath("documentation.db").apply { parentFile?.mkdirs() }

	/**
	 * Opens [file], creating it, so that it stays like the shipped copy: a rollback journal and no
	 * android_metadata. At this SDK, Android's own open would switch it to WAL.
	 */
	private fun openLikeTheShippedFile(file: File): SQLiteDatabase =
		SQLiteDatabase.openDatabase(
			file,
			SQLiteDatabase.OpenParams
				.Builder()
				.setOpenFlags(SQLiteDatabase.CREATE_IF_NECESSARY or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
				.setJournalMode("DELETE")
				.build(),
		)

	private class FakeDocumentationPlugin(
		private val tier3AssetPath: String? = null,
	) : DocumentationExtension {
		var installsOffered = 0
		var tier3PathReads = 0

		override fun initialize(context: PluginContext) = true

		override fun activate() = true

		override fun deactivate() = true

		override fun dispose() {}

		override fun getTooltipCategory() = "example"

		override fun getTooltipEntries() = listOf(PluginTooltipEntry(tag = "example.help", summary = "Help"))

		override fun onDocumentationInstall(): Boolean {
			installsOffered++
			return true
		}

		override fun getTier3DocsAssetPath(): String? {
			tier3PathReads++
			return tier3AssetPath
		}
	}
}
