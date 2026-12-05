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

/** Each run kind's last full count (ADFA-7442), e.g. `{"build":871,"sync":406}`. Not thread-safe; use off the main thread. */
class TransformCountStore(
	private val file: File,
) {
	fun expectedTotal(kind: TransformRunKind): Int? = read()[kind.key]

	fun record(
		kind: TransformRunKind,
		count: Int,
	): Boolean {
		val counts = read()
		if (!shouldStore(count, counts[kind.key])) return false
		val json = JsonObject()
		for ((key, value) in (counts + (kind.key to count)).toSortedMap()) json.addProperty(key, value)
		return try {
			file.parentFile?.mkdirs()
			file.writeText(json.toString())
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
		return TransformRunKind.entries
			.mapNotNull { kind ->
				val value = json.get(kind.key)
				if (value is JsonPrimitive && value.isNumber && value.asInt > 0) kind.key to value.asInt else null
			}.toMap()
	}

	companion object {
		/** A run under this many transforms did not transform the libraries again. */
		const val MIN_STORED_COUNT = 20
		const val FILE_NAME = "transform-counts.json"
		private val log = LoggerFactory.getLogger(TransformCountStore::class.java)

		/** At least [MIN_STORED_COUNT], and at least half of any stored count. */
		fun shouldStore(
			count: Int,
			stored: Int?,
		): Boolean = count >= MIN_STORED_COUNT && (stored == null || 2L * count >= stored)
	}
}
