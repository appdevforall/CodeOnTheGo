package org.appdevforall.sqlitedebugger.engine

import java.util.Locale

/**
 * The PRAGMAs that SQLite carries out while it compiles them, which is before a breakpoint can pause them (ADFA-7872):
 * the ones whose value changed in SQLite 3.54.1 when `PRAGMA name = value` was compiled and not run, and page_size,
 * which its source sets there too.
 */
internal object EarlyPragmas {
	private val NAMES =
		(
			"analysis_limit auto_vacuum automatic_index busy_timeout cache_size cache_spill case_sensitive_like cell_size_check " +
				"checkpoint_fullfsync count_changes defer_foreign_keys empty_result_callbacks encoding foreign_keys full_column_names " +
				"fullfsync hard_heap_limit ignore_check_constraints journal_size_limit legacy_alter_table locking_mode mmap_size " +
				"page_size query_only read_uncommitted recursive_triggers reverse_unordered_selects secure_delete " +
				"short_column_names soft_heap_limit synchronous temp_store temp_store_directory threads trusted_schema " +
				"wal_autocheckpoint writable_schema"
		).split(" ").toSet()

	/** Space and comments. */
	private const val GAP = """(?:[\s;]++|--[^\n]*+|/\*[\s\S]*?\*/)"""

	/** Without a value a PRAGMA only reads. */
	private val WITH_VALUE =
		Regex(
			"""^$GAP*+(?:EXPLAIN$GAP++(?:QUERY$GAP++PLAN$GAP++)?)?PRAGMA$GAP++(?:["'`\[]?\w+["'`\]]?$GAP*+\.$GAP*+)?["'`\[]?(\w+)["'`\]]?$GAP*+[=(]""",
			RegexOption.IGNORE_CASE,
		)

	/** The name of the setting that [sql] changed when it was compiled, or null. */
	fun changedBy(sql: String): String? =
		WITH_VALUE
			.find(sql)
			?.groupValues
			?.get(1)
			?.lowercase(Locale.ROOT)
			?.takeIf { it in NAMES }
}
