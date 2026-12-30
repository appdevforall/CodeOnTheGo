package org.appdevforall.codeonthego.indexing

import java.util.TreeSet

/**
 * The paths a [SQLiteIndex] knows and the `_sid` each reaches. With content identity several paths can
 * reach one `_sid`. A query returns each row once per path its caller asked for that reaches it: the
 * Kotlin LSP finds a symbol's module by its source id.
 *
 * Not thread-safe: [SQLiteIndex] reads and changes it only under its mutex, and changes it only after
 * the transaction that added or removed the sources commits. A change costs time for the paths it
 * touches, not for the whole map, because the Kotlin file index adds one source per insert.
 */
internal class SourceMap {
	private val sidByPath = HashMap<String, Long>()
	private val pathsBySid = HashMap<Long, TreeSet<String>>()

	/** The smallest path of each `_sid`; read only where a null scope means path mode (one path per `_sid`). */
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
	 * The `_sid`s [paths] reach, each with every requested path that reaches it, sorted and without
	 * duplicates; its rows are reported once under each. Unmapped paths are dropped.
	 */
	fun resolve(paths: Collection<String>): Map<Long, List<String>> {
		val out = HashMap<Long, TreeSet<String>>()
		for (path in paths) {
			val sid = sidByPath[path] ?: continue
			out.getOrPut(sid) { TreeSet() }.add(path)
		}
		return out.mapValues { it.value.toList() }
	}

	/** The path [sid]'s rows are reported under when the scope is null (path mode), or null if no path reaches it. */
	fun firstPathOf(sid: Long): String? = firstPathBySid[sid]

	/** Every `_sid` some path reaches, each with all its paths, sorted; a copy. */
	fun allPaths(): Map<Long, List<String>> = pathsBySid.mapValues { it.value.toList() }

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
