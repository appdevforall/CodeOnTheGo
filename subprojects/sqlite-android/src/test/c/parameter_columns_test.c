// Host test of cogo_sqlite3_parameter_columns (patches/sqlite/0002-parameter-columns.patch, ADFA-7872). Run by test.sh.
#include <stdio.h>
#include <string.h>

#include "sqlite3.h"

void cogo_sqlite3_set_changes(sqlite3 *db, sqlite3_int64 n);
int cogo_sqlite3_parameter_columns(sqlite3 *db, const void *zSql, int nBytes, void (*xParam)(void *, int, const char *, const char *),
                                   void *pCtx);

static int g_checks, g_failures;

#define CHECK(cond, what)                                                \
	do {                                                                 \
		g_checks++;                                                      \
		if (!(cond)) {                                                   \
			g_failures++;                                                \
			printf("FAIL %s:%d: %s: %s\n", __FILE__, __LINE__, what, #cond); \
		}                                                                \
	} while (0)

enum { MAX_PARAMETERS = 32 };

typedef struct columns {
	char text[MAX_PARAMETERS + 1][80];  // by the parameter's number, from 1
	int unknown;                        // calls with a number outside that
} columns;

static void collect(void *context, int parameter, const char *table, const char *column) {
	columns *c = context;
	if (parameter < 1 || parameter > MAX_PARAMETERS) c->unknown++;
	else if (!*c->text[parameter]) snprintf(c->text[parameter], sizeof c->text[parameter], "%s%s%s", table ? table : "", table ? "." : "", column);
}

static int utf16(const char *sql, char *out, int size) {
	int n = 0;
	for (; *sql && n + 2 < size; sql++) {
		out[n++] = *sql;
		out[n++] = 0;
	}
	return n;
}

static int columns_of(sqlite3 *db, const char *sql, columns *c) {
	char wide[2000];
	memset(c, 0, sizeof *c);
	return cogo_sqlite3_parameter_columns(db, wide, utf16(sql, wide, sizeof wide), collect, c);
}

static const char SCHEMA[] =
    "CREATE TABLE foo(id INTEGER PRIMARY KEY, bar TEXT, baz REAL);"
    "CREATE TABLE log(msg TEXT, foo_id INTEGER);"
    "CREATE TABLE gen(a, twice AS (a * 2), b);"
    "CREATE TABLE pair(k, v, PRIMARY KEY(k)) WITHOUT ROWID;"
    "CREATE VIEW v AS SELECT bar AS name FROM foo WHERE baz > 1;"
    "CREATE VIRTUAL TABLE ft USING fts4(x);"
    "CREATE TRIGGER tr AFTER UPDATE ON foo BEGIN INSERT INTO log(msg) SELECT bar FROM foo WHERE id = new.id; END;";

// sql, then each parameter's column in order, '-' for none
static const struct {
	const char *sql, *want;
} CASES[] = {
    {"INSERT INTO foo(bar, baz) VALUES(?, ?)", "foo.bar foo.baz"},
    {"INSERT INTO foo VALUES(?, ?, ?)", "foo.id foo.bar foo.baz"},
    {"INSERT INTO foo(baz, rowid) VALUES(?, ?)", "foo.baz foo.id"},
    {"INSERT INTO log(rowid, msg) VALUES(?, ?)", "log.rowid log.msg"},
    // SQLite codes a long VALUES row by row while it parses
    {"INSERT INTO foo(bar, baz) VALUES(?, ?), (?, ?), (?, 1), (2, ?)", "foo.bar foo.baz foo.bar foo.baz foo.bar foo.baz"},
    // Room's INSERT for a generated key
    {"INSERT OR ABORT INTO `foo` (`id`,`bar`,`baz`) VALUES (nullif(?, 0),?,?)", "foo.id foo.bar foo.baz"},
    {"INSERT INTO gen VALUES(?, ?)", "gen.a gen.b"},
    {"INSERT INTO foo(bar, baz) VALUES(upper(?), ? + 1)", "- -"},
    {"INSERT INTO foo(bar, baz) SELECT msg, ? FROM log WHERE foo_id = ? UNION SELECT ?, 2", "foo.baz log.foo_id foo.bar"},
    {"INSERT INTO foo SELECT ?, log.*  FROM log", "foo.id"},
    {"INSERT INTO foo SELECT log.*, ? FROM log", "-"},
    {"INSERT INTO foo SELECT *, ? FROM log", "-"},
    {"WITH c AS (SELECT ?) INSERT INTO foo(bar) SELECT * FROM c", "-"},
    {"INSERT INTO foo VALUES(?, ?, ?) ON CONFLICT(id) DO UPDATE SET bar = ?, baz = excluded.baz WHERE baz < ?",
     "foo.id foo.bar foo.baz foo.bar foo.baz"},
    {"REPLACE INTO pair VALUES(?, ?)", "pair.k pair.v"},
    {"UPDATE foo SET baz = ?, bar = coalesce(?, bar) WHERE id = ?", "foo.baz foo.bar foo.id"},
    {"UPDATE foo SET (bar, baz) = (?, ?), rowid = ?", "foo.bar foo.baz foo.id"},
    {"UPDATE foo SET bar = ? FROM log WHERE log.foo_id = foo.id AND log.msg = ?", "foo.bar log.msg"},
    {"UPDATE foo SET baz = baz + ?", "-"},
    {"DELETE FROM foo WHERE id IN (SELECT foo_id FROM log WHERE msg = :msg)", "log.msg"},
    {"SELECT * FROM foo f JOIN log l ON l.foo_id = ? WHERE f.bar LIKE ? AND l.msg IN (?, ?) AND baz BETWEEN ? AND ? LIMIT ? OFFSET ?",
     "log.foo_id foo.bar log.msg log.msg foo.baz foo.baz - -"},
    {"SELECT * FROM foo WHERE bar IN (?)", "foo.bar"},
    {"SELECT * FROM foo WHERE ? < baz OR bar IS ? OR bar GLOB ? OR bar = ? COLLATE nocase", "foo.baz foo.bar foo.bar foo.bar"},
    {"SELECT * FROM foo WHERE (bar, baz) > (?, ?)", "foo.bar foo.baz"},
    {"SELECT * FROM foo WHERE lower(bar) = ? OR baz > ? + 1 OR bar LIKE '%' || ? || '%'", "- - -"},
    {"SELECT * FROM foo WHERE (?1 IS NULL OR bar = ?1) AND baz = ?3", "foo.bar - foo.baz"},
    {"SELECT bar = ?, (SELECT max(foo_id) FROM log WHERE msg = ?) FROM foo GROUP BY bar HAVING bar <> ?", "foo.bar log.msg foo.bar"},
    {"SELECT * FROM v WHERE name = ?", "v.name"},
    {"SELECT * FROM (SELECT bar AS b FROM foo) WHERE b = ?", "b"},
    {"WITH c(n) AS (SELECT bar FROM foo WHERE id = ?) SELECT * FROM c WHERE n = ?", "foo.id n"},
    {"SELECT * FROM ft WHERE x MATCH ? AND docid = ?", "ft.x ft.docid"},
    {"UPDATE foo SET baz = nullif(bar, ?), bar = nullif(?, '')", "- foo.bar"},
    {"SELECT * FROM foo WHERE nullif(bar, ?) = baz", "-"},
    {"DELETE FROM foo WHERE id = ? RETURNING bar = ?, ?", "foo.id foo.bar -"},
    {"EXPLAIN SELECT * FROM foo WHERE id = ?", "foo.id"},
    {"SELECT * FROM foo WHERE id = 1", ""},
};

static void test_cases(sqlite3 *db) {
	for (size_t i = 0; i < sizeof CASES / sizeof *CASES; i++) {
		const char *sql = CASES[i].sql;
		columns c;
		CHECK(columns_of(db, sql, &c) == SQLITE_OK, sql);
		CHECK(c.unknown == 0, sql);
		sqlite3_stmt *st = NULL;
		CHECK(sqlite3_prepare_v2(db, sql, -1, &st, NULL) == SQLITE_OK, sql);
		char got[1000] = "";
		for (int p = 1, n = 0; p <= sqlite3_bind_parameter_count(st); p++)
			n += snprintf(got + n, sizeof got - (size_t)n, "%s%s", p > 1 ? " " : "", *c.text[p] ? c.text[p] : "-");
		sqlite3_finalize(st);
		g_checks++;
		if (strcmp(got, CASES[i].want) != 0) {
			g_failures++;
			printf("FAIL %s\n  want %s\n  got  %s\n", sql, CASES[i].want, got);
		}
	}
	sqlite3_stmt *st = NULL;
	sqlite3_prepare_v2(db, "SELECT count(*) FROM foo", -1, &st, NULL);
	CHECK(sqlite3_step(st) == SQLITE_ROW && sqlite3_column_int(st, 0) == 0, "no statement was run");
	sqlite3_finalize(st);
}

static void test_errors(sqlite3 *db) {
	columns c;
	CHECK((columns_of(db, "SELECT nope FROM foo WHERE id = ?", &c) & 0xff) == SQLITE_ERROR, "an unknown column");
	CHECK((columns_of(db, "SELECT FROM", &c) & 0xff) == SQLITE_ERROR, "a syntax error");
	CHECK((columns_of(db, "INSERT INTO foo VALUES(?, ?, ?, ?)", &c) & 0xff) == SQLITE_ERROR, "too many values");
	CHECK((columns_of(db, "INSERT INTO foo(bar) VALUES(?, ?)", &c) & 0xff) == SQLITE_ERROR, "more values than columns");
	CHECK(columns_of(db, "", &c) == SQLITE_OK, "no statement");

	sqlite3_exec(db, "PRAGMA foreign_keys = OFF", NULL, NULL, NULL);
	CHECK(columns_of(db, "PRAGMA foreign_keys = ON", &c) == SQLITE_OK, "a PRAGMA is no error");
	int on = -1;
	sqlite3_db_config(db, SQLITE_DBCONFIG_ENABLE_FKEY, -1, &on);
	CHECK(on == 0, "a PRAGMA is not carried out");
}

// SQLite here has no limit on the depth of an expression
static void test_depth(sqlite3 *db) {
	static char sql[40000], wide[80000];
	int n = snprintf(sql, sizeof sql, "SELECT * FROM foo WHERE id = ?");
	for (int i = 0; i < 1000; i++) n += snprintf(sql + n, sizeof sql - (size_t)n, " OR bar = 'x'");
	snprintf(sql + n, sizeof sql - (size_t)n, " OR bar = ?");
	columns c = {0};
	CHECK(cogo_sqlite3_parameter_columns(db, wide, utf16(sql, wide, sizeof wide), collect, &c) == SQLITE_OK, "a chain of 1,000 ORs");
	CHECK(!strcmp(c.text[1], "foo.id") && !strcmp(c.text[2], "foo.bar"), "both ends of a chain of 1,000 ORs");
}

// EXPLAIN QUERY PLAN of a write sets changes() to 0, which cogo_sqlite3_set_changes undoes
static void test_set_changes(sqlite3 *db) {
	CHECK(sqlite3_exec(db, "CREATE TEMP TABLE c(x); INSERT INTO c VALUES(1), (2), (3)", NULL, NULL, NULL) == SQLITE_OK, "three rows");
	sqlite3_int64 total = sqlite3_total_changes64(db);
	CHECK(sqlite3_exec(db, "EXPLAIN QUERY PLAN DELETE FROM c WHERE x = 1", NULL, NULL, NULL) == SQLITE_OK, "a plan");
	CHECK(sqlite3_changes64(db) == 0, "SQLite keeps changes() now: cogo_sqlite3_set_changes is not needed");
	cogo_sqlite3_set_changes(db, 3);
	CHECK(sqlite3_changes64(db) == 3 && sqlite3_total_changes64(db) == total, "changes() is back");
}

int main(int argc, char **argv) {
	(void)argc;
	(void)argv;
	sqlite3 *db = NULL;
	CHECK(sqlite3_open(":memory:", &db) == SQLITE_OK, "open");
	CHECK(sqlite3_exec(db, SCHEMA, NULL, NULL, NULL) == SQLITE_OK, "schema");
	test_cases(db);
	test_errors(db);
	test_depth(db);
	test_set_changes(db);
	CHECK(sqlite3_close(db) == SQLITE_OK, "close");
	printf("%d checks, %d failures\n", g_checks, g_failures);
	return g_failures != 0;
}
