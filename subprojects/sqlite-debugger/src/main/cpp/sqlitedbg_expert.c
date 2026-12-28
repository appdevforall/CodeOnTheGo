// SQLite's ext/expert (expert/, from SQLite 3.55.0, unchanged; public domain like the rest of SQLite; it runs on the
// 3.49.1 requery ships, as it calls no newer API),
// compiled into the extension for suggest_indexes. Like sqlitedbg.c it reaches SQLite through the api
// table (sqlite3ext.h), so it runs on requery's SQLite. Included rather than compiled on its own so
// that the progress handler can be set on expert's own connections (p->dbv, p->dbm).
// expert asserts that its lookup of a free index name on its own connection succeeded (assert(rc==SQLITE_OK) in
// idxCreateFromCons), but the progress handler below interrupts that lookup at the deadline: a build without NDEBUG
// would abort the app there. With NDEBUG the run goes on as if the name were free; the handler counts steps per
// statement, so the short CREATE INDEX after it can still succeed, or fail with "already exists". The check after
// sqlite3_expert_analyze in sqlitedbg_expert_run turns either into SQLITE_INTERRUPT. Defined before any include, so
// <assert.h> sees it.
#ifndef NDEBUG
#define NDEBUG
#endif
#include "sqlite3ext.h"
SQLITE_EXTENSION_INIT3

// Under NDEBUG two of its functions use argc only in an assert.
#pragma GCC diagnostic push
#pragma GCC diagnostic ignored "-Wunused-parameter"
#include "expert/sqlite3expert.c"
#pragma GCC diagnostic pop
#include "sqlitedbg.h"

int sqlitedbg_expert_run(sqlite3 *db, const char *sql, int sample, int (*progress)(void *), void *arg,
                         sqlite3expert **out, char **errmsg) {
	*out = NULL;
	*errmsg = NULL;
	// expert opens two in-memory connections; the extension must not list or trace them as the app's
	sqlitedbg_private_open(1);
	sqlite3expert *p = sqlite3_expert_new(db, errmsg);
	sqlitedbg_private_open(0);
	if (!p) return SQLITE_ERROR;
	sqlite3_progress_handler(p->dbv, 1000, progress, arg);
	sqlite3_progress_handler(p->dbm, 1000, progress, arg);
	// Sampling reads every table that has an index, existing or candidate (not only those the statements name), whole
	// on db, and keeps that percentage of its rows for sqlite_stat1 (as upstream). It registers sqlite_expert_sample on
	// db for the run, and at 100 sqlite_expert_rem too (expert removes them after); the
	// temp table is made on expert's own connection p->dbv. At 0 nothing of the app's
	// data is read, and suggestions rest on SQLite's default estimates.
	int rc = sqlite3_expert_config(p, EXPERT_CONFIG_SAMPLE, sample < 0 ? 0 : sample > 100 ? 100 : sample);
	// The handler runs every 1000 VM steps, which a small schema may never reach: check between steps too.
	if (rc == SQLITE_OK) rc = progress(arg) ? SQLITE_INTERRUPT : sqlite3_expert_sql(p, sql, errmsg);
	if (rc == SQLITE_OK) rc = progress(arg) ? SQLITE_INTERRUPT : sqlite3_expert_analyze(p, errmsg);
	// Statements that each ran under 1000 steps never met the handler, and an interrupted one can leave expert's later
	// steps to succeed or fail for another reason (see NDEBUG above): a deadline that passed during the analysis wins.
	if (progress(arg)) {
		rc = SQLITE_INTERRUPT;
		sqlite3_free(*errmsg);
		*errmsg = NULL;
	}
	if (rc != SQLITE_OK) {
		sqlite3_expert_destroy(p);
		return rc;
	}
	*out = p;
	return SQLITE_OK;
}
