package org.appdevforall.codeonthego.indexing.jvm

/** The library index's tables as format 5 (stage e4530964e4) created them. */
internal val FORMAT_5_DDL =
	listOf(
		"CREATE TABLE jvm_symbols (_key TEXT NOT NULL, _source_id TEXT NOT NULL, f_name TEXT, f_name_lower TEXT, " +
			"f_package TEXT, f_kind TEXT, f_receiverType TEXT, f_containingClass TEXT, f_language TEXT, " +
			"_payload BLOB NOT NULL, _gen INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (_source_id, _key))",
		"CREATE TABLE jvm_symbols_sources (_source_id TEXT NOT NULL PRIMARY KEY, _fingerprint TEXT NOT NULL)",
		"CREATE TABLE jvm_symbols_packages (_source_id TEXT NOT NULL, name TEXT NOT NULL, parent TEXT NOT NULL, " +
			"_gen INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (_source_id, name)) WITHOUT ROWID",
		"CREATE INDEX idx_jvm_symbols_packages_parent ON jvm_symbols_packages(parent, _source_id)",
		"CREATE INDEX idx_jvm_symbols_key ON jvm_symbols(_key, _source_id)",
	) +
		listOf("name", "name_lower", "package", "kind", "receiverType", "containingClass", "language").map {
			"CREATE INDEX idx_jvm_symbols_f_$it ON jvm_symbols(f_$it)"
		}
