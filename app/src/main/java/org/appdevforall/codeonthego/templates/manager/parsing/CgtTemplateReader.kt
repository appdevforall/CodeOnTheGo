package org.appdevforall.codeonthego.templates.manager.parsing

import org.appdevforall.codeonthego.templates.manager.models.TemplateMetadata
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * Pure parser for Code On The Go template (`.cgt`) archives. A `.cgt` is a zip that may
 * bundle one or more templates, each described by a `<path>/template/template.json` entry.
 *
 * Kept free of Android/IDE dependencies so it can be unit-tested directly.
 */
object CgtTemplateReader {
	private const val TEMPLATE_JSON_SUFFIX = "/template/template.json"

	/** Optional archive-root manifest; only its `displayName` field is read here (ADFA-6570). */
	private const val ARCHIVE_JSON = "templates.json"

	// template.json is a small manifest; a legitimate one is a few KB at most. Bounding the
	// read protects against a corrupt or hostile archive claiming a huge (or streamed,
	// size-unknown) entry under that name and exhausting memory via an unbounded readBytes().
	private const val MAX_TEMPLATE_JSON_BYTES = 1 shl 20 // 1 MiB
	private const val COPY_BUFFER_SIZE = 8 * 1024

	/**
	 * [displayName] is the archive's own name from its root `templates.json`, when the archive
	 * ships one and it declares a non-blank `displayName` - null otherwise, in which case the
	 * card falls back to its first template's name (see [org.appdevforall.codeonthego.templates.manager.models.effectiveDisplayName]).
	 */
	data class CgtArchiveContents(
		val displayName: String?,
		val templates: List<TemplateMetadata>,
	)

	/**
	 * Reads a `.cgt` zip [input]: every `<path>/template/template.json` entry as a
	 * [TemplateMetadata] (empty if the archive contains none), plus the root `templates.json`'s
	 * `displayName` when present. The stream is consumed and closed.
	 */
	fun readTemplates(input: InputStream): CgtArchiveContents {
		val templates = mutableListOf<TemplateMetadata>()
		var displayName: String? = null
		ZipInputStream(input).use { zip ->
			while (true) {
				val entry = zip.nextEntry ?: break
				if (!entry.isDirectory && entry.name == ARCHIVE_JSON) {
					val json = JSONObject(readBounded(zip).toString(Charsets.UTF_8))
					displayName = json.optString("displayName").takeIf { it.isNotBlank() }
				} else if (!entry.isDirectory && entry.name.endsWith(TEMPLATE_JSON_SUFFIX)) {
					val json = JSONObject(readBounded(zip).toString(Charsets.UTF_8))
					templates.add(
						TemplateMetadata(
							name = json.optString("name"),
							description = json.optString("description"),
							version = json.optString("version"),
							optionalTags = parseOptionalTags(json),
						),
					)
				}
				zip.closeEntry()
			}
		}
		return CgtArchiveContents(displayName, templates)
	}

	/** Reads the current zip entry, throwing [IOException] instead of exceeding [MAX_TEMPLATE_JSON_BYTES]. */
	private fun readBounded(zip: ZipInputStream): ByteArray {
		val out = ByteArrayOutputStream()
		val buffer = ByteArray(COPY_BUFFER_SIZE)
		var total = 0
		while (true) {
			val read = zip.read(buffer)
			if (read == -1) break
			total += read
			if (total > MAX_TEMPLATE_JSON_BYTES) {
				throw IOException("template.json entry exceeds $MAX_TEMPLATE_JSON_BYTES bytes")
			}
			out.write(buffer, 0, read)
		}
		return out.toByteArray()
	}

	/**
	 * Collects the tags declared under `parameters.optional`, each rendered as
	 * "<tag> (<identifier>)" when the entry carries an identifier, else just "<tag>".
	 */
	fun parseOptionalTags(json: JSONObject): List<String> {
		val optional =
			json.optJSONObject("parameters")?.optJSONObject("optional")
				?: return emptyList()
		val tags = mutableListOf<String>()
		val keys = optional.keys()
		while (keys.hasNext()) {
			val key = keys.next()
			val identifier = optional.optJSONObject(key)?.optString("identifier").orEmpty()
			tags.add(if (identifier.isNotBlank()) "$key ($identifier)" else key)
		}
		return tags
	}
}
