package org.appdevforall.codeonthego.indexing

/**
 * An immutable map from each path a [SQLiteIndex] knows to the `_sid` it reaches. With content identity
 * several paths can reach one `_sid`. Every entry a query returns must carry a path its caller asked for:
 * the Kotlin LSP finds a symbol's module by its source id.
 */
internal class SourceMap(
	val sidByPath: Map<String, Long>,
) {
	private val firstPathBySid: Map<Long, String> = firstPaths(sidByPath.entries.map { it.key to it.value })

	/**
	 * The `_sid`s [paths] reach, each with the requested path that sorts first, which its rows are
	 * reported under. Unmapped paths are dropped; `null` reaches every mapped `_sid`.
	 */
	fun resolve(paths: Collection<String>?): Map<Long, String> =
		if (paths == null) firstPathBySid else firstPaths(paths.mapNotNull { p -> sidByPath[p]?.let { p to it } })

	/** The path [sid]'s rows are reported under in an unscoped read, or null if no path reaches it. */
	fun firstPathOf(sid: Long): String? = firstPathBySid[sid]

	private fun firstPaths(pairs: List<Pair<String, Long>>): Map<Long, String> {
		val out = HashMap<Long, String>()
		for ((path, sid) in pairs) {
			val current = out[sid]
			if (current == null || path < current) out[sid] = path
		}
		return out
	}

	companion object {
		val EMPTY = SourceMap(emptyMap())
	}
}
