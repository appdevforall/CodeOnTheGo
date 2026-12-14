package org.appdevforall.codeonthego.repositories

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.adfa.constants.TEMPLATE_CORE_ARCHIVE
import org.appdevforall.codeonthego.templates.ITemplateProvider
import org.appdevforall.codeonthego.templates.manager.models.CgtFileItem
import org.appdevforall.codeonthego.templates.manager.models.TemplateProvenance
import org.appdevforall.codeonthego.templates.manager.parsing.CgtTemplateReader
import org.json.JSONException
import org.slf4j.LoggerFactory
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardOpenOption

/**
 * Implementation of [TemplateRepository].
 *
 * Reimplements the install/uninstall/delete semantics of the reference
 * `TemplateManagerPlugin` fragment as direct file operations, since the host app already has
 * unrestricted access to [templatesDir]/[downloadDir] and doesn't need `IdeTemplateService`'s
 * plugin-facing permission gate.
 */
class TemplateRepositoryImpl(
	private val templatesDir: File,
	private val downloadDir: File,
) : TemplateRepository {
	private companion object {
		private val logger = LoggerFactory.getLogger(TemplateRepositoryImpl::class.java)
		private const val CGT_EXTENSION = "cgt"
		private const val PLUGIN_CGT_PREFIX = "plugin_"
	}

	override suspend fun listTemplateFiles(): Result<List<CgtFileItem>> =
		withContext(Dispatchers.IO) {
			try {
				Result.success(scanTemplates())
			} catch (e: CancellationException) {
				throw e
			} catch (e: IOException) {
				logger.error("Failed to scan template files", e)
				Result.failure(e)
			} catch (e: SecurityException) {
				logger.error("Failed to scan template files", e)
				Result.failure(e)
			}
		}

	/**
	 * One card per archive, not per file on disk. The same `.cgt` name normally exists in both
	 * directories at once, since [installTemplate] copies and leaves the Downloads original
	 * behind. The Downloads twin is a dead end while the installed copy exists ([installTemplate]
	 * refuses to overwrite), so the installed copy wins; after [uninstallTemplate] the twin is
	 * listed again, which is how the user re-installs.
	 *
	 * Names are compared case-insensitively, matching the stricter of the two install paths
	 * (`TemplateCollectionRepository.findExistingCollision`), so any row still listed as
	 * "not installed" is one the user can actually install.
	 *
	 * The bundled `core.cgt` is excluded outright (ADFA-5645), from both folders, by
	 * [addonFilesIn]: it ships with the IDE, isn't something the user installed or can uninstall,
	 * and has nothing to do with this screen's install/uninstall/delete flows. That holds even
	 * when templatesDir doesn't have it yet (bootstrap incomplete) and only a Downloads copy exists.
	 */
	private fun scanTemplates(): List<CgtFileItem> {
		val installed = cgtFilesIn(templatesDir).mapNotNull { file -> parseCgtFile(file, installed = true) }
		val installedNames = installed.mapTo(mutableSetOf()) { item -> item.name.lowercase() }
		val downloaded =
			cgtFilesIn(downloadDir)
				.filterNot { file -> file.name.lowercase() in installedNames }
				.mapNotNull { file -> parseCgtFile(file, installed = false) }
		return installed + downloaded
	}

	/** Case-insensitive, like the twin dedup above and `findExistingCollision`'s reserved name. */
	private fun isCoreArchive(fileName: String): Boolean = fileName.equals(TEMPLATE_CORE_ARCHIVE, ignoreCase = true)

	private fun cgtFilesIn(dir: File): List<File> = addonFilesIn(dir, CGT_EXTENSION).sortedBy { it.name }

	/** Parses a .cgt (which may bundle multiple templates) into a card item, or null if it contains no template.json. */
	private fun parseCgtFile(
		file: File,
		installed: Boolean,
	): CgtFileItem? {
		val contents =
			try {
				file.inputStream().use(CgtTemplateReader::readTemplates)
			} catch (e: CancellationException) {
				throw e
			} catch (e: IOException) {
				logger.warn("Failed to parse {}", file.absolutePath, e)
				return null
			} catch (e: JSONException) {
				logger.warn("Failed to parse {}", file.absolutePath, e)
				return null
			} catch (e: IllegalArgumentException) {
				// ZipInputStream.nextEntry throws this for a malformed (non-UTF-8) entry name -
				// downloadDir is the public Downloads folder, so a corrupt/hostile .cgt is
				// untrusted input, not a programming error. Skip it like any other bad archive.
				logger.warn("Failed to parse {}", file.absolutePath, e)
				return null
			}
		if (contents.templates.isEmpty()) return null
		return CgtFileItem(
			file = file,
			name = file.name,
			templates = contents.templates,
			installed = installed,
			provenance = provenanceOf(file.name),
			manifestDisplayName = contents.displayName,
		)
	}

	private fun provenanceOf(fileName: String): TemplateProvenance =
		if (fileName.startsWith(PLUGIN_CGT_PREFIX)) TemplateProvenance.PLUGIN else TemplateProvenance.USER

	override suspend fun installTemplate(item: CgtFileItem): Result<Unit> =
		withContext(Dispatchers.IO) {
			try {
				check(!item.installed) { "'${item.name}' is already installed" }
				val dest = File(templatesDir, item.file.name)
				check(!dest.exists()) { "A template named '${dest.name}' already exists in $templatesDir" }
				copyIntoNewFile(item.file, dest)
				ITemplateProvider.getInstance(reload = true)
				Result.success(Unit)
			} catch (e: CancellationException) {
				throw e
			} catch (e: IOException) {
				logger.error("Failed to install template: {}", item.name, e)
				Result.failure(e)
			} catch (e: IllegalStateException) {
				logger.error("Failed to install template: {}", item.name, e)
				Result.failure(e)
			}
		}

	/**
	 * Copies [source] to [dest], which must not exist yet. A copy that fails partway (e.g. storage
	 * full) is deleted: a truncated archive never lists, so it can't be uninstalled, and it blocks
	 * every retry. Only a [dest] this call created is deleted: the source is opened first, and
	 * CREATE_NEW creates [dest] atomically, failing if another writer got there first.
	 */
	private fun copyIntoNewFile(
		source: File,
		dest: File,
	) {
		FileInputStream(source).use { input ->
			val output = Files.newOutputStream(dest.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
			try {
				output.use { input.copyTo(it) }
			} catch (e: IOException) {
				dest.delete()
				throw e
			}
		}
	}

	override suspend fun uninstallTemplate(item: CgtFileItem): Result<Unit> =
		withContext(Dispatchers.IO) {
			try {
				check(item.installed) { "'${item.name}' is not installed" }
				// Guarded here as well as hidden by scanTemplates: once deleted, core.cgt is never
				// listed again, so there would be no in-app way to put it back.
				check(!isCoreArchive(item.name)) { "Cannot uninstall the bundled template" }
				if (!item.file.delete()) {
					throw IOException("Failed to delete ${item.file.absolutePath}")
				}
				ITemplateProvider.getInstance(reload = true)
				Result.success(Unit)
			} catch (e: CancellationException) {
				throw e
			} catch (e: IOException) {
				logger.error("Failed to uninstall template: {}", item.name, e)
				Result.failure(e)
			} catch (e: IllegalStateException) {
				logger.error("Failed to uninstall template: {}", item.name, e)
				Result.failure(e)
			}
		}

	override suspend fun deleteDownloadFile(item: CgtFileItem): Result<Unit> =
		withContext(Dispatchers.IO) {
			try {
				check(!item.installed) { "Cannot delete an installed template; uninstall it first" }
				if (!item.file.delete()) {
					throw IOException("Failed to delete ${item.file.absolutePath}")
				}
				Result.success(Unit)
			} catch (e: CancellationException) {
				throw e
			} catch (e: IOException) {
				logger.error("Failed to delete download file: {}", item.name, e)
				Result.failure(e)
			} catch (e: IllegalStateException) {
				logger.error("Failed to delete download file: {}", item.name, e)
				Result.failure(e)
			}
		}
}
