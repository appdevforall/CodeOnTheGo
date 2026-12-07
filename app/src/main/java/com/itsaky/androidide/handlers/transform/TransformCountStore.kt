package com.itsaky.androidide.handlers.transform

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

/** Each run's last full count, by key (ADFA-7442), e.g. `{"build :app:assembleDebug":871,"sync":406}`. Not thread-safe; use off the main thread. */
class TransformCountStore(
	private val file: File,
) {
	fun expectedTotal(key: String): Int? = read()[key]

	fun record(
		key: String,
		count: Int,
	): Boolean {
		val counts = read()
		if (!shouldStore(count, counts[key])) return false
		val json = JsonObject()
		for ((name, value) in (counts + (key to count)).toSortedMap()) json.addProperty(name, value)
		return try {
			file.parentFile?.mkdirs()
			// Through a rename, so the app dying mid-write can't leave a half-written file that loses every total.
			// There is no fsync, so a power loss can still empty the file; read() then returns no totals.
			val temp = File(file.path + ".tmp")
			temp.writeText(json.toString())
			if (!temp.renameTo(file)) throw IOException("Could not rename $temp to $file")
			true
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

		/** At least [MIN_STORED_COUNT], and at least half of any stored count. */
		fun shouldStore(
			count: Int,
			stored: Int?,
		): Boolean = count >= MIN_STORED_COUNT && (stored == null || 2L * count >= stored)
	}
}
