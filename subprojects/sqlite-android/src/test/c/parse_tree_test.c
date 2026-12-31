// Host test of cogo_sqlite3_parse_tree (patches/sqlite/0001-parse-tree.patch, ADFA-7867). Run by test.sh.
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

#include "sqlite3.h"

char *cogo_sqlite3_parse_tree(sqlite3 *db, const char *zSql, int nMax, int *pRc);

static int g_checks, g_failures;

#define CHECK(cond, what)                                                \
	do {                                                                 \
		g_checks++;                                                      \
		if (!(cond)) {                                                   \
			g_failures++;                                                \
			printf("FAIL %s:%d: %s: %s\n", __FILE__, __LINE__, what, #cond); \
		}                                                                \
	} while (0)

static int count(const char *text, const char *word) {
	int n = 0;
	for (const char *p = text; (p = strstr(p, word)); p += strlen(word)) n++;
	return n;
}

static sqlite3 *open_db(const char *path) {
	sqlite3 *db = NULL;
	CHECK(sqlite3_open(path, &db) == SQLITE_OK, "open");
	sqlite3_busy_timeout(db, 5000);
	return db;
}

static const char SCHEMA[] =
    "CREATE TABLE foo(id INTEGER PRIMARY KEY, bar TEXT, baz REAL);"
    "CREATE TABLE log(msg TEXT, foo_id INTEGER);"
    "CREATE VIEW v AS SELECT bar FROM foo;"
    "CREATE VIRTUAL TABLE ft USING fts4(x);"
    "CREATE TRIGGER tr AFTER DELETE ON foo BEGIN INSERT INTO log(msg) SELECT 'in trigger'; END;";

// sql, the result of preparing it, then what its tree must hold ('|' between words), or NULL for no tree
static const struct {
	const char *sql;
	int rc;
	const char *words;
} CASES[] = {
    {"SELECT bar AS b FROM foo WHERE baz > ? AND bar LIKE :n ORDER BY 1 DESC LIMIT 18", SQLITE_OK,
     "SELECT|AS b|ID \"bar\"|WHERE|GT|VARIABLE(?,1)|FUNCTION 'LIKE'|VARIABLE(:n,2)|ORDERBY|DESC|LIMIT|18"},
    {"EXPLAIN SELECT 1", SQLITE_OK, "SELECT|SPAN(\"1\")"},
    {"WITH c AS (SELECT 1 AS a) SELECT * FROM c", SQLITE_OK, "WITH|AS a|ASKTERISK"},
    {"SELECT 1 UNION ALL SELECT 2", SQLITE_OK, "UNION ALL"},
    {"SELECT sum(baz) OVER (ORDER BY id) FROM foo", SQLITE_OK, "FUNCTION 'sum'|OVER"},
    {"INSERT INTO log(msg) SELECT bar FROM foo WHERE baz > ?", SQLITE_OK, "INSERT|COLUMNS|msg|DATA-SOURCE|VARIABLE(?,1)"},
    // SQLite codes a long VALUES row by row while it parses: the tree must still be the whole INSERT
    {"INSERT INTO log VALUES(?,?),(?,3),(5,6)", SQLITE_OK, "INSERT|VARIABLE(?,1)|VARIABLE(?,2)|VARIABLE(?,3)|6"},
    {"INSERT INTO foo VALUES(1,2,3) ON CONFLICT(id) DO UPDATE SET bar = ?", SQLITE_OK, "INSERT|UPSERT|VARIABLE(?,1)"},
    {"UPDATE foo SET bar = ? WHERE id = ?", SQLITE_OK, "UPDATE|SET|bar|VARIABLE(?,1)|WHERE|VARIABLE(?,2)"},
    {"DELETE FROM foo WHERE id IN (?, ?)", SQLITE_OK, "DELETE|IN|VARIABLE(?,2)"},
    {"CREATE TABLE copy AS SELECT bar FROM foo", SQLITE_OK, "SELECT|SPAN(\"bar\")"},
    // fts4 prepares SQL of its own when it is opened: only the outer statement is printed
    {"SELECT * FROM ft WHERE x MATCH 'a'", SQLITE_OK, "SELECT|ID \"x\"|'a'"},
    {"SELECT nope FROM foo", SQLITE_ERROR, "ID \"nope\""},
    {"SELECT FROM", SQLITE_ERROR, NULL},
    {"PRAGMA user_version", SQLITE_OK, NULL},
    {"CREATE TABLE plain(a)", SQLITE_OK, NULL},
    {"", SQLITE_OK, NULL},
};

static void test_cases(sqlite3 *db) {
	for (size_t i = 0; i < sizeof CASES / sizeof *CASES; i++) {
		int rc = -1;
		char *tree = cogo_sqlite3_parse_tree(db, CASES[i].sql, 1000000, &rc);
		CHECK((rc & 0xff) == CASES[i].rc, CASES[i].sql);
		CHECK(!tree == !CASES[i].words, CASES[i].sql);
		if (tree && CASES[i].words) {
			char words[400];
			snprintf(words, sizeof words, "%s", CASES[i].words);
			char *save = NULL;
			for (char *w = strtok_r(words, "|", &save); w; w = strtok_r(NULL, "|", &save)) {
				g_checks++;
				if (!strstr(tree, w)) {
					g_failures++;
					printf("FAIL no \"%s\" in the tree of %s\n%s", w, CASES[i].sql, tree);
				}
			}
			int roots = 0;  // a line at the left edge starts a tree
			for (const char *p = tree; p; p = strchr(p, '\n') ? strchr(p, '\n') + 1 : NULL) roots += *p == '\'' || *p == '|';
			CHECK(roots == 1, CASES[i].sql);
		}
		sqlite3_free(tree);
	}
	// nothing was run
	sqlite3_stmt *st = NULL;
	sqlite3_prepare_v2(db, "SELECT count(*) FROM sqlite_master WHERE name IN ('copy', 'plain')", -1, &st, NULL);
	CHECK(sqlite3_step(st) == SQLITE_ROW && sqlite3_column_int(st, 0) == 0, "no statement was run");
	sqlite3_finalize(st);
}

// What SQLite adds to a statement, or does while it compiles one, stays out of the tree and of the connection
static void test_as_written(sqlite3 *db) {
	int rc = -1;
	char *tree = cogo_sqlite3_parse_tree(db, "DELETE FROM foo WHERE id = 1 RETURNING bar", 1000000, &rc);
	CHECK(rc == SQLITE_OK && tree && !strstr(tree, "TRIGGER"), "the table's triggers are not in the tree");
	sqlite3_free(tree);

	sqlite3_exec(db, "PRAGMA foreign_keys = OFF", NULL, NULL, NULL);
	CHECK(cogo_sqlite3_parse_tree(db, "PRAGMA foreign_keys = ON", 1000000, &rc) == NULL, "a PRAGMA has no tree");
	CHECK(rc == SQLITE_OK, "a PRAGMA is no error");
	int on = -1;
	sqlite3_db_config(db, SQLITE_DBCONFIG_ENABLE_FKEY, -1, &on);
	CHECK(on == 0, "a PRAGMA is not carried out");

	// Carried out, this one drops every TEMP table
	sqlite3_exec(db, "CREATE TEMP TABLE kept(a); INSERT INTO kept VALUES (1)", NULL, NULL, NULL);
	CHECK(cogo_sqlite3_parse_tree(db, "PRAGMA temp_store = MEMORY", 1000000, &rc) == NULL, "PRAGMA temp_store has no tree");
	CHECK(sqlite3_exec(db, "SELECT a FROM kept", NULL, NULL, NULL) == SQLITE_OK, "PRAGMA temp_store keeps the TEMP tables");
	sqlite3_exec(db, "DROP TABLE kept", NULL, NULL, NULL);
}

// SQLite here has no limit on the depth of an expression, so the printer needs its own
static void test_depth(sqlite3 *db) {
	static char sql[80000];
	static const int terms[] = {150, 3000};
	for (int t = 0; t < 2; t++) {
		int n = snprintf(sql, sizeof sql, "SELECT * FROM foo WHERE id = 0");
		for (int i = 1; i < terms[t]; i++) n += snprintf(sql + n, sizeof sql - (size_t)n, " OR id = %d", i);
		int rc = -1;
		char *tree = cogo_sqlite3_parse_tree(db, sql, 100000000, &rc);
		if (t == 0) CHECK(rc == SQLITE_OK && tree && strstr(tree, "149"), "a chain of 150 ORs is whole");
		else CHECK(rc == SQLITE_TOOBIG && !tree, "a chain of 3,000 ORs is too deep, and does not use up the stack");
		sqlite3_free(tree);
	}
}

static void test_limits(sqlite3 *db) {
	int rc = -1;
	CHECK(cogo_sqlite3_parse_tree(db, "SELECT bar, baz FROM foo", 100, &rc) == NULL, "a tree over the limit");
	CHECK(rc == SQLITE_TOOBIG, "a tree over the limit is SQLITE_TOOBIG");
	// a line longer than the 1,000 bytes that SQLite's own printer keeps
	char sql[3100];
	int n = snprintf(sql, sizeof sql, "SELECT '");
	memset(sql + n, 'x', 3000);
	snprintf(sql + n + 3000, sizeof sql - (size_t)n - 3000, "end'");
	char *tree = cogo_sqlite3_parse_tree(db, sql, 1000000, &rc);
	CHECK(rc == SQLITE_OK && tree && strstr(tree, "xend'"), "a long literal is whole");
	sqlite3_free(tree);
}

// A statement prepared again because another connection changed the schema gives one tree
static void test_schema_change(const char *path) {
	sqlite3 *a = open_db(path), *b = open_db(path);
	sqlite3_exec(a, "CREATE TABLE t(a)", NULL, NULL, NULL);
	sqlite3_exec(b, "SELECT * FROM t", NULL, NULL, NULL);
	sqlite3_exec(a, "ALTER TABLE t ADD COLUMN late", NULL, NULL, NULL);
	int rc = -1;
	char *tree = cogo_sqlite3_parse_tree(b, "SELECT late FROM t", 1000000, &rc);
	CHECK(rc == SQLITE_OK, "prepared again after a schema change");
	CHECK(tree && count(tree, "ID \"late\"") == 1, "one tree after a schema change");
	sqlite3_free(tree);
	sqlite3_close(a);
	sqlite3_close(b);
}

// Trees on several connections at once, beside connections that only prepare: no text may cross over
static void *worker(void *arg) {
	int id = (int)(intptr_t)arg;
	sqlite3 *db = NULL;  // not open_db: CHECK is for the main thread
	intptr_t bad = sqlite3_open(":memory:", &db) != SQLITE_OK || sqlite3_exec(db, SCHEMA, NULL, NULL, NULL) != SQLITE_OK;
	char sql[80], want[40];
	snprintf(sql, sizeof sql, "SELECT bar AS w%d FROM foo WHERE id = %d", id, id);
	snprintf(want, sizeof want, "AS w%d ", id);
	for (int i = 0; i < 500; i++) {
		if (id % 2) {
			int rc;
			char *tree = cogo_sqlite3_parse_tree(db, sql, 1000000, &rc);
			bad += rc != SQLITE_OK || !tree || count(tree, "AS w") != 1 || !strstr(tree, want);
			sqlite3_free(tree);
		} else {
			sqlite3_stmt *st = NULL;
			bad += sqlite3_prepare_v2(db, sql, -1, &st, NULL) != SQLITE_OK;
			sqlite3_finalize(st);
		}
	}
	sqlite3_close(db);
	return (void *)bad;
}

int main(int argc, char **argv) {
	sqlite3 *db = open_db(":memory:");
	CHECK(sqlite3_exec(db, SCHEMA, NULL, NULL, NULL) == SQLITE_OK, "schema");
	test_cases(db);
	test_as_written(db);
	test_depth(db);
	test_limits(db);
	sqlite3_close(db);
	if (argc > 1) test_schema_change(argv[1]);
	pthread_t threads[8];
	for (int i = 0; i < 8; i++) {
		if (pthread_create(&threads[i], NULL, worker, (void *)(intptr_t)i) != 0) {
			printf("FAIL cannot start a thread\n");
			return 1;
		}
	}
	for (int i = 0; i < 8; i++) {
		void *bad = NULL;
		CHECK(pthread_join(threads[i], &bad) == 0 && bad == NULL, "a tree of another thread's statement");
	}
	printf("%d checks, %d failures\n", g_checks, g_failures);
	return g_failures != 0;
}
