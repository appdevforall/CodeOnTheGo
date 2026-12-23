package org.appdevforall.codeonthego.utils

import org.adfa.constants.PLUGIN_ARCHIVE_EXTENSION
import org.appdevforall.codeonthego.R
import org.appdevforall.codeonthego.models.ApkMetadata
import org.appdevforall.codeonthego.preferences.internal.SecurityPreferences
import org.appdevforall.cotg.quickbuild.data.ProxyAppInfo
import org.slf4j.LoggerFactory
import java.io.File
import java.io.IOException

/**
 * Finds what a build produced - an APK, an App Bundle or a plugin - and copies it out of app storage
 * under a readable name (ADFA-4930).
 */
internal object BuildExport {
	private val log = LoggerFactory.getLogger(BuildExport::class.java)

	/**
	 * What to tell the user before a copy to the Download folder, or null when nothing needs saying.
	 * While Instant Hide is on (ADFA-40) the copy stays there under its own name, out of the disguise's
	 * reach, so the user chooses. A check that fails counts as on.
	 */
	fun copyOutWarning(hideOn: () -> Boolean = { SecurityPreferences.instantHideEnabled }): Int? =
		if (runCatching(hideOn).getOrDefault(true)) R.string.instant_hide_copy_out else null

	/** A kind of build output, with what a share or a copy of it needs. */
	enum class Kind(
		val extension: String,
		val mimeType: String,
	) {
		APK("apk", "application/vnd.android.package-archive"),

		// Neither has a registered MIME type.
		BUNDLE("aab", "application/octet-stream"),
		PLUGIN(PLUGIN_ARCHIVE_EXTENSION, "application/octet-stream"),
	}

	/** A built file to export. */
	data class Output(
		val kind: Kind,
		val file: File,
	)

	/** What [resolve] found to export. */
	sealed interface Exportable {
		data class Apk(
			val file: File,
		) : Exportable

		/** No APK yet, or its listing cannot be read. */
		data object NotBuilt : Exportable

		/**
		 * The APK at the variant's output path is Quick Build's live-reload proxy app, which its
		 * build writes there; exporting it would hand over the wrong app.
		 */
		data object QuickBuildProxy : Exportable
	}

	/**
	 * @param listingFile the variant's APK listing file, from the synced model.
	 * @param quickBuildReport the variant's Quick Build `setup.json`, which names the proxy APK.
	 * @param projectDir the project's root, which the report's relative paths resolve against.
	 */
	fun resolve(
		listingFile: File,
		quickBuildReport: File,
		projectDir: File,
	): Exportable {
		val apk =
			try {
				ApkMetadata.findApkFile(listingFile)?.takeIf { it.isFile }
			} catch (e: Exception) {
				// A truncated or malformed listing (JSON or redirect) means there is no APK to trust.
				log.warn("Cannot read the APK listing {}", listingFile, e)
				null
			} ?: return Exportable.NotBuilt
		return if (isQuickBuildProxy(apk, quickBuildReport, projectDir)) Exportable.QuickBuildProxy else Exportable.Apk(apk)
	}

	/**
	 * What a variant built that can be exported, in the order offered: APK, App Bundle, plugin.
	 *
	 * @param apk what [resolve] found for the variant.
	 * @param bundle from [findBundle].
	 * @param plugin a plugin project's `.cgp` for the variant.
	 */
	fun outputs(
		apk: Exportable,
		bundle: File?,
		plugin: File?,
	): List<Output> =
		listOfNotNull(
			(apk as? Exportable.Apk)?.let { Output(Kind.APK, it.file) },
			bundle?.let { Output(Kind.BUNDLE, it) },
			plugin?.let { Output(Kind.PLUGIN, it) },
		)

	/**
	 * The newest App Bundle `bundle<Variant>` wrote for [variantName]. The synced model has no bundle
	 * listing, so this is AGP's fixed location under the module's build directory.
	 *
	 * @param buildDir the module's build directory, from the synced model.
	 */
	fun findBundle(
		buildDir: File,
		variantName: String,
	): File? =
		File(buildDir, "outputs/bundle/$variantName")
			.listFiles { file -> file.isFile && file.extension == Kind.BUNDLE.extension }
			?.maxByOrNull { it.lastModified() }

	/**
	 * Quick Build's report is written after the proxy APK it names, so the APK is the proxy when
	 * the report names it and is not older than it. A standard build rewrites the APK and leaves
	 * the report alone, so after one the APK is newer.
	 */
	private fun isQuickBuildProxy(
		apk: File,
		report: File,
		projectDir: File,
	): Boolean {
		if (!report.isFile) return false
		val reported =
			try {
				ProxyAppInfo.parse(report.readText(), projectDir)?.apk
			} catch (e: IOException) {
				null
			} ?: return false
		return reported.absoluteFile.normalize() == apk.absoluteFile.normalize() && report.lastModified() >= apk.lastModified()
	}

	/**
	 * Copies [file] into [dir] as `<name>.<extension>`, or `<name> (2).<extension>` and so on when
	 * that is taken, so an earlier export is never overwritten. The copy goes to a temporary name
	 * first, so one that fails part-way never leaves a broken file under the export's name.
	 *
	 * Nothing is copied while Instant Wipe is on (ADFA-6510): [dir] is outside the app, where a wipe
	 * cannot reach the copy.
	 *
	 * @param name the file name without its extension; characters a file name cannot hold are
	 *   replaced.
	 * @param wipeArmed whether Instant Wipe is on; a check that fails counts as on.
	 * @return the copy.
	 * @throws InstantWipeOn while Instant Wipe is on.
	 * @throws IOException when [dir] cannot be created or the copy fails.
	 */
	fun copyTo(
		file: File,
		dir: File,
		name: String,
		extension: String,
		wipeArmed: () -> Boolean = { SecurityPreferences.instantWipeEnabled },
		copy: (File, File) -> Unit = { from, to -> from.copyTo(to) },
	): File {
		if (runCatching(wipeArmed).getOrDefault(true)) throw InstantWipeOn()
		if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Cannot create $dir")
		val target = freeTarget(dir, safeFileName(name, "app"), extension)
		val partial = File(dir, ".${target.name}.partial")
		try {
			partial.delete()
			copy(file, partial)
			if (!partial.renameTo(target)) throw IOException("Cannot rename $partial to $target")
		} finally {
			partial.delete()
		}
		return target
	}

	private fun freeTarget(
		dir: File,
		name: String,
		extension: String,
	): File =
		generateSequence(1) { it + 1 }
			.map { n -> File(dir, if (n == 1) "$name.$extension" else "$name ($n).$extension") }
			.first { !it.exists() }
}

/** A copy out of the app refused because Instant Wipe is on. */
class InstantWipeOn : IOException("Instant Wipe is on")
