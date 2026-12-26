package org.appdevforall.codeonthego.plugins.manager.services.sqltemplate

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import org.appdevforall.codeonthego.plugins.services.RoomSchema
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.channels.ClosedByInterruptException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes

/** Finds the SQL templates and Room's exported schemas in a project (ADFA-7302). Plain JVM, unit-tested without Android. */
internal object ProjectSqlFiles {
	const val TEMPLATE_SUFFIX = ".sql.peb"

	/** Folders below this depth are not searched: schemas sit about four levels down, templates wherever the user puts them. */
	const val MAX_DEPTH = 12

	/**
	 * At most this many entries are returned, so a project full of JSON cannot make a call slow: the first ones in the
	 * documented order (templates by path; schemas by folder name, then the version in the file name), the rest left out.
	 */
	const val MAX_MATCHES = 2000

	/**
	 * At most this many candidate schema files are read, in that order: files that are not Room's do not count toward
	 * [MAX_MATCHES], so this bounds the reading instead. Reaching it is reported to the caller.
	 */
	const val MAX_SCHEMA_FILES_READ = 2 * MAX_MATCHES

	/** Room's schemas nest about six levels; a file nested deeper than this is not read as one. */
	const val MAX_JSON_DEPTH = 64

	/** The walk stops collecting candidates here, so the cut above is made on a sorted list, but a pathological project cannot fill memory. */
	const val MAX_CANDIDATES = 50_000

	/** A template or schema file larger than this is not read. */
	const val MAX_FILE_BYTES = 8L * 1024 * 1024

	/**
	 * The schemas one listing keeps, by the characters of their files, at most: four files at [MAX_FILE_BYTES], so many
	 * large exports cannot fill the heap with parsed data. Reaching it is reported to the caller.
	 */
	const val MAX_SCHEMA_CHARS = 4 * MAX_FILE_BYTES

	/** Build output holds copies of the schemas (and of nothing a user edits); hidden folders hold Git, Gradle and IDE state. */
	private val SKIPPED = setOf("build", "node_modules")

	private val INT_TEXT = Regex("-?\\d{1,10}")

	/** Room writes formatVersion as a small whole number: digits only, no sign, fraction or exponent (and an Int). */
	private val FORMAT_VERSION_TEXT = Regex("\\d{1,10}")

	private val VERSION_FILE = Regex("(\\d{1,9})\\.json")

	/** A qualified Java class name, as Room names the folder: Java identifier rules, so Unicode letters too. */
	private fun isClassName(name: String) =
		name.split('.').all { part ->
			part.isNotEmpty() &&
				Character.isJavaIdentifierStart(part.codePointAt(0)) &&
				part.codePoints().skip(1).allMatch { Character.isJavaIdentifierPart(it) }
		}

	/** The project's `*.sql.peb` files, relative to [root], sorted. */
	fun templates(
		root: File,
		onSkipped: (String) -> Unit = {},
	): List<String> = walk(root, onSkipped) { it.name.endsWith(TEMPLATE_SUFFIX) }.map { relative(root, it) }.sorted().take(MAX_MATCHES)

