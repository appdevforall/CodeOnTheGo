package org.appdevforall.codeonthego.handlers.transform

import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import org.slf4j.LoggerFactory
import java.io.File
import java.io.IOException

/** Which stored count a run uses: a sync and a build transform different libraries. */
enum class TransformRunKind(
	val key: String,
) {
	SYNC("sync"),
	BUILD("build"),
}

/**
 * Each run's full count, by key (ADFA-7442), e.g. `{"build :app:assembleDebug":871,"sync":406}`. Not thread-safe; use off the main thread.
 *
 * A total only rises at once. A run that finishes lower may be the rest of a cancelled one, so it is kept
 * under `"lower <key>"` until a second lower run in a row confirms the project shrank; see [nextCounts].
 */
class TransformCountStore(
	private val file: File,
) {
	fun expectedTotal(key: String): Int? = read()[key]

	fun record(
		key: String,
		count: Int,
	): Boolean {
		val counts = read()
		val next = nextCounts(counts, key, count)
		if (next == counts) return false
		val json = JsonObject()
		for ((name, value) in next.toSortedMap()) json.addProperty(name, value)
		return try {
			file.parentFile?.mkdirs()
			// Through a rename, so the app dying mid-write can't leave a half-written file that loses every total.
			// There is no fsync, so a power loss can still empty the file; read() then returns no totals.
			val temp = File(file.path + ".tmp")
			temp.writeText(json.toString())
			if (!temp.renameTo(file)) throw IOException("Could not rename $temp to $file")
			next[key] != counts[key]
		} catch (err: IOException) {
			log.warn("Could not write {}", file, err)
			false
		}
	}

	private fun read(): Map<String, Int> {
		val root =
			try {
				if (!file.isFile) return emptyMap()
				JsonParser.parseString(file.readText())
			} catch (err: IOException) {
				log.warn("Could not read {}", file, err)
				return emptyMap()
			} catch (err: JsonParseException) {
				log.warn("Ignoring unreadable {}", file, err)
				return emptyMap()
			}
		if (!root.isJsonObject) return emptyMap()
		val json = root.asJsonObject
		return json
			.entrySet()
			.mapNotNull { (key, value) ->
				if (value is JsonPrimitive && value.isNumber && value.asInt > 0) key to value.asInt else null
			}.toMap()
	}

	companion object {
		/** A run under this many transforms did not transform the libraries again. */
		const val MIN_STORED_COUNT = 20
		const val FILE_NAME = "transform-counts.json"
		private val log = LoggerFactory.getLogger(TransformCountStore::class.java)

		/** A sync has one total; a build's depends on its tasks, since debug and release transform different libraries. */
		fun keyFor(
			kind: TransformRunKind,
			tasks: List<String>,
		): String =
			when (kind) {
				TransformRunKind.SYNC -> kind.key
				TransformRunKind.BUILD -> kind.key + " " + tasks.distinct().sorted().joinToString(" ")
			}

		private fun lowerKey(key: String) = "lower $key"

		/**
		 * The counts after a successful run of [key] transformed [count] libraries.
		 *
		 * - Under [MIN_STORED_COUNT], or under half the stored total: the libraries were mostly cached; nothing changes.
		 * - At least the stored total: it becomes the total, and any lower run waiting for a second is forgotten.
		 * - Between half and the stored total: it may be the rest of a cancelled run (871 cancelled at 60% leaves
		 *   about 500), so the first such run is only kept aside. A second one in a row means the project really
		 *   shrank, say after dependencies were removed, and the larger of the two becomes the total.
		 */
		internal fun nextCounts(
			counts: Map<String, Int>,
			key: String,
			count: Int,
		): Map<String, Int> {
			val stored = counts[key]
			val lower = counts[lowerKey(key)]
			return when {
				count < MIN_STORED_COUNT -> counts
				stored == null || count >= stored -> counts - lowerKey(key) + (key to count)
				2L * count < stored -> counts
				lower == null -> counts + (lowerKey(key) to count)
				else -> counts - lowerKey(key) + (key to maxOf(count, lower))
			}
		}
	}
}
