package org.appdevforall.codeonthego.indexing

import java.util.TreeSet

/**
 * The paths a [SQLiteIndex] knows and the `_sid` each reaches. With content identity several paths can
 * reach one `_sid`. Every entry a query returns must carry a path its caller asked for: the Kotlin LSP
 * finds a symbol's module by its source id.
 *
 * Not thread-safe: [SQLiteIndex] reads and changes it only under its mutex, and changes it only after
 * the transaction that added or removed the sources commits. A change costs time for the paths it
 * touches, not for the whole map, because the Kotlin file index adds one source per insert.
 */
internal class SourceMap {
	private val sidByPath = HashMap<String, Long>()
	private val pathsBySid = HashMap<Long, TreeSet<String>>()
	private val firstPathBySid = HashMap<Long, String>()

	/** The `_sid` [path] reaches, or null. */
	fun sidOf(path: String): Long? = sidByPath[path]

	/** Adds each path in [entries] with the `_sid` it reaches. */
	fun addAll(entries: Map<String, Long>) {
		for ((path, sid) in entries) {
			val old = sidByPath.put(path, sid)
			if (old != null && old != sid) detach(path, old)
			val paths = pathsBySid.getOrPut(sid) { TreeSet() }
			paths.add(path)
			firstPathBySid[sid] = paths.first()
		}
	}

	/** Removes [paths]; a `_sid` that no path reaches any more is forgotten. */
	fun removeAll(paths: Collection<String>) {
		for (path in paths) {
			val sid = sidByPath.remove(path) ?: continue
			detach(path, sid)
		}
	}

	fun clear() {
		sidByPath.clear()
		pathsBySid.clear()
		firstPathBySid.clear()
	}

	/**
	 * The `_sid`s [paths] reach, each with the requested path that sorts first, which its rows are
	 * reported under. Unmapped paths are dropped.
	 */
	fun resolve(paths: Collection<String>): Map<Long, String> {
		val out = HashMap<Long, String>()
		for (path in paths) {
			val sid = sidByPath[path] ?: continue
			val current = out[sid]
			if (current == null || path < current) out[sid] = path
		}
		return out
	}

	/** The path [sid]'s rows are reported under in an unscoped read, or null if no path reaches it. */
	fun firstPathOf(sid: Long): String? = firstPathBySid[sid]

	/** Every `_sid` some path reaches, each with the path its rows are reported under; a copy. */
	fun firstPaths(): Map<Long, String> = HashMap(firstPathBySid)

	private fun detach(
		path: String,
		sid: Long,
	) {
		val paths = pathsBySid[sid] ?: return
		paths.remove(path)
		if (paths.isEmpty()) {
			pathsBySid.remove(sid)
			firstPathBySid.remove(sid)
		} else {
			firstPathBySid[sid] = paths.first()
		}
	}
}