	/**
	 * Every schema Room exported under [root], ordered by file name (the folder, which is the class, then the version in
	 * the file name, then the path; not the version inside the file), at most [MAX_MATCHES] (the first in that order).
	 * A file that is not Room's, is unreadable or cannot be parsed (JSON nested too deeply, say) is skipped and does not
	 * count toward [MAX_MATCHES]; one that is unreadable or too large is reported to [onSkipped], as is a link that leads
	 * out of the project (see [walk]) and stopping at [MAX_SCHEMA_FILES_READ] files or at [maxSchemaChars] characters of
	 * schemas kept (the schemas before that point are returned).
	 *
	 * @throws InterruptedException when the thread is interrupted, checked before each file is read
	 */
	fun roomSchemas(
		root: File,
		maxSchemaChars: Long = MAX_SCHEMA_CHARS,
		onSkipped: (String) -> Unit = {},
	): List<RoomSchema> {
		val candidates =
			walk(root, onSkipped) { VERSION_FILE.matches(it.name) && isClassName(it.parentFile?.name ?: "") }
				.sortedWith(compareBy<File>({ it.parentFile!!.name }, { versionOf(it) }, { relative(root, it) }))
		val found = ArrayList<RoomSchema>()
		var kept = 0L
		for ((read, file) in candidates.withIndex()) {
			if (found.size >= MAX_MATCHES) break
			if (read >= MAX_SCHEMA_FILES_READ) {
				onSkipped("stopped after reading $MAX_SCHEMA_FILES_READ schema files: ${candidates.size - read} more were not read")
				break
			}
			// Outside the per-file recovery below, so an interrupt is never taken for one file's error.
			if (Thread.interrupted()) throw InterruptedException()
			val path = relative(root, file)
			try {
				// walk has checked that a link resolves inside the project, so the file is read by its resolved path.
				val text = readBounded(file.canonicalFile)
				val schema = parseRoomSchema(text, file.parentFile!!.name, path)
				if (schema != null) {
					if (found.isNotEmpty() && kept + text.length > maxSchemaChars) {
						val rest = candidates.size - read - 1
						val files = if (rest == 1) "file was" else "files were"
						onSkipped("stopped at $kept characters of schemas kept: $path was not kept, and $rest more $files not read")
						break
					}
					kept += text.length
					found += schema
				}
			} catch (e: ClosedByInterruptException) {
				// The read was interrupted: the interrupt, not this file's error. Cleared, as InterruptedException means.
				Thread.interrupted()
				throw InterruptedException().apply { initCause(e) }
			} catch (e: Exception) {
				onSkipped("$path was skipped: ${e.message ?: e.javaClass.simpleName}")
			} catch (e: StackOverflowError) {
				// Backstop for the depth limit below, as toValue recurses once per level of nesting.
				onSkipped("$path was skipped: JSON nested too deeply")
			}
		}
		return found
	}

	private fun versionOf(file: File) = VERSION_FILE.matchEntire(file.name)!!.groupValues[1].toInt()

	/** [file] is over [MAX_FILE_BYTES]. */
	class TooLarge : IOException("larger than ${MAX_FILE_BYTES / (1024 * 1024)} MiB")

	/**
	 * [file]'s text (UTF-8), if it is a regular file (not a link, FIFO or device, which could block the read) of at most
	 * [MAX_FILE_BYTES]. The size is not taken from the file system: at most that many bytes plus one are read.
	 *
	 * @throws TooLarge for a longer file
	 * @throws IOException for anything else that stops the read
	 */
	@Throws(IOException::class)
	fun readBounded(file: File): String {
		val path = file.toPath()
		val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
		if (!attributes.isRegularFile) throw IOException("not a regular file")
		Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { input ->
			// Not readNBytes: it needs API 33 (minSdk is 28), and desugaring does not backport it for this package.
			val out = ByteArrayOutputStream()
			val buffer = ByteArray(64 * 1024)
			while (true) {
				// At least 1, as a longer file has already thrown: at most MAX_FILE_BYTES + 1 bytes are read.
				val room = minOf(buffer.size.toLong(), MAX_FILE_BYTES + 1 - out.size()).toInt()
				val n = input.read(buffer, 0, room)
				if (n < 0) break
				out.write(buffer, 0, n)
				if (out.size() > MAX_FILE_BYTES) throw TooLarge()
			}
			return String(out.toByteArray(), Charsets.UTF_8)
		}
	}

	/**
	 * A Room schema file, or null if it is not one (or is nested deeper than [MAX_JSON_DEPTH]): Room writes `formatVersion` and a `database` with `version` and
	 * `identityHash`. Room leaves out `indices`, `foreignKeys` and `views` when they are empty; they come back empty.
	 */
	fun parseRoomSchema(
		text: String,
		className: String,
		path: String,
	): RoomSchema? =
		try {
			parse(text, className, path)
		} catch (e: TooDeep) {
			null
		}

	private class TooDeep : RuntimeException("JSON nested more than $MAX_JSON_DEPTH levels")

	private fun parse(
		text: String,
		className: String,
		path: String,
	): RoomSchema? {
		val json = runCatching { JsonParser.parseString(text) }.getOrNull() as? JsonObject ?: return null
		val formatVersion = json.get("formatVersion") as? JsonPrimitive ?: return null
		if (!formatVersion.isNumber || !FORMAT_VERSION_TEXT.matches(formatVersion.asString)) return null
		// Room reads formatVersion as an Int: ten digits past Int.MAX_VALUE are not Room's.
		if (formatVersion.asString.toLong() > Int.MAX_VALUE) return null
		val database = json.get("database") as? JsonObject ?: return null
		// Plain digits that fit an Int, checked on the text: asInt would narrow 4294967297 to 1, and an exact BigDecimal
		// conversion of 1e2000000000 can allocate without bound on Android.
		val version =
			(database.get("version") as? JsonPrimitive)
				?.takeIf { it.isNumber }
				?.asString
				?.takeIf { INT_TEXT.matches(it) }
				?.toLongOrNull()
				?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }
				?.toInt()
				?: return null
		val hash = (database.get("identityHash") as? JsonPrimitive)?.takeIf { it.isString }?.asString ?: return null

