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

/** A key's stored total, and how long the run that set it took to prepare libraries, if known. */
data class ExpectedRun(
	val total: Int,
	val durationMs: Int?,
)

/**
 * Each run's full count, by key (ADFA-7442), e.g. `{"build :app:assembleDebug":871,"ms build :app:assembleDebug":176000,"sync":406}`,
 * with how long that run took under `"ms <key>"`. Not thread-safe; use off the main thread.
 *
 * A total only rises at once. A run that finishes lower may be the rest of a cancelled one, so it is kept
 * under `"lower <key>"` until a second lower run in a row confirms the project shrank; see [nextCounts].
 */
class TransformCountStore(
	private val file: File,
) {
	fun expected(key: String): ExpectedRun? {
		val counts = read()
		val total = counts[key] ?: return null
		return ExpectedRun(total, counts[durationKey(key)])
	}

	/** Returns whether the total under [key] changed. */
	fun record(
		key: String,
		count: Int,
		durationMs: Int,
	): Boolean {
		val counts = read()
		val next = nextCounts(counts, key, count, durationMs)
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

		private fun durationKey(key: String) = "ms $key"

		/**
		 * The counts after a successful run of [key] transformed [count] libraries.
		 *
		 * - Under [MIN_STORED_COUNT], or under half the stored total: the libraries were mostly cached; nothing changes.
		 * - At least the stored total: it becomes the total, and any lower run waiting for a second is forgotten.
		 * - Between half and the stored total: it may be the rest of a cancelled run (871 cancelled at 60% leaves
		 *   about 500), so the first such run is only kept aside. A second one in a row means the project really
		 *   shrank, say after dependencies were removed, and the larger of the two becomes the total.
		 *
		 * Whenever a run sets the total, its [durationMs] is kept too, so the next run's time left comes from it.
		 */
		internal fun nextCounts(
			counts: Map<String, Int>,
			key: String,
			count: Int,
			durationMs: Int,
		): Map<String, Int> {
			val stored = counts[key]
			val lower = counts[lowerKey(key)]
			val total =
				when {
					count < MIN_STORED_COUNT -> return counts
					stored == null || count >= stored -> count
					2L * count < stored -> return counts
					lower == null -> return counts + (lowerKey(key) to count)
					else -> maxOf(count, lower)
				}
			return counts - lowerKey(key) + (key to total) + (durationKey(key) to durationMs)
		}
	}
}
