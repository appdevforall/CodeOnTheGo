package org.appdevforall.codeonthego.indexing.api

/**
 * An index whose sources are keyed by content and reached through paths, so a library in several projects
 * is stored once. Queries still take paths. A path that reaches nothing, shows an incomplete source, or
 * whose new source is complete links at once; one that shows another complete source keeps it until the
 * new source's pass completes.
 *
 * The members of [Index] split by what they take: `containsSource`, `query`, `distinctValues`,
 * `subpackages` and `containsPackage` take paths; `sourceFingerprint(s)`, `insertSource` and
 * `removeBySource(s)` take identities, so `removeBySources(listOf(path))` deletes nothing.
 */
interface ContentAddressedSources {
	/** Whether sources are keyed by content; when false, every other member throws. */
	val isContentAddressed: Boolean

	/** Every recorded path, with what it reaches. */
	suspend fun pathRecords(): Map<String, PathRecord>

	/**
	 * Links each path to its identity in one transaction, creating a source for a new identity, and marks
	 * every linked source used at [now]. Returns the identities not completely indexed; each must be indexed
	 * under that identity for its paths to show it.
	 */
	suspend fun linkPaths(
		links: Collection<PathLink>,
		now: Long,
	): Set<String>

	/** Forgets [paths]; a source left unreached is removed by a later prune. */
	suspend fun unlinkPaths(paths: Collection<String>)

	/**
	 * In one transaction, detaches each unpinned source no path in [protectPaths] reaches (now or pending)
	 * that is indexed and reached by no path, or last used before [cutoff]: its paths are deleted, paths
	 * waiting for it stop waiting, and its identity becomes `~pruned:<sid>`, free to be indexed again. A
	 * source pinned by a shipped bundle is kept. Returns every detached `_sid`, including any a crash left,
	 * for [dropDetachedChunk].
	 */
	suspend fun detachPrunable(
		protectPaths: Set<String>,
		cutoff: Long,
	): List<Long>

	/** Deletes one chunk of detached source [sid]'s rows in one transaction; true once nothing is left. */
	suspend fun dropDetachedChunk(sid: Long): Boolean
}

/** A path, its file's stat (size:mtime), and the identity of its content. */
data class PathLink(
	val path: String,
	val stat: String,
	val identity: String,
)

/** What a path shows ([identity], read at [stat], complete if [indexed]) and the newer identity it waits for. */
data class PathRecord(
	val stat: String,
	val identity: String,
	val indexed: Boolean,
	val pendingStat: String?,
	val pendingIdentity: String?,
)