		@Suppress("UNCHECKED_CAST")
		val entities =
			((toValue(database.get("entities")) as? List<Any?>) ?: emptyList())
				.filterIsInstance<Map<String, Any?>>()
				.map { entity ->
					val e = LinkedHashMap(entity)
					e.putIfAbsent("indices", emptyList<Any?>())
					e.putIfAbsent("foreignKeys", emptyList<Any?>())
					java.util.Collections.unmodifiableMap(e) as Map<String, Any>
				}

		@Suppress("UNCHECKED_CAST")
		val views =
			((toValue(database.get("views")) as? List<Any?>) ?: emptyList())
				.filterIsInstance<Map<String, Any>>()
		return RoomSchema(className, version, hash, path, entities, views)
	}

	/** JSON as Kotlin values: maps, lists, String, Boolean, Long for a whole number, Double otherwise; all unmodifiable. */
	private fun toValue(
		e: JsonElement?,
		depth: Int = 0,
	): Any? =
		when {
			depth > MAX_JSON_DEPTH -> {
				throw TooDeep()
			}

			e == null || e.isJsonNull -> {
				null
			}

			e is JsonObject -> {
				val map = LinkedHashMap<String, Any?>()
				for ((k, v) in e.entrySet()) map[k] = toValue(v, depth + 1)
				java.util.Collections.unmodifiableMap(map)
			}

			e is JsonArray -> {
				java.util.Collections.unmodifiableList(e.map { toValue(it, depth + 1) })
			}

			e is JsonPrimitive && e.isBoolean -> {
				e.asBoolean
			}

			e is JsonPrimitive && e.isNumber -> {
				e.asBigDecimal.let { n -> runCatching { n.longValueExact() }.getOrElse { n.toDouble() } }
			}

			else -> {
				e.asString
			}
		}

	/**
	 * Files under [root] that [accept] takes, depth first, skipping build output and hidden folders. Checks for an
	 * interrupt between folders, so a cancelled call stops.
	 *
	 * One rule for a file that is a link: it counts if it resolves to a file inside [root] (then it is read by its
	 * resolved path, as `render` reads a template), and is left out, with a note to [onSkipped], if it resolves outside
	 * [root] or cannot be resolved. Folders that are links are never entered.
	 */
	fun walk(
		root: File,
		onSkipped: (String) -> Unit = {},
		accept: (File) -> Boolean,
	): List<File> {
		val canonicalRoot = runCatching { root.canonicalFile }.getOrDefault(root.absoluteFile)
		val found = ArrayList<File>()
		val stack = ArrayDeque<Pair<File, Int>>()
		stack.addLast(root to 0)
		while (stack.isNotEmpty() && found.size < MAX_CANDIDATES) {
			if (Thread.interrupted()) throw InterruptedException()
			val (dir, depth) = stack.removeLast()
			val children = dir.listFiles() ?: continue
			for (child in children.sortedBy { it.name }) {
				if (child.name.startsWith(".")) continue
				// A link could lead out of the project or back into it: only real folders are entered.
				if (child.isDirectory) {
					if (depth < MAX_DEPTH && child.name !in SKIPPED && !isLink(child)) stack.addLast(child to depth + 1)
				} else if (child.isFile && accept(child)) {
					if (isLink(child)) {
						val target = runCatching { child.canonicalFile }.getOrNull()
						if (target == null || !target.path.startsWith(canonicalRoot.path + File.separator)) {
							onSkipped("${relative(root, child)} was skipped: it is a link to a file outside the project")
							continue
						}
					}
					found += child
					if (found.size >= MAX_CANDIDATES) break
				}
			}
		}
		return found
	}

	private fun isLink(file: File) =
		runCatching {
			Files.isSymbolicLink(file.toPath())
		}.getOrDefault(true)

	fun relative(
		root: File,
		file: File,
	): String = file.relativeTo(root).invariantSeparatorsPath
}
