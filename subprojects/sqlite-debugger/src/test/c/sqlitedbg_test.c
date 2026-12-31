// Host tests of the SQLite debugger's extension (ADFA-7135), run by test.sh against SQLite built
// from the amalgamation as requery builds it (SQLITE_THREADSAFE=2). The extension keeps process
// state and installs once, so the tests share one install and run in order.
//
// Usage: sqlitedbg_test [--write-fixture BIN TSV | --check-fixture BIN TSV]
#define _GNU_SOURCE
#include <assert.h>
#include <pthread.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
#include <sys/resource.h>
#include <sys/stat.h>
#include <sys/syscall.h>

#include "sqlite3.h"
#include "expert/sqlite3expert.h"
#include "sqlitedbg.h"

_Static_assert(offsetof(sqlitedbg_event_record, execution_id) == 72, "execution_id offset");
_Static_assert(offsetof(sqlitedbg_event_record, full_scan_steps) == 80, "counters offset");
_Static_assert(sizeof(sqlitedbg_event_record) == 96, "event record size");

static int g_failures;
static int g_checks;

#define CHECK(cond)                                                                      \
	do {                                                                                 \
		g_checks++;                                                                      \
		if (!(cond)) {                                                                   \
			g_failures++;                                                                \
			fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond);              \
		}                                                                                \
	} while (0)

#define CHECK_EQ(a, b)                                                                   \
	do {                                                                                 \
		long long va_ = (long long)(a), vb_ = (long long)(b);                            \
		g_checks++;                                                                      \
		if (va_ != vb_) {                                                                \
			g_failures++;                                                                \
			fprintf(stderr, "FAIL %s:%d: %s == %s (%lld vs %lld)\n", __FILE__, __LINE__, \
			        #a, #b, va_, vb_);                                                   \
		}                                                                                \
	} while (0)

#define MAX_SQL 64
#define BUFFER_BYTES 8192

static char g_dir[256];
static char g_db_path[300];

static long long tid(void) { return (long long)syscall(SYS_gettid); }

static void exec_ok(sqlite3 *db, const char *sql) {
	char *err = NULL;
	int rc = sqlite3_exec(db, sql, NULL, NULL, &err);
	if (rc != SQLITE_OK) fprintf(stderr, "exec(%s): %s\n", sql, err ? err : "?");
	sqlite3_free(err);
	CHECK_EQ(rc, SQLITE_OK);
}

static sqlite3 *open_app(const char *path) {
	sqlite3 *db = NULL;
	int rc = sqlite3_open(path, &db);
	CHECK_EQ(rc, SQLITE_OK);
	return db;
}

// Events

// The largest row data a test records (sqlitedbg_set_row_capture's max_row_bytes in the row tests).
#define MAX_ROW_DATA 1024

typedef struct ev {
	uint32_t kind, flags;
	uint64_t seq, conn;
	int64_t tid, time_ns, duration_ns, rows, changes;
	uint64_t exec_id;
	uint32_t scans, sorts, auto_rows, vm;
	char sql[MAX_ROW_DATA + 8];  // SQL text, or a row's data for SQLITEDBG_EVENT_ROW
	uint32_t data_bytes;
} ev;

typedef struct batch {
	ev *events;
	size_t count;
	uint64_t next, dropped;
	int reset;
} batch;

static void batch_free(batch *b) { free(b->events); }

// Reads everything after `after`, checking the layout of each record on the way.
static void read_all(uint64_t after, batch *b) {
	size_t cap = 1 << 20;
	unsigned char *buf = malloc(cap);
	sqlitedbg_read_result r;
	sqlitedbg_read_events(after, buf, cap, &r);
	CHECK_EQ(r.bytes % 8, 0);
	b->events = calloc(r.count + 1, sizeof(ev));
	b->count = r.count;
	b->next = r.next;
	b->dropped = r.dropped;
	b->reset = r.reset;
	size_t off = 0;
	uint64_t prev = r.reset ? 0 : after;
	for (size_t i = 0; i < r.count; i++) {
		const sqlitedbg_event_record *rec = (const sqlitedbg_event_record *)(void *)(buf + off);
		CHECK(rec->record_bytes >= sizeof *rec);
		CHECK_EQ(rec->record_bytes % 8, 0);
		CHECK(rec->data_bytes <= (rec->kind == SQLITEDBG_EVENT_ROW ? MAX_ROW_DATA : MAX_SQL));
		CHECK(rec->record_bytes >= sizeof *rec + rec->data_bytes);
		CHECK(rec->seq > prev);
		// rows and changes are -1 where they do not apply
		if (rec->kind != SQLITEDBG_EVENT_PROFILE && rec->kind != SQLITEDBG_EVENT_ROW) CHECK_EQ(rec->rows, -1);
		if (rec->kind != SQLITEDBG_EVENT_PROFILE) CHECK_EQ(rec->changes, -1);
		if (rec->kind != SQLITEDBG_EVENT_PROFILE || rec->rows == -1) {
			CHECK_EQ(rec->full_scan_steps, SQLITEDBG_COUNTER_UNKNOWN);
			CHECK_EQ(rec->sorts, SQLITEDBG_COUNTER_UNKNOWN);
			CHECK_EQ(rec->auto_index_rows, SQLITEDBG_COUNTER_UNKNOWN);
			CHECK_EQ(rec->vm_steps, SQLITEDBG_COUNTER_UNKNOWN);
		}
		prev = rec->seq;
		ev *e = &b->events[i];
		e->kind = rec->kind;
		e->flags = rec->flags;
		e->seq = rec->seq;
		e->conn = rec->connection_id;
		e->tid = rec->thread_id;
		e->time_ns = rec->time_ns;
		e->duration_ns = rec->duration_ns;
		e->rows = rec->rows;
		e->changes = rec->changes;
		e->exec_id = rec->execution_id;
		e->scans = rec->full_scan_steps;
		e->sorts = rec->sorts;
		e->auto_rows = rec->auto_index_rows;
		e->vm = rec->vm_steps;
		e->data_bytes = rec->data_bytes;
		memcpy(e->sql, (const char *)buf + off + sizeof *rec, rec->data_bytes);
		e->sql[rec->data_bytes] = 0;
		off += rec->record_bytes;
	}
	CHECK_EQ(off, r.bytes);
	free(buf);
}

static uint64_t cursor_now(void) {
	batch b;
	read_all(0, &b);
	uint64_t n = b.next;
	batch_free(&b);
	return n;
}

static int utf8_valid(const char *s, size_t n) {
	size_t i = 0;
	while (i < n) {
		unsigned char c = (unsigned char)s[i];
		size_t len = c < 0x80 ? 1 : (c >> 5) == 6 ? 2 : (c >> 4) == 14 ? 3 : (c >> 3) == 30 ? 4 : 0;
		if (!len || i + len > n) return 0;
		for (size_t k = 1; k < len; k++)
			if (((unsigned char)s[i + k] & 0xC0) != 0x80) return 0;
		i += len;
	}
	return 1;
}

// Connections

typedef struct listing {
	sqlitedbg_connection c[64];
	char path[64][300];
	size_t n;
} listing;

static void list_cb(void *context, const sqlitedbg_connection *c) {
	listing *l = context;
	if (l->n < 64) {
		l->c[l->n] = *c;
		snprintf(l->path[l->n], sizeof l->path[l->n], "%s", c->path);
		l->c[l->n].path = l->path[l->n];
	}
	l->n++;
}

static size_t list_conns(listing *l) {
	l->n = 0;
	return sqlitedbg_each_connection(list_cb, l);
}

static const sqlitedbg_connection *find_conn(const listing *l, uint64_t id) {
	for (size_t i = 0; i < l->n && i < 64; i++)
		if (l->c[i].id == id) return &l->c[i];
	return NULL;
}

static uint64_t conn_id_of(sqlite3 *db) {
	sqlite3_stmt *st;
	uint64_t id = 0;
	CHECK_EQ(sqlite3_prepare_v2(db, "SELECT sqlitedbg_connection_id()", -1, &st, NULL), SQLITE_OK);
	if (sqlite3_step(st) == SQLITE_ROW) id = (uint64_t)sqlite3_column_int64(st, 0);
	sqlite3_finalize(st);
	return id;
}

// Tests

extern int sqlitedbg_test_fail_init;  // sqlitedbg.c, built with SQLITEDBG_TEST
extern uint32_t sqlitedbg_test_max_row_bytes(void);  // likewise

static sqlitedbg_config g_config = {BUFFER_BYTES, MAX_SQL};
static sqlite3 *g_main;

static void step_to_done(sqlite3_stmt *st) {
	while (sqlite3_step(st) == SQLITE_ROW) {
	}
}

static void test_install(void) {
	sqlite3 *srv = NULL;
	CHECK_EQ(sqlitedbg_open_server(g_db_path, 0, &srv), SQLITE_MISUSE);
	CHECK(srv == NULL);
	CHECK_EQ(sqlitedbg_install(sqlite3_auto_extension, &g_config), SQLITE_OK);
	sqlitedbg_config other = {1 << 20, 1000};
	CHECK_EQ(sqlitedbg_install(sqlite3_auto_extension, &other), SQLITE_OK);
	CHECK_EQ(sqlitedbg_install(NULL, NULL), SQLITE_MISUSE);
	// still no app connection: the extension has no SQLite API to call
	CHECK_EQ(sqlitedbg_open_server(g_db_path, 0, &srv), SQLITE_MISUSE);

	listing l;
	CHECK_EQ(list_conns(&l), 0);
	g_main = open_app(g_db_path);
	// a second install registered the entry point once: one connection, one listing, one id
	CHECK_EQ(list_conns(&l), 1);
	CHECK_EQ(l.c[0].id, 1);
	CHECK(strcmp(l.c[0].path, g_db_path) == 0 || strstr(l.c[0].path, "app.db") != NULL);
	CHECK_EQ(l.c[0].read_only, 0);
	CHECK_EQ(l.c[0].closing, 0);
	CHECK_EQ(l.c[0].open_thread_id, tid());
	CHECK(l.c[0].opened_at_ns > 0);
	CHECK_EQ(conn_id_of(g_main), 1);
	// the second config was ignored: the 64-byte limit still applies
	uint64_t cur = cursor_now();
	char sql[200];
	snprintf(sql, sizeof sql, "SELECT '%0100d'", 0);
	exec_ok(g_main, sql);
	batch b;
	read_all(cur, &b);
	CHECK_EQ(b.count, 2);
	CHECK(b.events[0].flags & SQLITEDBG_EVENT_TRUNCATED);
	CHECK_EQ(b.events[0].data_bytes, MAX_SQL);
	batch_free(&b);
}

static void test_events(void) {
	exec_ok(g_main, "CREATE TABLE t(a)");
	exec_ok(g_main, "CREATE TABLE log(a)");
	exec_ok(g_main, "CREATE TRIGGER trg AFTER INSERT ON t BEGIN INSERT INTO log VALUES(new.a); END");
	uint64_t cur = cursor_now();

	sqlite3_stmt *st;
	CHECK_EQ(sqlite3_prepare_v2(g_main, "INSERT INTO t VALUES(?)", -1, &st, NULL), SQLITE_OK);
	sqlite3_bind_int(st, 1, 42);
	CHECK_EQ(sqlite3_step(st), SQLITE_DONE);
	sqlite3_finalize(st);

	batch b;
	read_all(cur, &b);
	// the insert, the trigger it fires (its header, then its one step), then the insert's profile
	CHECK_EQ(b.count, 4);
	CHECK_EQ(b.events[0].kind, SQLITEDBG_EVENT_STATEMENT);
	CHECK(strcmp(b.events[0].sql, "INSERT INTO t VALUES(?)") == 0);
	CHECK_EQ(b.events[0].duration_ns, -1);
	CHECK_EQ(b.events[0].flags, 0);
	CHECK_EQ(b.events[1].kind, SQLITEDBG_EVENT_STATEMENT);
	CHECK(strcmp(b.events[1].sql, "-- TRIGGER trg") == 0);
	CHECK_EQ(b.events[2].kind, SQLITEDBG_EVENT_STATEMENT);
	CHECK(strcmp(b.events[2].sql, "-- INSERT INTO log VALUES(new.a)") == 0);
	CHECK_EQ(b.events[3].kind, SQLITEDBG_EVENT_PROFILE);
	CHECK(strcmp(b.events[3].sql, "INSERT INTO t VALUES(?)") == 0);
	CHECK(b.events[3].duration_ns >= 0);
	// no rows; one row changed by the insert itself, not counting the trigger's
	CHECK_EQ(b.events[3].rows, 0);
	CHECK_EQ(b.events[3].changes, 1);
	for (size_t i = 0; i < b.count; i++) {
		CHECK_EQ(b.events[i].conn, 1);
		CHECK_EQ(b.events[i].tid, tid());
		CHECK_EQ(b.events[i].seq, cur + 1 + i);
		CHECK(b.events[i].time_ns > 0);
	}
	CHECK_EQ(b.next, cur + 4);
	CHECK_EQ(b.dropped, 0);
	batch_free(&b);

	// nothing new: the cursor stays
	read_all(cur + 4, &b);
	CHECK_EQ(b.count, 0);
	CHECK_EQ(b.next, cur + 4);
	batch_free(&b);

	// one buffer too small for a record returns none and does not split one
	sqlitedbg_read_result r;
	char tiny[8];
	sqlitedbg_read_events(cur, tiny, sizeof tiny, &r);
	CHECK_EQ(r.count, 0);
	CHECK_EQ(r.bytes, 0);
	CHECK_EQ(r.next, cur);
}

static void test_expanded(void) {
	sqlite3_stmt *st;
	uint64_t cur = cursor_now();
	sqlitedbg_set_client_connected(1);
	CHECK_EQ(sqlite3_prepare_v2(g_main, "INSERT INTO t VALUES(?)", -1, &st, NULL), SQLITE_OK);
	sqlite3_bind_int(st, 1, 7);
	CHECK_EQ(sqlite3_step(st), SQLITE_DONE);
	sqlite3_finalize(st);
	sqlitedbg_set_client_connected(0);
	batch b;
	read_all(cur, &b);
	CHECK_EQ(b.count, 4);
	CHECK(strcmp(b.events[0].sql, "INSERT INTO t VALUES(7)") == 0);
	CHECK(b.events[0].flags & SQLITEDBG_EVENT_EXPANDED);
	// a trigger's text is not expanded: P is the outer statement
	CHECK(strncmp(b.events[1].sql, "--", 2) == 0);
	CHECK(strncmp(b.events[2].sql, "--", 2) == 0);
	CHECK_EQ(b.events[1].flags & SQLITEDBG_EVENT_EXPANDED, 0);
	CHECK_EQ(b.events[2].flags & SQLITEDBG_EVENT_EXPANDED, 0);
	CHECK(strcmp(b.events[3].sql, "INSERT INTO t VALUES(7)") == 0);
	CHECK(b.events[3].flags & SQLITEDBG_EVENT_EXPANDED);
	batch_free(&b);

	// app SQL that starts with a comment is not a trigger: it is expanded like any other
	cur = cursor_now();
	sqlitedbg_set_client_connected(1);
	CHECK_EQ(sqlite3_prepare_v2(g_main, "-- note\nINSERT INTO t VALUES(?)", -1, &st, NULL), SQLITE_OK);
	sqlite3_bind_int(st, 1, 9);
	CHECK_EQ(sqlite3_step(st), SQLITE_DONE);
	sqlite3_finalize(st);
	sqlitedbg_set_client_connected(0);
	read_all(cur, &b);
	CHECK(b.count >= 2);
	CHECK(strstr(b.events[0].sql, "INSERT INTO t VALUES(9)") != NULL);
	CHECK(b.events[0].flags & SQLITEDBG_EVENT_EXPANDED);
	batch_free(&b);

	// after the client leaves, the bound value is not written in again
	cur = cursor_now();
	CHECK_EQ(sqlite3_prepare_v2(g_main, "INSERT INTO t VALUES(?)", -1, &st, NULL), SQLITE_OK);
	sqlite3_bind_int(st, 1, 8);
	CHECK_EQ(sqlite3_step(st), SQLITE_DONE);
	sqlite3_finalize(st);
	read_all(cur, &b);
	CHECK(strcmp(b.events[0].sql, "INSERT INTO t VALUES(?)") == 0);
	CHECK_EQ(b.events[0].flags, 0);
	batch_free(&b);

	// A long bound value does not outgrow the limit: expansion is cut like any other text
	char big[300];
	memset(big, 'x', sizeof big - 1);
	big[sizeof big - 1] = 0;
	cur = cursor_now();
	sqlitedbg_set_client_connected(1);
	CHECK_EQ(sqlite3_prepare_v2(g_main, "INSERT INTO t VALUES(?)", -1, &st, NULL), SQLITE_OK);
	sqlite3_bind_text(st, 1, big, -1, SQLITE_STATIC);
	CHECK_EQ(sqlite3_step(st), SQLITE_DONE);
	sqlite3_finalize(st);
	sqlitedbg_set_client_connected(0);
	read_all(cur, &b);
	CHECK(b.events[0].flags & SQLITEDBG_EVENT_EXPANDED);
	CHECK(b.events[0].flags & SQLITEDBG_EVENT_TRUNCATED);
	CHECK_EQ(b.events[0].data_bytes, MAX_SQL);
	batch_free(&b);
}

static void test_truncation(void) {
	char sql[256];
	batch b;
	uint64_t cur;

	// "SELECT '" is 8 bytes; each euro sign is 3, so byte 64 is the third byte of one
	// that starts at 62: the cut must fall back to 62
	size_t n = (size_t)snprintf(sql, sizeof sql, "SELECT '");
	for (int i = 0; i < 25; i++) n += (size_t)snprintf(sql + n, sizeof sql - n, "\xE2\x82\xAC");
	snprintf(sql + n, sizeof sql - n, "'");
	cur = cursor_now();
	exec_ok(g_main, sql);
	read_all(cur, &b);
	CHECK_EQ(b.count, 2);
	for (int i = 0; i < 2; i++) {
		CHECK_EQ(b.events[i].data_bytes, 62);
		CHECK(b.events[i].flags & SQLITEDBG_EVENT_TRUNCATED);
		CHECK(utf8_valid(b.events[i].sql, b.events[i].data_bytes));
	}
	batch_free(&b);

	// a 4-byte character straddling the limit: 11 bytes of prefix, then 4-byte characters,
	// so byte 64 is the second byte of one that starts at 63
	n = (size_t)snprintf(sql, sizeof sql, "SELECT 1 /*");
	for (int i = 0; i < 20; i++) n += (size_t)snprintf(sql + n, sizeof sql - n, "\xF0\x9F\x98\x80");
	snprintf(sql + n, sizeof sql - n, "*/");
	cur = cursor_now();
	exec_ok(g_main, sql);
	read_all(cur, &b);
	CHECK_EQ(b.count, 2);
	CHECK_EQ(b.events[0].data_bytes, 63);
	CHECK(utf8_valid(b.events[0].sql, b.events[0].data_bytes));
	batch_free(&b);

	// exactly at the limit is whole, one byte over is cut
	for (int over = 0; over < 2; over++) {
		memset(sql, 0, sizeof sql);
		n = (size_t)snprintf(sql, sizeof sql, "SELECT 1 /*");
		while (n < (size_t)(MAX_SQL - 2 + over)) sql[n++] = 'x';
		sql[n++] = '*';
		sql[n++] = '/';
		sql[n] = 0;
		CHECK_EQ(strlen(sql), MAX_SQL + over);
		cur = cursor_now();
		exec_ok(g_main, sql);
		read_all(cur, &b);
		CHECK_EQ(b.events[0].data_bytes, MAX_SQL);
		CHECK_EQ((b.events[0].flags & SQLITEDBG_EVENT_TRUNCATED) != 0, over);
		batch_free(&b);
	}
}

// Rows and changes (ADFA-7296)

typedef struct rv {
	int type, cut;
	uint32_t stored, full;
	const unsigned char *p;
} rv;

// Parses a ROW event's data into at most max values; checks it is exactly as long as data_bytes.
// Returns the values kept, or -1 if the data is malformed.
static int parse_row(const ev *e, uint32_t *columns, rv *vals, int max) {
	const unsigned char *d = (const unsigned char *)e->sql;
	size_t n = e->data_bytes, off = sizeof(sqlitedbg_row_header);
	if (n < off) return -1;
	sqlitedbg_row_header h;
	memcpy(&h, d, sizeof h);
	*columns = h.columns;
	if (h.kept > h.columns || (int)h.kept > max) return -1;
	for (uint32_t i = 0; i < h.kept; i++) {
		sqlitedbg_row_value v;
		if (n - off < sizeof v) return -1;
		memcpy(&v, d + off, sizeof v);
		off += sizeof v;
		if (v.stored_bytes > n - off || v.stored_bytes > v.full_bytes || v.reserved != 0 || v.cut != (v.stored_bytes < v.full_bytes)) return -1;
		vals[i] = (rv){v.type, v.cut, v.stored_bytes, v.full_bytes, d + off};
		off += v.stored_bytes;
	}
	return off == n ? (int)h.kept : -1;
}

static int64_t rv_int(const rv *v) {
	int64_t x = 0;
	if (v->stored == 8) memcpy(&x, v->p, 8);
	return x;
}

static double rv_double(const rv *v) {
	double x = 0;
	if (v->stored == 8) memcpy(&x, v->p, 8);
	return x;
}

// The last event of `kind` whose SQL is `sql`, or NULL.
static const ev *find_event(const batch *b, uint32_t kind, const char *sql) {
	for (size_t i = b->count; i-- > 0;)
		if (b->events[i].kind == kind && strcmp(b->events[i].sql, sql) == 0) return &b->events[i];
	return NULL;
}

static size_t count_kind(const batch *b, uint32_t kind) {
	size_t n = 0;
	for (size_t i = 0; i < b->count; i++) n += b->events[i].kind == kind;
	return n;
}

// The n-th (from 0) event of `kind` whose SQL is `sql`, or NULL.
static const ev *nth_event(const batch *b, uint32_t kind, const char *sql, size_t n) {
	for (size_t i = 0; i < b->count; i++)
		if (b->events[i].kind == kind && strcmp(b->events[i].sql, sql) == 0 && n-- == 0) return &b->events[i];
	return NULL;
}

// For statements that ran one after another (no nesting, no trigger): each STATEMENT's execution id
// is its own seq, and each PROFILE and ROW carries that of the STATEMENT before it. Returns the
// number of STATEMENTs.
static size_t check_runs(const batch *b) {
	uint64_t run = 0;
	size_t n = 0;
	for (size_t i = 0; i < b->count; i++) {
		const ev *e = &b->events[i];
		if (e->kind == SQLITEDBG_EVENT_STATEMENT) {
			CHECK_EQ(e->exec_id, e->seq);
			run = e->seq;
			n++;
		} else if (e->kind == SQLITEDBG_EVENT_PROFILE || e->kind == SQLITEDBG_EVENT_ROW) {
			CHECK_EQ(e->exec_id, run);
		}
	}
	return n;
}

static void test_rows(void) {
	exec_ok(g_main, "CREATE TABLE r(i INTEGER, f REAL, s TEXT, b BLOB, n)");
	// row 2's text is 20 two-byte characters (40 bytes) and its blob 40 bytes, both over the 15-byte
	// value limit below; 15 falls inside a character, so the text is cut to 14, and the blob is not
	// read at all: only its size is kept (test_blob_over_limit)
	char long_text[64] = "";
	for (int k = 0; k < 20; k++) strcat(long_text, "\xC3\xA9");
	char sql[256];
	exec_ok(g_main, "INSERT INTO r VALUES(1, 1.5, 'one', x'0102', NULL)");
	snprintf(sql, sizeof sql, "INSERT INTO r VALUES(2, 2.5, '%s', zeroblob(40), NULL)", long_text);
	exec_ok(g_main, sql);
	exec_ok(g_main, "INSERT INTO r VALUES(3, 3.5, 'three', x'03', NULL)");
	exec_ok(g_main, "INSERT INTO r VALUES(4, 4.5, 'four', x'04', NULL)");
	exec_ok(g_main, "INSERT INTO r VALUES(5, 5.5, 'five', x'05', NULL)");

	sqlitedbg_set_row_capture(3, 15, MAX_ROW_DATA);
	sqlitedbg_set_client_connected(1);
	uint64_t cur = cursor_now();
	sqlite3_stmt *st;
	CHECK_EQ(sqlite3_prepare_v2(g_main, "SELECT i, f, s, b, n FROM r ORDER BY i", -1, &st, NULL), SQLITE_OK);
	int steps = 0;
	while (sqlite3_step(st) == SQLITE_ROW) {
		steps++;
		// the app sees its own types and values: the extension read each column with its own accessor
		CHECK_EQ(sqlite3_column_type(st, 0), SQLITE_INTEGER);
		CHECK_EQ(sqlite3_column_type(st, 1), SQLITE_FLOAT);
		CHECK_EQ(sqlite3_column_type(st, 2), SQLITE_TEXT);
		CHECK_EQ(sqlite3_column_type(st, 3), SQLITE_BLOB);
		CHECK_EQ(sqlite3_column_type(st, 4), SQLITE_NULL);
		CHECK_EQ(sqlite3_column_int64(st, 0), steps);
		CHECK(sqlite3_column_double(st, 1) == steps + 0.5);
	}
	sqlite3_finalize(st);
	sqlitedbg_set_client_connected(0);
	CHECK_EQ(steps, 5);

	batch b;
	read_all(cur, &b);
	// the statement, its first three rows, its profile; with any other count the indexes below would read
	// past the batch or parse a PROFILE as a row, so stop here
	CHECK_EQ(b.count, 5);
	if (b.count != 5) {
		batch_free(&b);
		return;
	}
	CHECK_EQ(b.events[0].kind, SQLITEDBG_EVENT_STATEMENT);
	for (int k = 1; k <= 3; k++) {
		const ev *e = &b.events[k];
		CHECK_EQ(e->kind, SQLITEDBG_EVENT_ROW);
		CHECK_EQ(e->rows, k);
		CHECK_EQ(e->changes, -1);
		CHECK_EQ(e->duration_ns, -1);
		CHECK_EQ(e->conn, 1);
		CHECK_EQ(e->tid, tid());
		uint32_t columns = 0;
		rv v[5];
		int parsed = parse_row(e, &columns, v, 5);
		CHECK_EQ(parsed, 5);
		if (parsed != 5) continue;  // the values below were not filled in
		CHECK_EQ(columns, 5);
		CHECK_EQ(v[0].type, SQLITE_INTEGER);
		CHECK_EQ(rv_int(&v[0]), k);
		CHECK_EQ(v[1].type, SQLITE_FLOAT);
		CHECK(rv_double(&v[1]) == k + 0.5);
		CHECK_EQ(v[2].type, SQLITE_TEXT);
		CHECK_EQ(v[3].type, SQLITE_BLOB);
		CHECK_EQ(v[4].type, SQLITE_NULL);
		CHECK_EQ(v[4].stored, 0);
		if (k == 2) {
			CHECK(e->flags & SQLITEDBG_EVENT_TRUNCATED);
			CHECK_EQ(v[2].full, 40);
			CHECK_EQ(v[2].stored, 14);
			CHECK_EQ(v[2].cut, 1);
			CHECK(utf8_valid((const char *)v[2].p, v[2].stored));
			CHECK(memcmp(v[2].p, long_text, 14) == 0);
			CHECK_EQ(v[3].full, 40);
			CHECK_EQ(v[3].stored, 0);
			CHECK_EQ(v[3].cut, 1);
		} else {
			CHECK_EQ(e->flags, 0);
			const char *want = k == 1 ? "one" : "three";
			CHECK_EQ(v[2].stored, strlen(want));
			CHECK(memcmp(v[2].p, want, strlen(want)) == 0);
			CHECK_EQ(v[3].cut, 0);
		}
	}
	CHECK(b.events[1].data_bytes >= 8 + 12 + 8 + 12 + 8 + 12 + 3 + 12 + 2 &&
	      memcmp(b.events[1].sql + 8 + 12 + 8 + 12 + 8 + 12 + 3 + 12, "\x01\x02", 2) == 0);
	const ev *prof = &b.events[4];
	CHECK_EQ(prof->kind, SQLITEDBG_EVENT_PROFILE);
	// all five rows counted, two left unrecorded by the limit; a read changes nothing
	CHECK_EQ(prof->rows, 5);
	CHECK(prof->flags & SQLITEDBG_EVENT_ROWS_CUT);
	CHECK_EQ(prof->changes, -1);
	batch_free(&b);

	// with no client, or with recording off, rows are counted but not recorded
	cur = cursor_now();
	exec_ok(g_main, "SELECT i FROM r");
	sqlitedbg_set_row_capture(0, 0, 0);
	sqlitedbg_set_client_connected(1);
	exec_ok(g_main, "SELECT i FROM r WHERE i < 3");
	sqlitedbg_set_client_connected(0);
	read_all(cur, &b);
	CHECK_EQ(count_kind(&b, SQLITEDBG_EVENT_ROW), 0);
	const ev *all = find_event(&b, SQLITEDBG_EVENT_PROFILE, "SELECT i FROM r");
	const ev *some = find_event(&b, SQLITEDBG_EVENT_PROFILE, "SELECT i FROM r WHERE i < 3");
	CHECK(all != NULL);
	CHECK(some != NULL);
	if (all) {
		CHECK_EQ(all->rows, 5);
		CHECK_EQ(all->flags, 0);
	}
	if (some) CHECK_EQ(some->rows, 2);
	batch_free(&b);
}

static void test_internal_rows(void) {
	// a CREATE TABLE runs SQLite's own nested statement that returns a row (the schema read); with
	// recording on, it is not recorded
	sqlitedbg_set_row_capture(10, 0, MAX_ROW_DATA);
	sqlitedbg_set_client_connected(1);
	uint64_t cur = cursor_now();
	exec_ok(g_main, "CREATE TABLE ri(a)");
	exec_ok(g_main, "CREATE INDEX rii ON ri(a)");
	sqlitedbg_set_client_connected(0);
	sqlitedbg_set_row_capture(0, 0, 0);
	batch b;
	read_all(cur, &b);
	CHECK_EQ(count_kind(&b, SQLITEDBG_EVENT_ROW), 0);
	const ev *e = find_event(&b, SQLITEDBG_EVENT_PROFILE, "CREATE TABLE ri(a)");
	CHECK(e != NULL);
	if (e) CHECK_EQ(e->rows, 0);
	batch_free(&b);
}

static void test_changes(void) {
	exec_ok(g_main, "CREATE TABLE c(a)");
	uint64_t cur = cursor_now();
	exec_ok(g_main, "INSERT INTO c SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3");
	exec_ok(g_main, "UPDATE c SET a = a + 1 WHERE a > 1");
	exec_ok(g_main, "DELETE FROM c WHERE a = 1");
	exec_ok(g_main, "SELECT a FROM c");
	// after the DELETE, sqlite3_changes64 still says 1: a CREATE TABLE does not set it
	exec_ok(g_main, "CREATE TABLE c2(a)");
	exec_ok(g_main, "UPDATE c SET a = a WHERE 0");
	// t's trigger inserts into log too: only the insert's own row counts
	exec_ok(g_main, "INSERT INTO t VALUES(5)");
	// a WITH ... INSERT is DML and keeps its count after a comment
	exec_ok(g_main, "/*c*/ WITH w(x) AS (VALUES(1),(2)) INSERT INTO c SELECT x FROM w");
	// a PRAGMA stepped once, a 3-row INSERT, then the PRAGMA finished: sqlite3_changes64 holds the
	// INSERT's 3 at the PRAGMA's PROFILE, which is not the PRAGMA's
	exec_ok(g_main, "BEGIN");
	sqlite3_stmt *pragma;
	CHECK_EQ(sqlite3_prepare_v2(g_main, "PRAGMA main.journal_mode", -1, &pragma, NULL), SQLITE_OK);
	CHECK_EQ(sqlite3_step(pragma), SQLITE_ROW);
	exec_ok(g_main, "INSERT INTO c VALUES(1),(2),(3)");
	while (sqlite3_step(pragma) == SQLITE_ROW) {
	}
	sqlite3_finalize(pragma);
	exec_ok(g_main, "COMMIT");
	batch b;
	read_all(cur, &b);
	const ev *pe = find_event(&b, SQLITEDBG_EVENT_PROFILE, "PRAGMA main.journal_mode");
	CHECK(pe != NULL);
	if (pe) CHECK_EQ(pe->changes, -1);
	struct {
		const char *sql;
		int64_t changes, rows;
	} want[] = {
	    {"INSERT INTO c SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3", 3, 0},
	    {"UPDATE c SET a = a + 1 WHERE a > 1", 2, 0},
	    {"DELETE FROM c WHERE a = 1", 1, 0},
	    {"SELECT a FROM c", -1, 2},
	    {"CREATE TABLE c2(a)", 0, 0},
	    {"UPDATE c SET a = a WHERE 0", 0, 0},
	    {"INSERT INTO t VALUES(5)", 1, 0},
	    {"/*c*/ WITH w(x) AS (VALUES(1),(2)) INSERT INTO c SELECT x FROM w", 2, 0},
	    {"INSERT INTO c VALUES(1),(2),(3)", 3, 0},
	};
	for (size_t i = 0; i < sizeof want / sizeof want[0]; i++) {
		const ev *e = find_event(&b, SQLITEDBG_EVENT_PROFILE, want[i].sql);
		CHECK(e != NULL);
		if (!e) continue;
		if (e->changes != want[i].changes) fprintf(stderr, "  changes of %s\n", want[i].sql);
		CHECK_EQ(e->changes, want[i].changes);
		CHECK_EQ(e->rows, want[i].rows);
	}
	batch_free(&b);
}

// The PROFILE counters (ADFA-7867) are one run's, not the sum SQLite keeps over a statement's runs.
static void test_counters(void) {
	exec_ok(g_main, "CREATE TABLE k1(a, b); CREATE TABLE k2(a, b)");
	exec_ok(g_main, "WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 50) "
	                "INSERT INTO k1 SELECT i, i FROM n");
	exec_ok(g_main, "INSERT INTO k2 SELECT * FROM k1");
	uint64_t cur = cursor_now();
	batch b;
	exec_ok(g_main, "SELECT b FROM k1 WHERE a = 7");
	exec_ok(g_main, "SELECT b FROM k1 ORDER BY b DESC LIMIT 1");
	exec_ok(g_main, "SELECT k1.b FROM k1, k2 WHERE k1.a = k2.a");
	exec_ok(g_main, "SELECT count(*) FROM k1");
	exec_ok(g_main, "CREATE INDEX k1a ON k1(a)");
	exec_ok(g_main, "SELECT b FROM k1 WHERE a = 7 /* indexed */");
	read_all(cur, &b);
	const ev *scan = find_event(&b, SQLITEDBG_EVENT_PROFILE, "SELECT b FROM k1 WHERE a = 7");
	const ev *sort = find_event(&b, SQLITEDBG_EVENT_PROFILE, "SELECT b FROM k1 ORDER BY b DESC LIMIT 1");
	const ev *join = find_event(&b, SQLITEDBG_EVENT_PROFILE, "SELECT k1.b FROM k1, k2 WHERE k1.a = k2.a");
	const ev *indexed = find_event(&b, SQLITEDBG_EVENT_PROFILE, "SELECT b FROM k1 WHERE a = 7 /* indexed */");
	const ev *count = find_event(&b, SQLITEDBG_EVENT_PROFILE, "SELECT count(*) FROM k1");
	CHECK(scan && sort && join && indexed && count);
	if (count) CHECK_EQ(count->scans, 0);  // one instruction counts the table: said in get_events' description
	if (scan && sort && join && indexed) {
		CHECK_EQ(scan->scans, 49);
		CHECK_EQ(scan->sorts, 0);
		CHECK_EQ(scan->auto_rows, 0);
		CHECK_EQ(sort->sorts, 1);
		CHECK_EQ(join->auto_rows, 49);  // of 50: SQLite counts the steps between rows, as in a scan
		CHECK_EQ(indexed->scans, 0);
		CHECK(indexed->vm > 0 && indexed->vm < scan->vm);
	}
	batch_free(&b);

	// one prepared statement run three times, the last run abandoned after its first row
	const char *sql = "SELECT b FROM k2 WHERE b > 0";
	sqlite3_stmt *st;
	CHECK_EQ(sqlite3_prepare_v2(g_main, sql, -1, &st, NULL), SQLITE_OK);
	cur = cursor_now();
	step_to_done(st);
	sqlite3_reset(st);
	step_to_done(st);
	sqlite3_reset(st);
	CHECK_EQ(sqlite3_step(st), SQLITE_ROW);
	sqlite3_reset(st);
	// the app zeroes the counts in the middle of a run: unknown, not a huge number
	CHECK_EQ(sqlite3_step(st), SQLITE_ROW);
	sqlite3_stmt_status(st, SQLITE_STMTSTATUS_FULLSCAN_STEP, 1);
	sqlite3_stmt_status(st, SQLITE_STMTSTATUS_VM_STEP, 1);
	sqlite3_reset(st);
	sqlite3_finalize(st);
	read_all(cur, &b);
	const ev *run[4];
	for (size_t i = 0; i < 4; i++) CHECK((run[i] = nth_event(&b, SQLITEDBG_EVENT_PROFILE, sql, i)) != NULL);
	if (run[0] && run[1] && run[2] && run[3]) {
		CHECK_EQ(run[0]->scans, 49);
		CHECK_EQ(run[1]->scans, 49);
		CHECK_EQ(run[1]->vm, run[0]->vm);
		CHECK_EQ(run[2]->scans, 0);
		CHECK(run[2]->vm > 0 && run[2]->vm < run[0]->vm);
		CHECK_EQ(run[3]->scans, SQLITEDBG_COUNTER_UNKNOWN);
		CHECK_EQ(run[3]->vm, SQLITEDBG_COUNTER_UNKNOWN);
		CHECK_EQ(run[3]->sorts, 0);
	}
	batch_free(&b);
	exec_ok(g_main, "DROP TABLE k1; DROP TABLE k2");
}

// The first value of a ROW event, as an int (INTEGER) or its first byte (TEXT).
static int64_t first_value(const ev *e, int *type) {
	uint32_t columns;
	rv v[2];
	*type = 0;
	if (parse_row(e, &columns, v, 2) < 1) return -1;
	*type = v[0].type;
	return v[0].type == SQLITE_INTEGER ? rv_int(&v[0]) : v[0].stored ? v[0].p[0] : -1;
}

static void test_interleaved_rows(void) {
	// two statements stepped in turn on one connection keep their own row numbers
	sqlitedbg_set_row_capture(10, 0, MAX_ROW_DATA);
	sqlitedbg_set_client_connected(1);
	uint64_t cur = cursor_now();
	sqlite3_stmt *a, *s;
	CHECK_EQ(sqlite3_prepare_v2(g_main, "SELECT 10 UNION ALL SELECT 20", -1, &a, NULL), SQLITE_OK);
	CHECK_EQ(sqlite3_prepare_v2(g_main, "SELECT 'x' UNION ALL SELECT 'y' UNION ALL SELECT 'z'", -1, &s, NULL),
	         SQLITE_OK);
	CHECK_EQ(sqlite3_step(a), SQLITE_ROW);
	CHECK_EQ(sqlite3_step(s), SQLITE_ROW);
	CHECK_EQ(sqlite3_step(a), SQLITE_ROW);
	CHECK_EQ(sqlite3_step(s), SQLITE_ROW);
	CHECK_EQ(sqlite3_step(s), SQLITE_ROW);
	sqlite3_finalize(a);
	sqlite3_finalize(s);
	sqlitedbg_set_client_connected(0);
	sqlitedbg_set_row_capture(0, 0, 0);
	batch b;
	read_all(cur, &b);
	int64_t want_rows[] = {1, 1, 2, 2, 3};
	int64_t want_first[] = {10, 'x', 20, 'y', 'z'};
	// the execution id tells which statement a row belongs to: a, s, a, s, s
	const ev *sa = find_event(&b, SQLITEDBG_EVENT_STATEMENT, "SELECT 10 UNION ALL SELECT 20");
	const ev *ss = find_event(&b, SQLITEDBG_EVENT_STATEMENT, "SELECT 'x' UNION ALL SELECT 'y' UNION ALL SELECT 'z'");
	CHECK(sa != NULL && ss != NULL);
	CHECK_EQ(b.dropped, 0);
	if (sa && ss) CHECK(sa->seq != ss->seq);
	size_t k = 0;
	for (size_t i = 0; i < b.count; i++) {
		if (b.events[i].kind != SQLITEDBG_EVENT_ROW) continue;
		int type;
		int64_t first = first_value(&b.events[i], &type);
		if (k < 5) {
			CHECK_EQ(b.events[i].rows, want_rows[k]);
			CHECK_EQ(first, want_first[k]);
			CHECK_EQ(type, k == 0 || k == 2 ? SQLITE_INTEGER : SQLITE_TEXT);
			if (sa && ss) CHECK_EQ(b.events[i].exec_id, (k == 0 || k == 2 ? sa : ss)->seq);
		}
		k++;
	}
	CHECK_EQ(k, 5);
	const ev *pa = find_event(&b, SQLITEDBG_EVENT_PROFILE, "SELECT 10 UNION ALL SELECT 20");
	const ev *ps = find_event(&b, SQLITEDBG_EVENT_PROFILE, "SELECT 'x' UNION ALL SELECT 'y' UNION ALL SELECT 'z'");
	CHECK(pa != NULL);
	CHECK(ps != NULL);
	if (pa) CHECK_EQ(pa->rows, 2);
	if (ps) CHECK_EQ(ps->rows, 3);
	if (pa && sa) CHECK_EQ(pa->exec_id, sa->seq);
	if (ps && ss) CHECK_EQ(ps->exec_id, ss->seq);
	batch_free(&b);

	// one statement more than there are slots, each started in turn: the oldest loses its slot, so its
	// later rows go unrecorded and its profile has no counts
	enum { N = SQLITEDBG_STATEMENT_SLOTS + 1 };
	sqlite3_stmt *st[N];
	char sql[64];
	sqlitedbg_set_row_capture(10, 0, MAX_ROW_DATA);
	sqlitedbg_set_client_connected(1);
	cur = cursor_now();
	for (int i = 0; i < N; i++) {
		snprintf(sql, sizeof sql, "SELECT %d UNION ALL SELECT %d", i, i);
		CHECK_EQ(sqlite3_prepare_v2(g_main, sql, -1, &st[i], NULL), SQLITE_OK);
		CHECK_EQ(sqlite3_step(st[i]), SQLITE_ROW);
	}
	CHECK_EQ(sqlite3_step(st[0]), SQLITE_ROW);
	CHECK_EQ(sqlite3_step(st[1]), SQLITE_ROW);
	for (int i = 0; i < N; i++) sqlite3_finalize(st[i]);
	sqlitedbg_set_client_connected(0);
	sqlitedbg_set_row_capture(0, 0, 0);
	read_all(cur, &b);
	// one row each, plus statement 1's second row; statement 0's first row was recorded before its slot
	// was evicted, and its second row found no slot and was not recorded
	CHECK_EQ(count_kind(&b, SQLITEDBG_EVENT_ROW), N + 1);
	const ev *p0 = find_event(&b, SQLITEDBG_EVENT_PROFILE, "SELECT 0 UNION ALL SELECT 0");
	const ev *p1 = find_event(&b, SQLITEDBG_EVENT_PROFILE, "SELECT 1 UNION ALL SELECT 1");
	CHECK(p0 && p1);
	if (p0) CHECK_EQ(p0->rows, -1);
	if (p0) CHECK_EQ(p0->changes, -1);
	if (p1) CHECK_EQ(p1->rows, 2);
	// the evicted statement keeps its id on its STATEMENT and on the ROW recorded before the eviction; its
	// later rows are not recorded, and its PROFILE says none
	const ev *s0 = find_event(&b, SQLITEDBG_EVENT_STATEMENT, "SELECT 0 UNION ALL SELECT 0");
	const ev *s1 = find_event(&b, SQLITEDBG_EVENT_STATEMENT, "SELECT 1 UNION ALL SELECT 1");
	CHECK(s0 && s1);
	CHECK_EQ(b.dropped, 0);
	if (s0) CHECK_EQ(s0->exec_id, s0->seq);
	size_t s0_rows = 0;
	for (size_t i = 0; s0 && i < b.count; i++)
		if (b.events[i].kind == SQLITEDBG_EVENT_ROW && b.events[i].exec_id == s0->seq) s0_rows++;
	CHECK_EQ(s0_rows, 1);
	if (p0) CHECK_EQ(p0->exec_id, 0);
	if (s1 && p1) CHECK_EQ(p1->exec_id, s1->seq);
	batch_free(&b);
}

static void test_row_limits(void) {
	// the row's data stops at max_row_bytes: the header (8) and one INTEGER (12 + 8) fit in 40, a
	// second INTEGER does not
	sqlitedbg_set_row_capture(10, 0, 40);
	sqlitedbg_set_client_connected(1);
	uint64_t cur = cursor_now();
	exec_ok(g_main, "SELECT 1, 2");
	// a value limit of 1 cuts a two-byte character to nothing, which is still a whole value, and keeps
	// only the size of a two-byte BLOB, which is not read (test_blob_over_limit)
	sqlitedbg_set_row_capture(10, 1, MAX_ROW_DATA);
	exec_ok(g_main, "SELECT '\xC3\xA9', x'0a0b'");
	sqlitedbg_set_client_connected(0);
	sqlitedbg_set_row_capture(0, 0, 0);
	batch b;
	read_all(cur, &b);
	CHECK_EQ(count_kind(&b, SQLITEDBG_EVENT_ROW), 2);
	const ev *wide = NULL, *cut = NULL;
	for (size_t i = 0; i < b.count; i++) {
		if (b.events[i].kind != SQLITEDBG_EVENT_ROW) continue;
		if (!wide) wide = &b.events[i];
		else cut = &b.events[i];
	}
	uint32_t columns;
	rv v[2];
	if (wide) {
		int parsed = parse_row(wide, &columns, v, 2);
		CHECK_EQ(parsed, 1);
		CHECK(wide->flags & SQLITEDBG_EVENT_TRUNCATED);
		CHECK(wide->data_bytes <= 40);
		if (parsed == 1) {  // otherwise v was not filled in
			CHECK_EQ(columns, 2);
			CHECK_EQ(rv_int(&v[0]), 1);
		}
	}
	if (cut) {
		int parsed = parse_row(cut, &columns, v, 2);
		CHECK_EQ(parsed, 2);
		CHECK(cut->flags & SQLITEDBG_EVENT_TRUNCATED);
		if (parsed == 2) {
			CHECK_EQ(v[0].type, SQLITE_TEXT);
			CHECK_EQ(v[0].stored, 0);
			CHECK_EQ(v[0].full, 2);
			CHECK_EQ(v[1].type, SQLITE_BLOB);
			CHECK_EQ(v[1].stored, 0);
			CHECK_EQ(v[1].full, 2);
			CHECK_EQ(v[1].cut, 1);
		}
	}
	CHECK(wide && cut);
	batch_free(&b);
	// a row limit above SQLITEDBG_MAX_ROW_BYTES is lowered to it, so no row record outgrows a reader's batch
	sqlitedbg_set_row_capture(1, 0, UINT32_MAX);
	CHECK_EQ(sqlitedbg_test_max_row_bytes(), SQLITEDBG_MAX_ROW_BYTES);
	sqlitedbg_set_row_capture(1, 0, 1000);
	CHECK_EQ(sqlitedbg_test_max_row_bytes(), 1000);
	sqlitedbg_set_row_capture(0, 0, 0);
	CHECK_EQ(sqlitedbg_test_max_row_bytes(), 4096);
}

// Peak resident set size in KiB.
static long peak_rss_kb(void) {
	struct rusage u;
	getrusage(RUSAGE_SELF, &u);
	return u.ru_maxrss;
}

// The largest allocation SQLite asked for since reset_largest_alloc. Memory statistics are off in this
// build (SQLITE_DEFAULT_MEMSTATUS=0), so a test that must show a value was not materialized replaces SQLite's
// allocator instead; main installs it before SQLite initializes. It also gives each allocation exactly the
// size asked for: SQLite's own rounds up to 8 bytes, where AddressSanitizer cannot see a write a byte or
// two past the end (as in ext/expert before 3.55.0, CodeRabbit on #2323).
static _Atomic int g_largest_alloc;

static void note_alloc(int n) {
	int seen = atomic_load(&g_largest_alloc);
	while (n > seen && !atomic_compare_exchange_weak(&g_largest_alloc, &seen, n)) {
	}
}

// 8 bytes before each block hold its size (xSize), which keeps the block 8-byte aligned as SQLite needs.
static void *exact_malloc(int n) {
	note_alloc(n);
	sqlite3_int64 *p = malloc((size_t)n + 8);
	if (!p) return NULL;
	p[0] = n;
	return p + 1;
}

static void exact_free(void *p) {
	if (p) free((sqlite3_int64 *)p - 1);
}

static void *exact_realloc(void *p, int n) {
	note_alloc(n);
	sqlite3_int64 *q = realloc((sqlite3_int64 *)p - 1, (size_t)n + 8);
	if (!q) return NULL;
	q[0] = n;
	return q + 1;
}

static int exact_size(void *p) { return p ? (int)((sqlite3_int64 *)p)[-1] : 0; }

static int exact_roundup(int n) { return n; }

static int exact_init(void *unused) {
	(void)unused;
	return SQLITE_OK;
}

static void exact_shutdown(void *unused) { (void)unused; }

static void install_counting_allocator(void) {
	static const sqlite3_mem_methods m = {exact_malloc,  exact_free, exact_realloc,  exact_size,
	                                      exact_roundup, exact_init, exact_shutdown, NULL};
	CHECK_EQ(sqlite3_config(SQLITE_CONFIG_MALLOC, &m), SQLITE_OK);
}

// CodeRabbit on #2311 (review 6143153271): a BLOB over the per-value limit but under 1 MiB was read in
// full. A zeroblob is virtual until read, so that allocated its whole size on the app's own statement,
// where a failed allocation fails the app's next step and its finalize. Such a BLOB is now recorded with
// its size, no bytes and the cut flag, and is never materialized.
static void test_blob_over_limit(void) {
	batch b;
	uint32_t columns;
	rv v[2];

	sqlitedbg_set_row_capture(10, 0, MAX_ROW_DATA);  // per-value limit: the 256-byte default
	sqlitedbg_set_client_connected(1);
	uint64_t cur = cursor_now();
	sqlite3_stmt *st;
	// Bound, so the zeroblob reaches the row virtual: SQLite copies a constant zeroblob() result with
	// a writable copy, which materializes it before any trace callback runs.
	CHECK_EQ(sqlite3_prepare_v2(g_main, "SELECT ?1 /* 200 KiB blob */", -1, &st, NULL), SQLITE_OK);
	CHECK_EQ(sqlite3_bind_zeroblob(st, 1, 204800), SQLITE_OK);
	atomic_store(&g_largest_alloc, 0);
	CHECK_EQ(sqlite3_step(st), SQLITE_ROW);
	int largest = atomic_load(&g_largest_alloc);
	if (largest >= 128 * 1024) fprintf(stderr, "  largest SQLite allocation in the step: %d bytes (the zeroblob was materialized)\n", largest);
	CHECK(largest < 128 * 1024);
	CHECK_EQ(sqlite3_column_type(st, 0), SQLITE_BLOB);
	CHECK_EQ(sqlite3_column_bytes(st, 0), 204800);
	CHECK_EQ(sqlite3_step(st), SQLITE_DONE);
	CHECK_EQ(sqlite3_finalize(st), SQLITE_OK);
	sqlitedbg_set_client_connected(0);
	sqlitedbg_set_row_capture(0, 0, 0);

	read_all(cur, &b);
	CHECK_EQ(count_kind(&b, SQLITEDBG_EVENT_ROW), 1);
	for (size_t i = 0; i < b.count; i++) {
		if (b.events[i].kind != SQLITEDBG_EVENT_ROW) continue;
		int parsed = parse_row(&b.events[i], &columns, v, 2);
		CHECK_EQ(parsed, 1);
		CHECK(b.events[i].flags & SQLITEDBG_EVENT_TRUNCATED);
		if (parsed != 1) continue;  // v was not filled in
		CHECK_EQ(v[0].type, SQLITE_BLOB);
		CHECK_EQ(v[0].cut, 1);
		CHECK_EQ(v[0].full, 204800u);
		CHECK_EQ(v[0].stored, 0);
	}
	batch_free(&b);
}

// The CodeRabbit findings on #2332 (ADFA-7296)
static void test_review_fixes(void) {
	batch b;
	uint64_t cur;
	const ev *e;
	uint32_t columns;
	rv v[2];

	// F02: a BLOB too big to keep is not read, so the app's statement does not materialize it. A bound
	// zeroblob is virtual until sqlite3_column_blob; the app only asks for the size.
	sqlitedbg_set_row_capture(10, 0, MAX_ROW_DATA);
	sqlitedbg_set_client_connected(1);
	cur = cursor_now();
	sqlite3_stmt *st;
	CHECK_EQ(sqlite3_prepare_v2(g_main, "SELECT ?1 /* big blob */", -1, &st, NULL), SQLITE_OK);
	CHECK_EQ(sqlite3_bind_zeroblob64(st, 1, 200u << 20), SQLITE_OK);
	long before = peak_rss_kb();
	CHECK_EQ(sqlite3_step(st), SQLITE_ROW);
	CHECK_EQ(sqlite3_column_type(st, 0), SQLITE_BLOB);
	CHECK_EQ(sqlite3_column_bytes(st, 0), 200 << 20);
	long grew = peak_rss_kb() - before;
	if (grew > 50 * 1024) fprintf(stderr, "  peak RSS grew %ld KiB\n", grew);
	CHECK(grew < 50 * 1024);
	sqlite3_finalize(st);
	// the same size as TEXT
	CHECK_EQ(sqlite3_prepare_v2(g_main, "SELECT CAST(zeroblob(2000000) AS TEXT) /* big text */", -1, &st, NULL), SQLITE_OK);
	CHECK_EQ(sqlite3_step(st), SQLITE_ROW);
	sqlite3_finalize(st);
	// and a TEXT of exactly 1 MiB is still read, for its prefix up to the 256-byte default limit (a BLOB
	// that size no longer is: test_blob_over_limit)
	exec_ok(g_main, "SELECT hex(zeroblob(524288)) /* 1 MiB text */");
	sqlitedbg_set_client_connected(0);
	sqlitedbg_set_row_capture(0, 0, 0);
	read_all(cur, &b);
	CHECK_EQ(count_kind(&b, SQLITEDBG_EVENT_ROW), 3);
	size_t k = 0;
	for (size_t i = 0; i < b.count; i++) {
		if (b.events[i].kind != SQLITEDBG_EVENT_ROW) continue;
		int parsed = parse_row(&b.events[i], &columns, v, 2);
		CHECK_EQ(parsed, 1);
		CHECK(b.events[i].flags & SQLITEDBG_EVENT_TRUNCATED);
		if (parsed == 1) {  // otherwise v was not filled in
			CHECK_EQ(v[0].type, k == 0 ? SQLITE_BLOB : SQLITE_TEXT);
			CHECK_EQ(v[0].cut, 1);
			CHECK_EQ(v[0].full, k == 0 ? 200u << 20 : k == 1 ? 2000000u : 1048576u);
			CHECK_EQ(v[0].stored, k == 2 ? 256 : 0);
		}
		k++;
	}
	batch_free(&b);

	// F04: an INSERT ... RETURNING stepped once and reset has inserted both rows, but its count is
	// not known yet; run to the end it is exact
	exec_ok(g_main, "CREATE TABLE rt(a)");
	cur = cursor_now();
	CHECK_EQ(sqlite3_prepare_v2(g_main, "INSERT INTO rt VALUES(1),(2) RETURNING a", -1, &st, NULL), SQLITE_OK);
	CHECK_EQ(sqlite3_step(st), SQLITE_ROW);
	CHECK_EQ(sqlite3_reset(st), SQLITE_OK);
	CHECK_EQ(sqlite3_finalize(st), SQLITE_OK);
	CHECK_EQ(sqlite3_prepare_v2(g_main, "INSERT INTO rt VALUES(3),(4) RETURNING a", -1, &st, NULL), SQLITE_OK);
	while (sqlite3_step(st) == SQLITE_ROW) {
	}
	sqlite3_finalize(st);
	exec_ok(g_main, "SELECT count(*) FROM rt /* four */");
	read_all(cur, &b);
	e = find_event(&b, SQLITEDBG_EVENT_PROFILE, "INSERT INTO rt VALUES(1),(2) RETURNING a");
	CHECK(e != NULL);
	if (e) {
		CHECK_EQ(e->changes, -1);
		CHECK_EQ(e->rows, 1);
	}
	e = find_event(&b, SQLITEDBG_EVENT_PROFILE, "INSERT INTO rt VALUES(3),(4) RETURNING a");
	CHECK(e != NULL);
	if (e) {
		CHECK_EQ(e->changes, 2);
		CHECK_EQ(e->rows, 2);
	}
	batch_free(&b);
	CHECK_EQ(sqlite3_prepare_v2(g_main, "SELECT count(*) FROM rt", -1, &st, NULL), SQLITE_OK);
	CHECK_EQ(sqlite3_step(st), SQLITE_ROW);
	CHECK_EQ(sqlite3_column_int(st, 0), 4);
	sqlite3_finalize(st);

	// F05: a first step that returns SQLITE_BUSY ends in a PROFILE event; when the lock is gone the
	// same execution goes on, and its rows are still numbered and recorded
	exec_ok(g_main, "CREATE TABLE bq(a); INSERT INTO bq VALUES(1),(2),(3)");
	sqlite3 *other = open_app(g_db_path);
	exec_ok(other, "BEGIN EXCLUSIVE");
	sqlitedbg_set_row_capture(10, 0, MAX_ROW_DATA);
	sqlitedbg_set_client_connected(1);
	cur = cursor_now();
	CHECK_EQ(sqlite3_prepare_v2(g_main, "SELECT a FROM bq", -1, &st, NULL), SQLITE_OK);
	CHECK_EQ(sqlite3_step(st), SQLITE_BUSY);
	exec_ok(other, "COMMIT");
	int n = 0;
	while (sqlite3_step(st) == SQLITE_ROW) n++;
	CHECK_EQ(n, 3);
	sqlite3_finalize(st);
	sqlitedbg_set_client_connected(0);
	sqlitedbg_set_row_capture(0, 0, 0);
	sqlite3_close(other);
	read_all(cur, &b);
	size_t rows_seen = 0;
	for (size_t i = 0; i < b.count; i++) {
		if (b.events[i].kind != SQLITEDBG_EVENT_ROW) continue;
		rows_seen++;
		CHECK_EQ(b.events[i].rows, (int64_t)rows_seen);
		int parsed = parse_row(&b.events[i], &columns, v, 2);
		CHECK_EQ(parsed, 1);
		if (parsed == 1) CHECK_EQ(rv_int(&v[0]), (int64_t)rows_seen);
	}
	CHECK_EQ(rows_seen, 3);
	e = find_event(&b, SQLITEDBG_EVENT_PROFILE, "SELECT a FROM bq");
	CHECK(e != NULL);
	if (e) CHECK_EQ(e->rows, 0);
	// the rows after the BUSY profile keep the execution id
	const ev *bs = find_event(&b, SQLITEDBG_EVENT_STATEMENT, "SELECT a FROM bq");
	CHECK(bs != NULL);
	if (e && bs) CHECK_EQ(e->exec_id, bs->seq);
	for (size_t i = 0; bs && i < b.count; i++)
		if (b.events[i].kind == SQLITEDBG_EVENT_ROW) CHECK_EQ(b.events[i].exec_id, bs->seq);
	batch_free(&b);

	// F06: a row limit below a row header records nothing, and the profile says rows were left out
	sqlitedbg_set_row_capture(1, 0, 7);
	sqlitedbg_set_client_connected(1);
	cur = cursor_now();
	exec_ok(g_main, "SELECT 1 /* no room */");
	sqlitedbg_set_client_connected(0);
	sqlitedbg_set_row_capture(0, 0, 0);
	read_all(cur, &b);
	CHECK_EQ(count_kind(&b, SQLITEDBG_EVENT_ROW), 0);
	e = find_event(&b, SQLITEDBG_EVENT_PROFILE, "SELECT 1 /* no room */");
	CHECK(e != NULL);
	if (e) {
		CHECK_EQ(e->rows, 1);
		CHECK(e->flags & SQLITEDBG_EVENT_ROWS_CUT);
	}
	batch_free(&b);
}

// The address of the statement an app function ran on the connection that called it, taken before it
// was finalized.
static uintptr_t g_inner;

static void nested_fn(sqlite3_context *ctx, int argc, sqlite3_value **argv) {
	(void)argc;
	(void)argv;
	int n = 0;
	sqlite3_stmt *inner;
	CHECK_EQ(sqlite3_prepare_v2(g_main, "SELECT 100 UNION ALL SELECT 200 /* nested */", -1, &inner, NULL), SQLITE_OK);
	while (sqlite3_step(inner) == SQLITE_ROW) n++;
	g_inner = (uintptr_t)inner;  // saved while the statement is live: a freed pointer is not compared
	sqlite3_finalize(inner);
	sqlite3_result_int(ctx, n);
}

// Leaves a slot behind at the address of a finalized statement: a first step that returns SQLITE_BUSY
// (rows 0, so the slot is kept) and a resumed run to the end, which fires no PROFILE. The address is
// returned, taken while the statement was live, so a test can make another statement land on it.
static uintptr_t leave_stale_slot(sqlite3 *other, const char *sql) {
	sqlite3_stmt *st;
	exec_ok(other, "BEGIN EXCLUSIVE");
	CHECK_EQ(sqlite3_prepare_v2(g_main, sql, -1, &st, NULL), SQLITE_OK);
	CHECK_EQ(sqlite3_step(st), SQLITE_BUSY);
	exec_ok(other, "COMMIT");
	while (sqlite3_step(st) == SQLITE_ROW) {
	}
	uintptr_t addr = (uintptr_t)st;
	sqlite3_finalize(st);
	return addr;
}

static void test_execution_id(void) {
	batch b;
	uint64_t cur;
	sqlite3_stmt *st;
	sqlitedbg_set_row_capture(10, 0, MAX_ROW_DATA);
	sqlitedbg_set_client_connected(1);
	exec_ok(g_main, "CREATE TABLE xe(a); INSERT INTO xe VALUES(1),(2)");

	// the STATEMENT's execution id is its own seq, and its PROFILE carries it
	cur = cursor_now();
	exec_ok(g_main, "SELECT 1 /* own id */");
	read_all(cur, &b);
	CHECK_EQ(b.dropped, 0);
	CHECK_EQ(b.count, 3);
	CHECK_EQ(check_runs(&b), 1);
	const ev *e = find_event(&b, SQLITEDBG_EVENT_STATEMENT, "SELECT 1 /* own id */");
	if (e) CHECK(e->exec_id != 0);
	batch_free(&b);

	// runs of one statement get their own ids: after reset, after stepping past DONE, and after a
	// finalize and a prepare of the same text (often at the same address)
	cur = cursor_now();
	const char *again = "SELECT a FROM xe /* again */";
	CHECK_EQ(sqlite3_prepare_v2(g_main, again, -1, &st, NULL), SQLITE_OK);
	while (sqlite3_step(st) == SQLITE_ROW) {
	}
	CHECK_EQ(sqlite3_step(st), SQLITE_ROW);  // a new run, started by stepping past DONE
	CHECK_EQ(sqlite3_reset(st), SQLITE_OK);
	while (sqlite3_step(st) == SQLITE_ROW) {
	}
	sqlite3_finalize(st);
	CHECK_EQ(sqlite3_prepare_v2(g_main, again, -1, &st, NULL), SQLITE_OK);
	while (sqlite3_step(st) == SQLITE_ROW) {
	}
	sqlite3_finalize(st);
	read_all(cur, &b);
	CHECK_EQ(b.dropped, 0);
	CHECK_EQ(check_runs(&b), 4);
	for (size_t i = 0; i < 4; i++)
		for (size_t j = i + 1; j < 4; j++) {
			const ev *x = nth_event(&b, SQLITEDBG_EVENT_STATEMENT, again, i);
			const ev *y = nth_event(&b, SQLITEDBG_EVENT_STATEMENT, again, j);
			CHECK(x && y && x->exec_id != y->exec_id);
		}
	batch_free(&b);

	// a trigger's statements carry no id; a statement an app function runs carries none either, and its
	// rows are not recorded (a slot left at its address is not its)
	exec_ok(g_main, "CREATE TABLE xt(a); CREATE TABLE xlog(a)");
	exec_ok(g_main, "CREATE TRIGGER xtrg AFTER INSERT ON xt BEGIN INSERT INTO xlog VALUES(new.a); END");
	cur = cursor_now();
	exec_ok(g_main, "INSERT INTO xt VALUES(1)");
	read_all(cur, &b);
	CHECK_EQ(b.dropped, 0);
	size_t outer = 0;
	for (size_t i = 0; i < b.count; i++) {
		if (b.events[i].kind != SQLITEDBG_EVENT_STATEMENT) continue;
		if (!strncmp(b.events[i].sql, "-- ", 3)) CHECK_EQ(b.events[i].exec_id, 0);
		else {
			CHECK_EQ(b.events[i].exec_id, b.events[i].seq);
			outer++;
		}
	}
	CHECK_EQ(outer, 1);
	e = find_event(&b, SQLITEDBG_EVENT_PROFILE, "INSERT INTO xt VALUES(1)");
	const ev *os = find_event(&b, SQLITEDBG_EVENT_STATEMENT, "INSERT INTO xt VALUES(1)");
	CHECK(e && os);
	if (e && os) CHECK_EQ(e->exec_id, os->seq);
	batch_free(&b);

	// RETURNING from a statement that fires a trigger: the row keeps the outer id
	cur = cursor_now();
	CHECK_EQ(sqlite3_prepare_v2(g_main, "INSERT INTO xt VALUES(2) RETURNING a", -1, &st, NULL), SQLITE_OK);
	while (sqlite3_step(st) == SQLITE_ROW) {
	}
	sqlite3_finalize(st);
	read_all(cur, &b);
	CHECK_EQ(b.dropped, 0);
	os = find_event(&b, SQLITEDBG_EVENT_STATEMENT, "INSERT INTO xt VALUES(2) RETURNING a");
	CHECK(os != NULL);
	CHECK_EQ(count_kind(&b, SQLITEDBG_EVENT_ROW), 1);
	for (size_t i = 0; os && i < b.count; i++) {
		if (b.events[i].kind == SQLITEDBG_EVENT_ROW) CHECK_EQ(b.events[i].exec_id, os->seq);
		if (b.events[i].kind == SQLITEDBG_EVENT_STATEMENT && !strncmp(b.events[i].sql, "-- ", 3))
			CHECK_EQ(b.events[i].exec_id, 0);
	}
	batch_free(&b);

	// a trigger whose step has the same text as the statement that fires it: the step is traced as
	// "-- UPDATE tr SET b=1" with P the running statement, which is not a nested statement. The live slot
	// stays, so the PROFILE keeps the id and the counts.
	exec_ok(g_main, "CREATE TABLE tr(a, b); INSERT INTO tr VALUES(1, 0)");
	exec_ok(g_main, "CREATE TRIGGER trs AFTER UPDATE ON tr BEGIN UPDATE tr SET b=1; END");
	cur = cursor_now();
	exec_ok(g_main, "UPDATE tr SET b=1");
	read_all(cur, &b);
	CHECK_EQ(b.dropped, 0);
	os = find_event(&b, SQLITEDBG_EVENT_STATEMENT, "UPDATE tr SET b=1");
	CHECK(os != NULL);
	CHECK(find_event(&b, SQLITEDBG_EVENT_STATEMENT, "-- UPDATE tr SET b=1") != NULL);
	e = find_event(&b, SQLITEDBG_EVENT_PROFILE, "UPDATE tr SET b=1");
	CHECK(e != NULL);
	if (e && os) {
		CHECK_EQ(e->exec_id, os->seq);
		CHECK_EQ(e->rows, 0);
		CHECK_EQ(e->changes, 1);
	}
	batch_free(&b);

	exec_ok(g_main, "CREATE TABLE xb(a); INSERT INTO xb VALUES(1),(2),(3)");
	sqlite3 *other = open_app(g_db_path);
	sqlite3_create_function(g_main, "nested_fn", 0, SQLITE_UTF8, NULL, nested_fn, NULL, NULL);

	// a statement run inside an app function, at the address of a stale slot
	cur = cursor_now();
	uintptr_t stale = leave_stale_slot(other, "SELECT a FROM xb /* stale 1 */");
	sqlite3_stmt *filler, *outerst;
	CHECK_EQ(sqlite3_prepare_v2(g_main, "SELECT 0 /* filler */", -1, &filler, NULL), SQLITE_OK);
	CHECK_EQ(sqlite3_prepare_v2(g_main, "SELECT nested_fn()", -1, &outerst, NULL), SQLITE_OK);
	sqlite3_finalize(filler);  // the stale address is free again, for the statement the function prepares
	while (sqlite3_step(outerst) == SQLITE_ROW) {
	}
	sqlite3_finalize(outerst);
	CHECK(g_inner == stale);  // else this checks nothing
	read_all(cur, &b);
	CHECK_EQ(b.dropped, 0);
	os = find_event(&b, SQLITEDBG_EVENT_STATEMENT, "SELECT nested_fn()");
	CHECK(os != NULL);
	e = find_event(&b, SQLITEDBG_EVENT_STATEMENT, "-- SELECT 100 UNION ALL SELECT 200 /* nested */");
	CHECK(e != NULL);
	if (e) CHECK_EQ(e->exec_id, 0);
	e = find_event(&b, SQLITEDBG_EVENT_PROFILE, "SELECT 100 UNION ALL SELECT 200 /* nested */");
	CHECK(e != NULL);
	if (e) {
		CHECK_EQ(e->exec_id, 0);
		CHECK_EQ(e->rows, -1);
	}
	e = find_event(&b, SQLITEDBG_EVENT_PROFILE, "SELECT nested_fn()");
	CHECK(e != NULL);
	if (e && os) CHECK_EQ(e->exec_id, os->seq);
	// the three rows of the stale statement, one of the outer statement, none of the nested one
	size_t outer_rows = 0;
	for (size_t i = 0; os && i < b.count; i++)
		if (b.events[i].kind == SQLITEDBG_EVENT_ROW && b.events[i].exec_id == os->seq) outer_rows++;
	CHECK_EQ(outer_rows, 1);
	CHECK_EQ(count_kind(&b, SQLITEDBG_EVENT_ROW), 4);
	batch_free(&b);

	// an EXPLAIN is traced with no STATEMENT: at the address of a stale slot it is not that statement
	cur = cursor_now();
	stale = leave_stale_slot(other, "SELECT a FROM xb /* stale 2 */");
	CHECK_EQ(sqlite3_prepare_v2(g_main, "EXPLAIN SELECT 1", -1, &st, NULL), SQLITE_OK);
	CHECK((uintptr_t)st == stale);  // else this checks nothing
	while (sqlite3_step(st) == SQLITE_ROW) {
	}
	sqlite3_finalize(st);
	read_all(cur, &b);
	CHECK_EQ(b.dropped, 0);
	e = find_event(&b, SQLITEDBG_EVENT_PROFILE, "EXPLAIN SELECT 1");
	CHECK(e != NULL);
	if (e) {
		CHECK_EQ(e->exec_id, 0);
		CHECK_EQ(e->rows, -1);
	}
	batch_free(&b);

	// a schema read (traced as ROW only, sqlite3_sql NULL) after another connection's DDL, with a
	// stale slot about: the stale statement keeps just its own three rows. Not known to fail without
	// the guard; kept as a regression test.
	cur = cursor_now();
	CHECK_EQ(sqlite3_prepare_v2(g_main, "SELECT a FROM xb WHERE a = 2 /* kept */", -1, &st, NULL), SQLITE_OK);
	stale = leave_stale_slot(other, "SELECT a FROM xb /* stale 3 */");
	exec_ok(other, "CREATE TABLE xother(y)");
	while (sqlite3_step(st) == SQLITE_ROW) {
	}
	sqlite3_finalize(st);
	read_all(cur, &b);
	CHECK_EQ(b.dropped, 0);
	os = find_event(&b, SQLITEDBG_EVENT_STATEMENT, "SELECT a FROM xb /* stale 3 */");
	CHECK(os != NULL);
	size_t stale_rows = 0;
	for (size_t i = 0; os && i < b.count; i++)
		if (b.events[i].kind == SQLITEDBG_EVENT_ROW && b.events[i].exec_id == os->seq) stale_rows++;
	CHECK_EQ(stale_rows, 3);
	batch_free(&b);
	sqlite3_close(other);

	// a client that connects mid-run: the row recorded after it keeps the STATEMENT's id, though the
	// STATEMENT was recorded with no client
	sqlitedbg_set_client_connected(0);
	cur = cursor_now();
	CHECK_EQ(sqlite3_prepare_v2(g_main, "SELECT a FROM xe /* late client */", -1, &st, NULL), SQLITE_OK);
	CHECK_EQ(sqlite3_step(st), SQLITE_ROW);
	sqlitedbg_set_client_connected(1);
	CHECK_EQ(sqlite3_step(st), SQLITE_ROW);
	sqlite3_finalize(st);
	read_all(cur, &b);
	CHECK_EQ(b.dropped, 0);
	CHECK_EQ(count_kind(&b, SQLITEDBG_EVENT_ROW), 1);
	os = find_event(&b, SQLITEDBG_EVENT_STATEMENT, "SELECT a FROM xe /* late client */");
	CHECK(os != NULL);
	for (size_t i = 0; os && i < b.count; i++)
		if (b.events[i].kind == SQLITEDBG_EVENT_ROW) {
			CHECK_EQ(b.events[i].rows, 2);
			CHECK_EQ(b.events[i].exec_id, os->seq);
		}
	batch_free(&b);

	// CLOSE has no id
	cur = cursor_now();
	sqlite3 *c = open_app(":memory:");
	exec_ok(c, "SELECT 1");
	CHECK_EQ(sqlite3_close(c), SQLITE_OK);
	read_all(cur, &b);
	CHECK_EQ(count_kind(&b, SQLITEDBG_EVENT_CLOSE), 1);
	for (size_t i = 0; i < b.count; i++)
		if (b.events[i].kind == SQLITEDBG_EVENT_CLOSE) CHECK_EQ(b.events[i].exec_id, 0);
	batch_free(&b);

	sqlitedbg_set_client_connected(0);
	sqlitedbg_set_row_capture(0, 0, 0);
}

// The events of one statement text, after the run: how many STATEMENTs, PROFILEs and ROWs there are,
// and that each carries the STATEMENT's id. Rows are the only ROW events in the batch.
typedef struct retry_events {
	const ev *stmt;
	const ev *first_profile, *last_profile;
	size_t statements, profiles, rows;
} retry_events;

static retry_events check_retry(const batch *b, const char *sql) {
	retry_events r = {0};
	for (size_t i = 0; i < b->count; i++) {
		const ev *e = &b->events[i];
		if (e->kind == SQLITEDBG_EVENT_ROW) r.rows++;
		if (strcmp(e->sql, sql) != 0) continue;
		if (e->kind == SQLITEDBG_EVENT_STATEMENT) {
			r.statements++;
			r.stmt = e;
		}
		if (e->kind == SQLITEDBG_EVENT_PROFILE) {
			r.profiles++;
			if (!r.first_profile) r.first_profile = e;
			r.last_profile = e;
		}
	}
	CHECK(r.stmt != NULL);
	for (size_t i = 0; r.stmt && i < b->count; i++) {
		const ev *e = &b->events[i];
		if (e->kind == SQLITEDBG_EVENT_ROW || (e->kind == SQLITEDBG_EVENT_PROFILE && strcmp(e->sql, sql) == 0))
			CHECK_EQ(e->exec_id, r.stmt->seq);
	}
	return r;
}

// A statement that is run again by SQLite after SQLITE_SCHEMA fires no second STATEMENT: the rerun's
// rows and PROFILE keep the id of the one that started it (option b of ADFA-7379).
static void test_schema_retry(void) {
	batch b;
	uint64_t cur;
	sqlite3_stmt *st;
	sqlitedbg_set_row_capture(10, 0, MAX_ROW_DATA);
	sqlitedbg_set_client_connected(1);
	exec_ok(g_main, "CREATE TABLE sr(a); INSERT INTO sr VALUES(1),(2)");
	sqlite3 *other = open_app(g_db_path);

	// a SELECT, after another connection's DDL and after a CREATE TABLE on its own connection
	for (int same = 0; same < 2; same++) {
		const char *sql = same ? "SELECT a FROM sr /* retry same */" : "SELECT a FROM sr /* retry other */";
		CHECK_EQ(sqlite3_prepare_v2(g_main, sql, -1, &st, NULL), SQLITE_OK);
		cur = cursor_now();
		exec_ok(same ? g_main : other, same ? "CREATE TABLE sr_same(y)" : "CREATE TABLE sr_other(y)");
		step_to_done(st);
		CHECK_EQ(sqlite3_stmt_status(st, SQLITE_STMTSTATUS_REPREPARE, 0), 1);  // else this checks nothing
		sqlite3_finalize(st);
		read_all(cur, &b);
		CHECK_EQ(b.dropped, 0);
		retry_events r = check_retry(&b, sql);
		CHECK_EQ(r.statements, 1);
		CHECK_EQ(r.profiles, 2);
		CHECK_EQ(r.rows, 2);
		if (r.first_profile) CHECK_EQ(r.first_profile->rows, 0);
		if (r.last_profile) CHECK_EQ(r.last_profile->rows, 2);
		batch_free(&b);
	}

	// control: CREATE INDEX on the same connection expires the statement before it runs: one STATEMENT
	// and one PROFILE
	const char *sql = "SELECT a FROM sr /* control */";
	CHECK_EQ(sqlite3_prepare_v2(g_main, sql, -1, &st, NULL), SQLITE_OK);
	cur = cursor_now();
	exec_ok(g_main, "CREATE INDEX sr_i ON sr(a)");
	step_to_done(st);
	sqlite3_finalize(st);
	read_all(cur, &b);
	CHECK_EQ(b.dropped, 0);
	retry_events r = check_retry(&b, sql);
	CHECK_EQ(r.statements, 1);
	CHECK_EQ(r.profiles, 1);
	CHECK_EQ(r.rows, 2);
	if (r.last_profile) CHECK_EQ(r.last_profile->rows, 2);
	batch_free(&b);

	// a write with no rows: both PROFILEs carry the id, and the second has the change
	sql = "INSERT INTO sr VALUES(7) /* retry write */";
	CHECK_EQ(sqlite3_prepare_v2(g_main, sql, -1, &st, NULL), SQLITE_OK);
	cur = cursor_now();
	exec_ok(other, "CREATE TABLE sr_w(y)");
	step_to_done(st);
	CHECK_EQ(sqlite3_stmt_status(st, SQLITE_STMTSTATUS_REPREPARE, 0), 1);
	sqlite3_finalize(st);
	read_all(cur, &b);
	CHECK_EQ(b.dropped, 0);
	r = check_retry(&b, sql);
	CHECK_EQ(r.statements, 1);
	CHECK_EQ(r.profiles, 2);
	if (r.last_profile) CHECK_EQ(r.last_profile->changes, 1);
	batch_free(&b);

	// BUSY on the first step, and the lock holder's DDL makes the resumed step hit SQLITE_SCHEMA
	sql = "SELECT a FROM sr /* busy then schema */";
	CHECK_EQ(sqlite3_prepare_v2(g_main, sql, -1, &st, NULL), SQLITE_OK);
	cur = cursor_now();
	exec_ok(other, "BEGIN EXCLUSIVE; CREATE TABLE sr_b(y)");
	CHECK_EQ(sqlite3_step(st), SQLITE_BUSY);
	exec_ok(other, "COMMIT");
	step_to_done(st);
	CHECK_EQ(sqlite3_stmt_status(st, SQLITE_STMTSTATUS_REPREPARE, 0), 1);
	sqlite3_finalize(st);
	read_all(cur, &b);
	CHECK_EQ(b.dropped, 0);
	r = check_retry(&b, sql);
	CHECK_EQ(r.statements, 1);
	CHECK_EQ(r.profiles, 2);
	CHECK_EQ(r.rows, 3);
	if (r.last_profile) CHECK_EQ(r.last_profile->rows, 3);
	batch_free(&b);

	sqlite3_close(other);
	sqlitedbg_set_client_connected(0);
	sqlitedbg_set_row_capture(0, 0, 0);
}

// A slot that ended (a finalized statement that returned no rows) stays until its address is used
// again, so an event with no STATEMENT at that address must not be taken for that statement's. The
// REPREPARE check that guards this is defence in depth: the EXPLAIN and nested-statement guards catch
// every such event first, and no event is known to reach it, so a mutation of the check does not fail
// this test; it covers those two guards against ended slots.
static void test_ended_slot(void) {
	batch b;
	uint64_t cur;
	sqlite3_stmt *st, *zero;
	uintptr_t ended;  // zero's address, saved before it is finalized
	sqlitedbg_set_row_capture(10, 0, MAX_ROW_DATA);
	sqlitedbg_set_client_connected(1);
	exec_ok(g_main, "CREATE TABLE ez(a)");

	cur = cursor_now();
	CHECK_EQ(sqlite3_prepare_v2(g_main, "SELECT a FROM ez /* ended 1 */", -1, &zero, NULL), SQLITE_OK);
	step_to_done(zero);
	ended = (uintptr_t)zero;
	sqlite3_finalize(zero);
	CHECK_EQ(sqlite3_prepare_v2(g_main, "EXPLAIN SELECT 1", -1, &st, NULL), SQLITE_OK);
	CHECK((uintptr_t)st == ended);  // else this checks nothing
	step_to_done(st);
	sqlite3_finalize(st);
	read_all(cur, &b);
	CHECK_EQ(b.dropped, 0);
	const ev *e = find_event(&b, SQLITEDBG_EVENT_PROFILE, "EXPLAIN SELECT 1");
	CHECK(e != NULL);
	if (e) {
		CHECK_EQ(e->exec_id, 0);
		CHECK_EQ(e->rows, -1);
	}
	CHECK_EQ(count_kind(&b, SQLITEDBG_EVENT_ROW), 0);
	batch_free(&b);

	// a statement an app function runs, at that address
	sqlite3_create_function(g_main, "nested_fn", 0, SQLITE_UTF8, NULL, nested_fn, NULL, NULL);
	exec_ok(g_main, "INSERT INTO ez VALUES(1)");
	cur = cursor_now();
	CHECK_EQ(sqlite3_prepare_v2(g_main, "SELECT a FROM ez WHERE a < 0 /* ended 2 */", -1, &zero, NULL), SQLITE_OK);
	step_to_done(zero);
	ended = (uintptr_t)zero;
	sqlite3_finalize(zero);
	sqlite3_stmt *filler, *outerst;
	CHECK_EQ(sqlite3_prepare_v2(g_main, "SELECT 0 /* filler */", -1, &filler, NULL), SQLITE_OK);
	CHECK_EQ(sqlite3_prepare_v2(g_main, "SELECT nested_fn()", -1, &outerst, NULL), SQLITE_OK);
	sqlite3_finalize(filler);
	step_to_done(outerst);
	sqlite3_finalize(outerst);
	CHECK(g_inner == ended);  // else this checks nothing
	read_all(cur, &b);
	CHECK_EQ(b.dropped, 0);
	e = find_event(&b, SQLITEDBG_EVENT_PROFILE, "SELECT 100 UNION ALL SELECT 200 /* nested */");
	CHECK(e != NULL);
	if (e) {
		CHECK_EQ(e->exec_id, 0);
		CHECK_EQ(e->rows, -1);
	}
	CHECK_EQ(count_kind(&b, SQLITEDBG_EVENT_ROW), 1);  // the outer statement's only
	batch_free(&b);

	sqlitedbg_set_client_connected(0);
	sqlitedbg_set_row_capture(0, 0, 0);
}

// Finished 0-row statements leave ended slots; they are reused before a live cursor's slot is evicted.
static void test_slot_pressure(void) {
	enum { CURSORS = SQLITEDBG_STATEMENT_SLOTS - 1, INSERTS = 40 };
	batch b;
	sqlite3_stmt *cur_st[CURSORS], *ins[INSERTS];
	char sql[64];
	exec_ok(g_main, "CREATE TABLE sp(a)");
	sqlitedbg_set_row_capture(10, 0, MAX_ROW_DATA);
	sqlitedbg_set_client_connected(0);
	uint64_t cur = cursor_now();
	for (int i = 0; i < CURSORS; i++) {
		snprintf(sql, sizeof sql, "SELECT %d UNION ALL SELECT %d", i, i + 100);
		CHECK_EQ(sqlite3_prepare_v2(g_main, sql, -1, &cur_st[i], NULL), SQLITE_OK);
		CHECK_EQ(sqlite3_step(cur_st[i]), SQLITE_ROW);
	}
	read_all(cur, &b);
	CHECK_EQ(b.dropped, 0);
	CHECK_EQ(count_kind(&b, SQLITEDBG_EVENT_STATEMENT), CURSORS);
	uint64_t stmt_id[CURSORS] = {0};
	for (int i = 0; i < CURSORS; i++) {
		snprintf(sql, sizeof sql, "SELECT %d UNION ALL SELECT %d", i, i + 100);
		const ev *s = find_event(&b, SQLITEDBG_EVENT_STATEMENT, sql);
		CHECK(s != NULL);
		if (s) stmt_id[i] = s->seq;
	}
	batch_free(&b);

	// all 40 are prepared before any is finalized, so they are 40 different statements
	for (int i = 0; i < INSERTS; i++) {
		snprintf(sql, sizeof sql, "INSERT INTO sp VALUES(%d)", i);
		CHECK_EQ(sqlite3_prepare_v2(g_main, sql, -1, &ins[i], NULL), SQLITE_OK);
		CHECK_EQ(sqlite3_step(ins[i]), SQLITE_DONE);
	}
	for (int i = 0; i < INSERTS; i++) sqlite3_finalize(ins[i]);

	sqlitedbg_set_client_connected(1);
	cur = cursor_now();
	for (int i = 0; i < CURSORS; i++) CHECK_EQ(sqlite3_step(cur_st[i]), SQLITE_ROW);
	for (int i = 0; i < CURSORS; i++) sqlite3_finalize(cur_st[i]);
	sqlitedbg_set_client_connected(0);
	sqlitedbg_set_row_capture(0, 0, 0);
	read_all(cur, &b);
	CHECK_EQ(b.dropped, 0);
	// every cursor's second row is recorded, with its own statement's id
	CHECK_EQ(count_kind(&b, SQLITEDBG_EVENT_ROW), CURSORS);
	int k = 0;
	for (size_t i = 0; i < b.count; i++) {
		if (b.events[i].kind != SQLITEDBG_EVENT_ROW || k >= CURSORS) continue;
		CHECK_EQ(b.events[i].rows, 2);
		CHECK_EQ(b.events[i].exec_id, stmt_id[k]);
		k++;
	}
	batch_free(&b);
}

static void test_burst(void) {
	uint64_t cur = cursor_now();
	const int stmts = 2000;
	for (int i = 0; i < stmts; i++) exec_ok(g_main, "SELECT 1");
	const uint64_t made = 2 * (uint64_t)stmts;
	batch b;
	read_all(cur, &b);
	CHECK(b.count > 0);
	CHECK(b.count < made);
	CHECK_EQ(b.dropped, made - b.count);
	CHECK_EQ(b.next, cur + made);
	CHECK_EQ(b.events[0].seq, cur + made - b.count + 1);
	CHECK_EQ(b.events[b.count - 1].seq, cur + made);
	for (size_t i = 1; i < b.count; i++) CHECK_EQ(b.events[i].seq, b.events[i - 1].seq + 1);
	const uint64_t first_seq = b.events[0].seq;
	const size_t stored = b.count;
	batch_free(&b);

	// drops are reported once even when nothing is copied: a record too big for out stays
	// unpassed, and the cursor moves up to it
	{
		sqlitedbg_read_result r;
		char tiny[8];
		sqlitedbg_read_events(cur, tiny, sizeof tiny, &r);
		CHECK_EQ(r.count, 0);
		CHECK_EQ(r.dropped, made - stored);
		CHECK_EQ(r.next, first_seq - 1);
		sqlitedbg_read_result again;
		sqlitedbg_read_events(r.next, tiny, sizeof tiny, &again);
		CHECK_EQ(again.dropped, 0);
		CHECK_EQ(again.next, r.next);
	}

	// nothing is reported twice
	uint64_t next = cur + made;
	read_all(next, &b);
	CHECK_EQ(b.count, 0);
	CHECK_EQ(b.dropped, 0);
	batch_free(&b);

	// a cursor from before the start counts everything that left
	read_all(0, &b);
	CHECK_EQ(b.dropped, b.events[0].seq - 1);
	CHECK_EQ(b.dropped + b.count, next);
	batch_free(&b);

	// a reader that kept up loses nothing: read after every 10 statements
	uint64_t pos = next, lost = 0, got = 0;
	for (int round = 0; round < 50; round++) {
		for (int i = 0; i < 10; i++) exec_ok(g_main, "SELECT 2");
		read_all(pos, &b);
		lost += b.dropped;
		got += b.count;
		pos = b.next;
		batch_free(&b);
	}
	CHECK_EQ(lost, 0);
	CHECK_EQ(got, 50 * 10 * 2);
}

static void test_cursor_reset(void) {
	exec_ok(g_main, "SELECT 1");
	batch b;
	read_all(0, &b);
	const uint64_t newest = b.next;
	const size_t stored = b.count;
	CHECK(newest > 1);
	CHECK_EQ(b.reset, 0);
	batch_free(&b);

	// caught up: the newest seq is a valid cursor
	read_all(newest, &b);
	CHECK_EQ(b.reset, 0);
	CHECK_EQ(b.count, 0);
	CHECK_EQ(b.next, newest);
	batch_free(&b);

	// one past the newest, and far past it, cannot be a cursor of this process: read from the start
	const uint64_t past[] = {newest + 1, newest + 1000, UINT64_MAX};
	for (size_t i = 0; i < sizeof past / sizeof past[0]; i++) {
		read_all(past[i], &b);
		CHECK_EQ(b.reset, 1);
		CHECK_EQ(b.count, stored);
		CHECK_EQ(b.next, newest);
		CHECK_EQ(b.dropped + b.count, newest);
		batch_free(&b);
	}

	// the first event made after a reset is read normally by the cursor the reset gave
	exec_ok(g_main, "SELECT 2");
	read_all(newest, &b);
	CHECK_EQ(b.reset, 0);
	CHECK_EQ(b.count, 2);
	batch_free(&b);
}

static void test_close_and_list(void) {
	listing l;
	size_t before = list_conns(&l);
	sqlite3 *c = open_app(g_db_path);
	uint64_t id = conn_id_of(c);
	CHECK(id > 1);
	CHECK_EQ(list_conns(&l), before + 1);
	CHECK(find_conn(&l, id) != NULL);
	CHECK_EQ(find_conn(&l, id)->closing, 0);

	sqlite3_stmt *st;
	CHECK_EQ(sqlite3_prepare_v2(c, "SELECT * FROM t", -1, &st, NULL), SQLITE_OK);
	CHECK_EQ(sqlite3_step(st), SQLITE_ROW);
	uint64_t cur = cursor_now();
	CHECK_EQ(sqlite3_close(c), SQLITE_BUSY);
	// the close event fired, but the connection is still there: listed, marked closing
	CHECK_EQ(list_conns(&l), before + 1);
	CHECK_EQ(find_conn(&l, id)->closing, 1);
	batch b;
	read_all(cur, &b);
	CHECK_EQ(b.count, 1);
	CHECK_EQ(b.events[0].kind, SQLITEDBG_EVENT_CLOSE);
	CHECK_EQ(b.events[0].conn, id);
	CHECK_EQ(b.events[0].data_bytes, 0);
	batch_free(&b);

	// the failed close left the connection open: a statement on it clears closing, a second failed close sets it
	exec_ok(c, "SELECT 1");
	list_conns(&l);
	CHECK_EQ(find_conn(&l, id)->closing, 0);
	CHECK_EQ(sqlite3_close(c), SQLITE_BUSY);
	list_conns(&l);
	CHECK_EQ(find_conn(&l, id)->closing, 1);

	// the app retries once the statement is gone
	sqlite3_finalize(st);
	CHECK_EQ(list_conns(&l), before + 1);
	CHECK_EQ(sqlite3_close(c), SQLITE_OK);
	CHECK_EQ(list_conns(&l), before);
	CHECK(find_conn(&l, id) == NULL);

	// close_v2 with a statement open leaves a zombie, listed until it is finalized
	c = open_app(g_db_path);
	uint64_t id2 = conn_id_of(c);
	CHECK(id2 > id);
	CHECK_EQ(sqlite3_prepare_v2(c, "SELECT * FROM t", -1, &st, NULL), SQLITE_OK);
	CHECK_EQ(sqlite3_close_v2(c), SQLITE_OK);
	CHECK_EQ(list_conns(&l), before + 1);
	CHECK_EQ(find_conn(&l, id2)->closing, 1);
	sqlite3_finalize(st);
	CHECK_EQ(list_conns(&l), before);

	// ids are never reused
	c = open_app(g_db_path);
	CHECK(conn_id_of(c) > id2);
	CHECK_EQ(sqlite3_close(c), SQLITE_OK);

	// an in-memory database lists with an empty path, a read-only one as read-only
	c = open_app(":memory:");
	list_conns(&l);
	CHECK(find_conn(&l, conn_id_of(c)) != NULL);
	CHECK_EQ(find_conn(&l, conn_id_of(c))->path[0], 0);
	CHECK_EQ(sqlite3_close(c), SQLITE_OK);
	sqlite3 *ro = NULL;
	CHECK_EQ(sqlite3_open_v2(g_db_path, &ro, SQLITE_OPEN_READONLY, NULL), SQLITE_OK);
	list_conns(&l);
	CHECK_EQ(find_conn(&l, conn_id_of(ro))->read_only, 1);
	CHECK_EQ(sqlite3_close(ro), SQLITE_OK);
	CHECK_EQ(list_conns(&l), before);
}

static void test_init_failure(void) {
	listing l;
	size_t before = list_conns(&l);
	for (int mode = 1; mode <= 2; mode++) {
		sqlitedbg_test_fail_init = mode;
		sqlite3 *db = NULL;
		// the app's open must not fail because the debugger could not track the connection
		CHECK_EQ(sqlite3_open(":memory:", &db), SQLITE_OK);
		sqlitedbg_test_fail_init = 0;
		CHECK(db != NULL);
		if (!db) continue;
		CHECK_EQ(list_conns(&l), before);
		exec_ok(db, "CREATE TABLE u(a)");
		CHECK_EQ(sqlite3_close(db), SQLITE_OK);
	}
	CHECK_EQ(list_conns(&l), before);
}

static int step_all(sqlite3 *db, const char *sql) {
	sqlite3_stmt *st;
	int rc = sqlite3_prepare_v2(db, sql, -1, &st, NULL);
	if (rc != SQLITE_OK) return rc;
	while ((rc = sqlite3_step(st)) == SQLITE_ROW) {}
	sqlite3_finalize(st);
	return rc;
}

static void test_server(void) {
	listing l;
	size_t before = list_conns(&l);
	uint64_t cur = cursor_now();
	sqlite3 *srv = NULL;

	CHECK_EQ(sqlitedbg_open_server(g_db_path, 0, &srv), SQLITE_OK);
	CHECK(srv != NULL);
	CHECK_EQ(sqlite3_db_readonly(srv, "main"), 1);
	// not listed, and it has no connection id function
	CHECK_EQ(list_conns(&l), before);
	CHECK(sqlite3_prepare_v2(srv, "SELECT sqlitedbg_connection_id()", -1, &(sqlite3_stmt *){NULL}, NULL) != SQLITE_OK);

	CHECK_EQ(step_all(srv, "SELECT 'server-marker', count(*) FROM t"), SQLITE_DONE);
	CHECK_EQ(step_all(srv, "SELECT name FROM sqlite_schema"), SQLITE_DONE);
	CHECK_EQ(step_all(srv, "PRAGMA table_info(t)"), SQLITE_DONE);
	CHECK_EQ(step_all(srv, "PRAGMA quick_check"), SQLITE_DONE);
	// not traced
	batch b;
	read_all(cur, &b);
	CHECK_EQ(b.count, 0);
	batch_free(&b);

	// writes are refused, and so are the ways to lift the guard
	CHECK_EQ(step_all(srv, "INSERT INTO t VALUES(99)"), SQLITE_AUTH);
	CHECK_EQ(step_all(srv, "UPDATE t SET a=1"), SQLITE_AUTH);
	CHECK_EQ(step_all(srv, "DELETE FROM t"), SQLITE_AUTH);
	CHECK_EQ(step_all(srv, "CREATE TABLE x(a)"), SQLITE_AUTH);
	CHECK_EQ(step_all(srv, "DROP TABLE t"), SQLITE_AUTH);
	CHECK_EQ(step_all(srv, "PRAGMA query_only=0"), SQLITE_AUTH);
	CHECK_EQ(step_all(srv, "PRAGMA user_version=5"), SQLITE_AUTH);
	CHECK_EQ(step_all(srv, "ATTACH ':memory:' AS m"), SQLITE_AUTH);
	CHECK_EQ(step_all(srv, "SELECT 'still works'"), SQLITE_DONE);
	sqlite3_stmt *st;
	CHECK_EQ(sqlite3_prepare_v2(srv, "SELECT count(*) FROM t WHERE a=99", -1, &st, NULL), SQLITE_OK);
	CHECK_EQ(sqlite3_step(st), SQLITE_ROW);
	CHECK_EQ(sqlite3_column_int(st, 0), 0);
	sqlite3_finalize(st);
	CHECK_EQ(sqlite3_close_v2(srv), SQLITE_OK);
	CHECK_EQ(list_conns(&l), before);

	// a writable server connection writes, to what the app sees, and is still unlisted
	CHECK_EQ(sqlitedbg_open_server(g_db_path, 1, &srv), SQLITE_OK);
	CHECK_EQ(sqlite3_db_readonly(srv, "main"), 0);
	CHECK_EQ(step_all(srv, "INSERT INTO t VALUES(1234)"), SQLITE_DONE);
	CHECK_EQ(list_conns(&l), before);
	// ADFA-7298: ordinary writes and schema changes are allowed
	CHECK_EQ(step_all(srv, "UPDATE t SET a=a WHERE a=1234"), SQLITE_DONE);
	CHECK_EQ(step_all(srv, "CREATE TABLE w(a)"), SQLITE_DONE);
	CHECK_EQ(step_all(srv, "CREATE INDEX wi ON w(a)"), SQLITE_DONE);
	CHECK_EQ(step_all(srv, "DROP TABLE w"), SQLITE_DONE);
	CHECK_EQ(step_all(srv, "PRAGMA user_version"), SQLITE_DONE);
	CHECK_EQ(step_all(srv, "PRAGMA table_info(t)"), SQLITE_DONE);
	CHECK_EQ(sqlite3_get_autocommit(srv), 1);
	// not traced, as a read-only one
	read_all(cur, &b);
	CHECK_EQ(b.count, 0);
	batch_free(&b);
	CHECK_EQ(sqlite3_close_v2(srv), SQLITE_OK);
	CHECK_EQ(sqlite3_prepare_v2(g_main, "SELECT count(*) FROM t WHERE a=1234", -1, &st, NULL), SQLITE_OK);
	CHECK_EQ(sqlite3_step(st), SQLITE_ROW);
	CHECK_EQ(sqlite3_column_int(st, 0), 1);
	sqlite3_finalize(st);

	// a missing file is not created by a read-only open, and nothing leaks
	char missing[320];
	snprintf(missing, sizeof missing, "%s/missing.db", g_dir);
	CHECK_EQ(sqlitedbg_open_server(missing, 0, &srv), SQLITE_CANTOPEN);
	CHECK(srv == NULL);
	CHECK_EQ(sqlitedbg_open_server(missing, 1, &srv), SQLITE_CANTOPEN);
	CHECK(srv == NULL);

	// the flag is per thread and per open: an app connection opened after is listed
	sqlite3 *app = open_app(":memory:");
	CHECK_EQ(list_conns(&l), before + 1);
	CHECK_EQ(sqlite3_close(app), SQLITE_OK);
}

static int always_stop(void *unused) {
	(void)unused;
	return 1;
}

static int never_stop(void *unused) {
	(void)unused;
	return 0;
}

static int stop_after_two(void *calls) { return ++*(int *)calls > 2; }

// Counts statements run on a connection whose SQL names one of expert's sampling functions.
static int sampling_trace(unsigned type, void *count, void *stmt, void *unused) {
	(void)unused;
	if (type == SQLITE_TRACE_STMT) {
		const char *sql = sqlite3_sql((sqlite3_stmt *)stmt);
		if (sql && strstr(sql, "sqlite_expert_")) ++*(int *)count;
	}
	return 0;
}

// suggest_indexes: ext/expert on a read-only server connection (ADFA-7301).
static void test_expert(void) {
	exec_ok(g_main, "CREATE TABLE IF NOT EXISTS orders(id INTEGER PRIMARY KEY, customer INTEGER, total REAL)");
	exec_ok(g_main, "CREATE TABLE IF NOT EXISTS lines(id INTEGER PRIMARY KEY, sku TEXT)");
	exec_ok(g_main, "CREATE INDEX IF NOT EXISTS lines_sku ON lines(sku)");
	listing l;
	size_t before = list_conns(&l);
	sqlite3 *srv = NULL;
	CHECK_EQ(sqlitedbg_open_server(g_db_path, 0, &srv), SQLITE_OK);
	exec_ok(g_main, "INSERT INTO orders(customer, total) VALUES(1, 2.5), (2, 3.5)");
	uint64_t cur = cursor_now();
	// sampling would read the app's rows on srv with expert's sqlite_expert_rem and _sample functions
	int sampling = 0;
	CHECK_EQ(sqlite3_trace_v2(srv, SQLITE_TRACE_STMT, sampling_trace, &sampling), SQLITE_OK);

	sqlite3expert *ex = NULL;
	char *err = NULL;
	CHECK_EQ(sqlitedbg_expert_run(srv, "SELECT * FROM orders WHERE customer = 5; SELECT id FROM lines WHERE sku = 'a'", 0,
	                              never_stop, NULL, &ex, &err),
	         SQLITE_OK);
	CHECK(err == NULL);
	CHECK(ex != NULL);
	if (ex) {
		CHECK_EQ(sqlite3_expert_count(ex), 2);
		const char *idx0 = sqlite3_expert_report(ex, 0, EXPERT_REPORT_INDEXES);
		const char *idx1 = sqlite3_expert_report(ex, 1, EXPERT_REPORT_INDEXES);
		const char *plan0 = sqlite3_expert_report(ex, 0, EXPERT_REPORT_PLAN);
		CHECK(idx0 && strstr(idx0, "CREATE INDEX") && strstr(idx0, "orders(customer)"));
		CHECK(idx1 == NULL);  // lines_sku covers it: no suggestion (the shell prints "(no new indexes)")
		CHECK(plan0 && strstr(plan0, "USING"));
		const char *sql0 = sqlite3_expert_report(ex, 0, EXPERT_REPORT_SQL);
		CHECK(sql0 && strstr(sql0, "customer = 5"));
		// while it is open, its two in-memory connections are not the app's
		CHECK_EQ(list_conns(&l), before);
		sqlite3_expert_destroy(ex);
	}
	CHECK_EQ(sampling, 0);  // no row of the app's data was read
	sqlite3_trace_v2(srv, 0, NULL, NULL);
	// nothing was traced: expert's statements ran on its own connections, never on the app's
	batch b;
	read_all(cur, &b);
	CHECK_EQ(b.count, 0);
	batch_free(&b);
	// the server connection has no temp table, no new function, and is still read-only
	sqlite3_stmt *st;
	CHECK_EQ(sqlite3_prepare_v2(srv, "SELECT count(*) FROM temp.sqlite_schema", -1, &st, NULL), SQLITE_OK);
	CHECK_EQ(sqlite3_step(st), SQLITE_ROW);
	CHECK_EQ(sqlite3_column_int(st, 0), 0);
	sqlite3_finalize(st);
	CHECK(sqlite3_prepare_v2(srv, "SELECT sqlite_expert_rem(1, 1)", -1, &st, NULL) != SQLITE_OK);
	CHECK_EQ(step_all(srv, "INSERT INTO orders(customer) VALUES(1)"), SQLITE_AUTH);

	// errors come back with SQLite's message; the time limit stops the analysis
	CHECK(sqlitedbg_expert_run(srv, "SELECT * FROM no_such_table", 0, never_stop, NULL, &ex, &err) != SQLITE_OK);
	CHECK(ex == NULL);
	CHECK(err && strstr(err, "no_such_table"));
	sqlite3_free(err);
	err = NULL;
	// only read statements can be analysed: expert prepares each on srv, whose authorizer refuses a write
	static const char *const writes[] = {"UPDATE orders SET total = 1 WHERE customer = 5", "DELETE FROM orders WHERE customer = 5",
	                                     "INSERT INTO orders(customer) VALUES(5)"};
	for (size_t i = 0; i < sizeof writes / sizeof writes[0]; i++) {
		CHECK(sqlitedbg_expert_run(srv, writes[i], 0, never_stop, NULL, &ex, &err) != SQLITE_OK);
		CHECK(ex == NULL);
		CHECK(err && strstr(err, "not authorized"));
		sqlite3_free(err);
		err = NULL;
	}
	CHECK(sqlitedbg_expert_run(srv, "SELECT * FROM orders WHERE customer = 5", 0, always_stop, NULL, &ex, &err) != SQLITE_OK);
	CHECK(ex == NULL);
	sqlite3_free(err);
	err = NULL;
	// The deadline passes during the analysis, where each of expert's statements on this small schema runs under the
	// handler's 1000 steps: the check after it still reports SQLITE_INTERRUPT (review of #2323, R1). The first two
	// calls are the checks before sqlite3_expert_sql and sqlite3_expert_analyze.
	int calls = 0;
	CHECK_EQ(sqlitedbg_expert_run(srv, "SELECT * FROM orders WHERE customer = 5", 0, stop_after_two, &calls, &ex, &err),
	         SQLITE_INTERRUPT);
	CHECK(ex == NULL);
	CHECK(err == NULL);
	CHECK(calls >= 3);
	sqlite3_free(err);
	err = NULL;

	// sample > 0 reads the rows on srv (the opt-in), and still leaves nothing behind on it
	sampling = 0;
	CHECK_EQ(sqlite3_trace_v2(srv, SQLITE_TRACE_STMT, sampling_trace, &sampling), SQLITE_OK);
	CHECK_EQ(sqlitedbg_expert_run(srv, "SELECT * FROM orders WHERE customer = 5", 100, never_stop, NULL, &ex, &err), SQLITE_OK);
	CHECK(sampling > 0);
	sqlite3_trace_v2(srv, 0, NULL, NULL);
	sqlite3_expert_destroy(ex);
	CHECK_EQ(sqlite3_prepare_v2(srv, "SELECT count(*) FROM temp.sqlite_schema", -1, &st, NULL), SQLITE_OK);
	CHECK_EQ(sqlite3_step(st), SQLITE_ROW);
	CHECK_EQ(sqlite3_column_int(st, 0), 0);
	sqlite3_finalize(st);
	CHECK(sqlite3_prepare_v2(srv, "SELECT sqlite_expert_rem(1, 1)", -1, &st, NULL) != SQLITE_OK);
	CHECK_EQ(list_conns(&l), before);

	// sample 50 on a table big enough for the sample to matter: suggestions come back, the sampling reads run on srv, and
	// afterwards srv has neither expert's two functions nor anything in temp, and still reads and refuses writes
	exec_ok(g_main, "CREATE TABLE samp(id INTEGER PRIMARY KEY, a INTEGER, b INTEGER)");
	exec_ok(g_main,
	        "WITH RECURSIVE c(x) AS (SELECT 1 UNION ALL SELECT x + 1 FROM c WHERE x < 5000) "
	        "INSERT INTO samp SELECT x, x % 500, x % 7 FROM c");
	sampling = 0;
	CHECK_EQ(sqlite3_trace_v2(srv, SQLITE_TRACE_STMT, sampling_trace, &sampling), SQLITE_OK);
	CHECK_EQ(sqlitedbg_expert_run(srv, "SELECT * FROM samp WHERE a = 7 AND b = 3", 50, never_stop, NULL, &ex, &err), SQLITE_OK);
	CHECK(sampling > 0);
	sqlite3_trace_v2(srv, 0, NULL, NULL);
	CHECK(ex != NULL);
	if (ex) {
		CHECK_EQ(sqlite3_expert_count(ex), 1);
		const char *idx = sqlite3_expert_report(ex, 0, EXPERT_REPORT_INDEXES);
		CHECK(idx && strstr(idx, "CREATE INDEX") && strstr(idx, "samp("));
		CHECK(sqlite3_expert_report(ex, 0, EXPERT_REPORT_PLAN) != NULL);
		sqlite3_expert_destroy(ex);
	}
	CHECK_EQ(sqlite3_prepare_v2(srv, "SELECT count(*) FROM temp.sqlite_schema", -1, &st, NULL), SQLITE_OK);
	CHECK_EQ(sqlite3_step(st), SQLITE_ROW);
	CHECK_EQ(sqlite3_column_int(st, 0), 0);
	sqlite3_finalize(st);
	CHECK_EQ(sqlite3_prepare_v2(srv, "SELECT count(*) FROM temp.sqlite_master", -1, &st, NULL), SQLITE_OK);
	CHECK_EQ(sqlite3_step(st), SQLITE_ROW);
	CHECK_EQ(sqlite3_column_int(st, 0), 0);
	sqlite3_finalize(st);
	CHECK(sqlite3_prepare_v2(srv, "SELECT sqlite_expert_rem(1, 1)", -1, &st, NULL) != SQLITE_OK);
	CHECK(sqlite3_prepare_v2(srv, "SELECT sqlite_expert_sample(1)", -1, &st, NULL) != SQLITE_OK);
	CHECK_EQ(step_all(srv, "SELECT count(*) FROM samp"), SQLITE_DONE);
	CHECK_EQ(step_all(srv, "INSERT INTO samp(a) VALUES(1)"), SQLITE_AUTH);
	CHECK_EQ(list_conns(&l), before);
	exec_ok(g_main, "DROP TABLE samp");

	CHECK_EQ(sqlite3_close_v2(srv), SQLITE_OK);
	CHECK_EQ(list_conns(&l), before);
}

static int binary_collation(void *unused, int n1, const void *a, int n2, const void *b) {
	(void)unused;
	int c = memcmp(a, b, n1 < n2 ? n1 : n2);
	return c ? c : n1 - n2;
}

// Fixes that came with ext/expert from SQLite 3.55.0 (CodeRabbit on #2323, ADFA-7301).
static void test_expert_upstream_fixes(void) {
	sqlite3 *srv = NULL;
	sqlite3expert *ex = NULL;
	char *err = NULL;

	// A table name that starts with a digit is quoted in the candidate (3.49.1 wrote CREATE INDEX ... ON 1t(a), which
	// does not parse, and the run failed).
	exec_ok(g_main, "CREATE TABLE \"1t\"(id INTEGER PRIMARY KEY, a INTEGER)");
	CHECK_EQ(sqlitedbg_open_server(g_db_path, 0, &srv), SQLITE_OK);
	int rc = sqlitedbg_expert_run(srv, "SELECT * FROM \"1t\" WHERE a = 5", 0, never_stop, NULL, &ex, &err);
	if (rc != SQLITE_OK) fprintf(stderr, "  digit table: %s\n", err ? err : "?");
	CHECK_EQ(rc, SQLITE_OK);
	if (ex) {
		const char *idx = sqlite3_expert_report(ex, 0, EXPERT_REPORT_INDEXES);
		CHECK(idx && strstr(idx, "ON \"1t\"(a)"));
		sqlite3_expert_destroy(ex);
		ex = NULL;
	}
	sqlite3_free(err);
	err = NULL;
	CHECK_EQ(sqlite3_close_v2(srv), SQLITE_OK);
	exec_ok(g_main, "DROP TABLE \"1t\"");

	// Schema text runs on expert's connection as one CREATE statement only. With PRAGMA writable_schema an app can
	// store more than one statement there; SQLite itself runs only the first, and 3.49.1's expert ran them all, here
	// an ATTACH that creates a file.
	char path[400], attached[400];
	snprintf(path, sizeof path, "%s/doctored.db", g_dir);
	snprintf(attached, sizeof attached, "%s/attached-by-expert.db", g_dir);
	sqlite3 *app = open_app(path);
	exec_ok(app, "CREATE TABLE d(id INTEGER PRIMARY KEY, a INTEGER)");
	exec_ok(app, "PRAGMA writable_schema=ON");
	char *doctor = sqlite3_mprintf("UPDATE sqlite_schema SET sql = 'CREATE TABLE d(id INTEGER PRIMARY KEY, a INTEGER); "
	                               "ATTACH ''%q'' AS z' WHERE name = 'd'",
	                               attached);
	exec_ok(app, doctor);
	sqlite3_free(doctor);
	CHECK_EQ(sqlite3_close(app), SQLITE_OK);
	CHECK_EQ(sqlitedbg_open_server(path, 0, &srv), SQLITE_OK);
	rc = sqlitedbg_expert_run(srv, "SELECT * FROM d WHERE a = 5", 0, never_stop, NULL, &ex, &err);
	if (rc != SQLITE_OK) fprintf(stderr, "  doctored schema: %s\n", err ? err : "?");
	CHECK_EQ(rc, SQLITE_OK);
	struct stat sb;
	CHECK(stat(attached, &sb) != 0);
	sqlite3_expert_destroy(ex);
	ex = NULL;
	sqlite3_free(err);
	err = NULL;
	CHECK_EQ(sqlite3_close_v2(srv), SQLITE_OK);

	// A one-character collation name: 3.49.1 allocated a byte short for the constraint and its name, which the
	// exact-size test allocator lets AddressSanitizer see.
	exec_ok(g_main, "CREATE TABLE coll(id INTEGER PRIMARY KEY, a TEXT)");
	CHECK_EQ(sqlitedbg_open_server(g_db_path, 0, &srv), SQLITE_OK);
	// expert checks each statement on srv too, so srv needs the collation (an app registers its own)
	CHECK_EQ(sqlite3_create_collation(srv, "x", SQLITE_UTF8, NULL, binary_collation), SQLITE_OK);
	rc = sqlitedbg_expert_run(srv, "SELECT * FROM coll WHERE a = 'q' COLLATE x", 0, never_stop, NULL, &ex, &err);
	if (rc != SQLITE_OK) fprintf(stderr, "  one-character collation: %s\n", err ? err : "?");
	CHECK_EQ(rc, SQLITE_OK);
	if (ex) {
		const char *idx = sqlite3_expert_report(ex, 0, EXPERT_REPORT_INDEXES);
		CHECK(idx && strstr(idx, "COLLATE x"));
		sqlite3_expert_destroy(ex);
	}
	sqlite3_free(err);
	CHECK_EQ(sqlite3_close_v2(srv), SQLITE_OK);
	exec_ok(g_main, "DROP TABLE coll");
}

// Each of these would let a client keep a lock on the app's database (ADFA-7135 review, H3).
static void test_server_holds_no_locks(void) {
	static const char *const denied[] = {
		"BEGIN",
		"BEGIN IMMEDIATE",
		"BEGIN EXCLUSIVE",
		"COMMIT",
		"END",
		"ROLLBACK",
		"SAVEPOINT s",
		"PRAGMA locking_mode=EXCLUSIVE",
		"PRAGMA locking_mode",
		"PRAGMA busy_timeout=60000",
		"PRAGMA busy_timeout",
		// process-wide settings that would reach the app's own connections
		"PRAGMA hard_heap_limit=1000000000",
		"PRAGMA hard_heap_limit",
		"PRAGMA soft_heap_limit=1000000000",
		"PRAGMA soft_heap_limit",
		"PRAGMA temp_store_directory='/tmp'",
		// ADFA-7298: also refused on a writable connection, as they reach the app or its file format
		"RELEASE s",
		"ATTACH ':memory:' AS m",
		"PRAGMA query_only=1",
		"PRAGMA writable_schema=1",
		"PRAGMA journal_mode=DELETE",
		"PRAGMA schema_version=1",
	};
	// the same on a read-only and on a writable connection (ADFA-7298)
	for (size_t i = 0; i < 2 * (sizeof denied / sizeof denied[0]); i++) {
		int writable = i % 2;
		const char *sql = denied[i / 2];
		sqlite3 *srv = NULL;
		CHECK_EQ(sqlitedbg_open_server(g_db_path, writable, &srv), SQLITE_OK);
		int rc = step_all(srv, sql);
		if (rc != SQLITE_AUTH) fprintf(stderr, "not refused (writable %d): %s (%d)\n", writable, sql, rc);
		CHECK_EQ(rc, SQLITE_AUTH);
		// a read on the same connection, then the app must still be able to write
		CHECK_EQ(step_all(srv, "SELECT count(*) FROM t"), SQLITE_DONE);
		char *err = NULL;
		rc = sqlite3_exec(g_main, "INSERT INTO t VALUES(4242)", NULL, NULL, &err);
		if (rc != SQLITE_OK) fprintf(stderr, "app write after \"%s\": %s\n", sql, err ? err : "?");
		sqlite3_free(err);
		CHECK_EQ(rc, SQLITE_OK);
		exec_ok(g_main, "DELETE FROM t WHERE a=4242");
		CHECK_EQ(sqlite3_close_v2(srv), SQLITE_OK);
	}

	// an ordinary read leaves the server connection with no lock and in autocommit
	sqlite3 *srv = NULL;
	CHECK_EQ(sqlitedbg_open_server(g_db_path, 0, &srv), SQLITE_OK);
	CHECK_EQ(step_all(srv, "SELECT * FROM t"), SQLITE_DONE);
	CHECK_EQ(sqlite3_get_autocommit(srv), 1);
	exec_ok(g_main, "INSERT INTO t VALUES(4243)");
	exec_ok(g_main, "DELETE FROM t WHERE a=4243");
	CHECK_EQ(sqlite3_close_v2(srv), SQLITE_OK);
}

// The first column of the first row of a statement, or -1.
static long long first_int(sqlite3 *db, const char *sql) {
	sqlite3_stmt *st;
	long long v = -1;
	if (sqlite3_prepare_v2(db, sql, -1, &st, NULL) != SQLITE_OK) return -1;
	if (sqlite3_step(st) == SQLITE_ROW) v = sqlite3_column_int64(st, 0);
	sqlite3_finalize(st);
	return v;
}

// ADFA-7298 review: SQLite applies a flag PRAGMA while it prepares the statement, so a PRAGMA with an
// argument is refused unless it is a read of a table, an index or a check limit (or user_version on a
// writable connection), and the setting is left as it was.
static void test_server_pragma_allowlist(void) {
	char path[320];
	snprintf(path, sizeof path, "%s/pragmas.db", g_dir);
	sqlite3 *app = open_app(path);
	exec_ok(app, "CREATE TABLE pt(a INTEGER CHECK(a > 0))");
	exec_ok(app, "CREATE INDEX pi ON pt(a)");
	// settings whose value changes at prepare time, and others that only tune the connection
	static const char *const settings[] = {
		"PRAGMA foreign_keys = OFF",
		"PRAGMA foreign_keys(0)",
		"PRAGMA ignore_check_constraints = 1",
		"PRAGMA recursive_triggers = 1",
		"PRAGMA reverse_unordered_selects = 1",
		"PRAGMA cache_size = 1",
		"PRAGMA temp_store = 2",
		"PRAGMA mmap_size = 0",
		"PRAGMA application_id = 5",
	};
	static const char *const flags[] = {"foreign_keys", "ignore_check_constraints", "recursive_triggers",
	                                    "reverse_unordered_selects", "cache_size", "temp_store", "mmap_size",
	                                    "application_id"};
	for (int writable = 0; writable < 2; writable++) {
		sqlite3 *srv = NULL;
		CHECK_EQ(sqlitedbg_open_server(path, writable, &srv), SQLITE_OK);
		long long before[sizeof flags / sizeof flags[0]];
		char sql[64];
		for (size_t i = 0; i < sizeof flags / sizeof flags[0]; i++) {
			snprintf(sql, sizeof sql, "PRAGMA %s", flags[i]);
			before[i] = first_int(srv, sql);
		}
		for (size_t i = 0; i < sizeof settings / sizeof settings[0]; i++) {
			int rc = step_all(srv, settings[i]);
			if (rc != SQLITE_AUTH) fprintf(stderr, "not refused (writable %d): %s (%d)\n", writable, settings[i], rc);
			CHECK_EQ(rc, SQLITE_AUTH);
		}
		for (size_t i = 0; i < sizeof flags / sizeof flags[0]; i++) {
			snprintf(sql, sizeof sql, "PRAGMA %s", flags[i]);
			long long now = first_int(srv, sql);
			if (now != before[i]) fprintf(stderr, "changed (writable %d): %s\n", writable, flags[i]);
			CHECK_EQ(now, before[i]);
		}
		if (writable) {
			// ignore_check_constraints stayed off: a CHECK violation still fails
			CHECK_EQ(step_all(srv, "INSERT INTO pt VALUES(-1)"), SQLITE_CONSTRAINT);
			CHECK_EQ(step_all(srv, "INSERT INTO pt VALUES(1)"), SQLITE_DONE);
			CHECK_EQ(step_all(srv, "DELETE FROM pt"), SQLITE_DONE);
			// user_version is the one setting that runs
			CHECK_EQ(step_all(srv, "PRAGMA user_version = 7"), SQLITE_DONE);
			CHECK_EQ(first_int(srv, "PRAGMA user_version"), 7);
			CHECK_EQ(step_all(srv, "PRAGMA user_version(0)"), SQLITE_DONE);
		} else {
			CHECK_EQ(step_all(srv, "PRAGMA user_version = 7"), SQLITE_AUTH);
			CHECK_EQ(first_int(srv, "PRAGMA user_version"), 0);
		}
		// the reads a client needs to read a schema, with or without an argument
		static const char *const reads[] = {
			"PRAGMA table_info(pt)",
			"PRAGMA table_xinfo(pt)",
			"PRAGMA table_list(pt)",
			"PRAGMA table_list",
			"PRAGMA index_list(pt)",
			"PRAGMA index_info(pi)",
			"PRAGMA index_xinfo(pi)",
			"PRAGMA foreign_key_list(pt)",
			"PRAGMA foreign_key_check(pt)",
			"PRAGMA foreign_key_check",
			"PRAGMA quick_check",
			"PRAGMA quick_check(5)",
			"PRAGMA integrity_check(5)",
			"PRAGMA main.table_info(pt)",
			"PRAGMA foreign_keys",
			"PRAGMA journal_mode",
			"PRAGMA page_count",
			"PRAGMA user_version",
			"SELECT * FROM pragma_table_info('pt')",
			"SELECT * FROM pragma_index_list('pt')",
			"SELECT * FROM pragma_integrity_check",
			"SELECT * FROM pragma_foreign_keys",
		};
		for (size_t i = 0; i < sizeof reads / sizeof reads[0]; i++) {
			int rc = step_all(srv, reads[i]);
			if (rc != SQLITE_DONE) fprintf(stderr, "read refused (writable %d): %s (%d)\n", writable, reads[i], rc);
			CHECK_EQ(rc, SQLITE_DONE);
		}
		// a table-valued PRAGMA function is authorized as the PRAGMA it runs, so it cannot set one
		CHECK(step_all(srv, "SELECT * FROM pragma_cache_size(1)") != SQLITE_DONE);
		CHECK_EQ(first_int(srv, "PRAGMA cache_size"), before[4]);
		CHECK_EQ(sqlite3_close_v2(srv), SQLITE_OK);
	}
	CHECK_EQ(sqlite3_close(app), SQLITE_OK);
}

// ADFA-7298 review: a writable server connection enforces foreign keys, whatever the app's connection does.
static void test_server_foreign_keys(void) {
	char path[320];
	snprintf(path, sizeof path, "%s/fk.db", g_dir);
	sqlite3 *app = open_app(path);
	// SQLite's default here (no SQLITE_DEFAULT_FOREIGN_KEYS in the build): off
	CHECK_EQ(first_int(app, "PRAGMA foreign_keys"), 0);
	exec_ok(app, "CREATE TABLE parent(id INTEGER PRIMARY KEY)");
	exec_ok(app, "CREATE TABLE child(id INTEGER PRIMARY KEY, p INTEGER REFERENCES parent(id) ON DELETE CASCADE)");
	exec_ok(app, "INSERT INTO parent VALUES(1)");
	exec_ok(app, "INSERT INTO child VALUES(10, 1)");

	sqlite3 *srv = NULL;
	CHECK_EQ(sqlitedbg_open_server(path, 1, &srv), SQLITE_OK);
	CHECK_EQ(first_int(srv, "PRAGMA foreign_keys"), 1);
	CHECK_EQ(step_all(srv, "INSERT INTO child VALUES(11, 99)"), SQLITE_CONSTRAINT);
	CHECK_EQ(first_int(app, "SELECT count(*) FROM child WHERE id = 11"), 0);
	CHECK_EQ(step_all(srv, "DELETE FROM parent WHERE id = 1"), SQLITE_DONE);
	CHECK_EQ(first_int(app, "SELECT count(*) FROM child"), 0);
	// the app's own connection is untouched, and a read-only server connection does not enforce
	CHECK_EQ(first_int(app, "PRAGMA foreign_keys"), 0);
	CHECK_EQ(sqlite3_close_v2(srv), SQLITE_OK);
	CHECK_EQ(sqlitedbg_open_server(path, 0, &srv), SQLITE_OK);
	CHECK_EQ(first_int(srv, "PRAGMA foreign_keys"), 0);
	CHECK_EQ(sqlite3_close_v2(srv), SQLITE_OK);
	CHECK_EQ(sqlite3_close(app), SQLITE_OK);
}

extern int (*const sqlitedbg_test_server_authorizer)(void *, int, const char *, const char *, const char *,
                                                     const char *);  // sqlitedbg.c, built with SQLITEDBG_TEST

// The backstop for a transaction left open on a server connection (ADFA-7135 review, F37): the
// authorizer refuses ROLLBACK like any transaction statement, so sqlitedbg_end_transaction's own has
// to get past it, and only that one.
static void test_server_ends_transaction(void) {
	sqlite3 *srv = NULL;
	CHECK_EQ(sqlitedbg_open_server(g_db_path, 0, &srv), SQLITE_OK);
	CHECK_EQ(sqlitedbg_end_transaction(srv), SQLITE_OK);  // none open
	CHECK_EQ(sqlite3_get_autocommit(srv), 1);

	// a transaction opened past the authorizer, as a hole in it would leave one, holding a read lock
	CHECK_EQ(sqlite3_set_authorizer(srv, NULL, NULL), SQLITE_OK);
	CHECK_EQ(step_all(srv, "BEGIN"), SQLITE_DONE);
	CHECK_EQ(step_all(srv, "SELECT count(*) FROM t"), SQLITE_DONE);
	CHECK_EQ(sqlite3_set_authorizer(srv, sqlitedbg_test_server_authorizer, NULL), SQLITE_OK);
	CHECK_EQ(sqlite3_get_autocommit(srv), 0);
	CHECK_EQ(sqlite3_exec(g_main, "INSERT INTO t VALUES(4244)", NULL, NULL, NULL), SQLITE_BUSY);

	// the client still cannot end it or open another
	CHECK_EQ(step_all(srv, "ROLLBACK"), SQLITE_AUTH);
	CHECK_EQ(step_all(srv, "COMMIT"), SQLITE_AUTH);
	CHECK_EQ(step_all(srv, "BEGIN"), SQLITE_AUTH);
	CHECK_EQ(sqlite3_get_autocommit(srv), 0);

	CHECK_EQ(sqlitedbg_end_transaction(srv), SQLITE_OK);
	CHECK_EQ(sqlite3_get_autocommit(srv), 1);
	exec_ok(g_main, "INSERT INTO t VALUES(4244)");
	exec_ok(g_main, "DELETE FROM t WHERE a=4244");

	// the exemption ends with the call
	CHECK_EQ(step_all(srv, "BEGIN"), SQLITE_AUTH);
	CHECK_EQ(step_all(srv, "ROLLBACK"), SQLITE_AUTH);
	CHECK_EQ(step_all(srv, "SELECT count(*) FROM t"), SQLITE_DONE);
	CHECK_EQ(sqlite3_close_v2(srv), SQLITE_OK);
}

typedef struct locker {
	char path[320];
	atomic_int locked, release;
} locker;

// An app connection that holds an exclusive lock (rollback-journal mode) until told to release it.
static void *locker_main(void *arg) {
	locker *l = arg;
	sqlite3 *db = open_app(l->path);
	exec_ok(db, "BEGIN EXCLUSIVE");
	atomic_store(&l->locked, 1);
	while (!atomic_load(&l->release)) usleep(1000);
	exec_ok(db, "COMMIT");
	sqlite3_close(db);
	return NULL;
}

static double since_ms(const struct timespec *t0) {
	struct timespec t1;
	clock_gettime(CLOCK_MONOTONIC, &t1);
	return (t1.tv_sec - t0->tv_sec) * 1e3 + (t1.tv_nsec - t0->tv_nsec) / 1e6;
}

static void *release_later(void *arg) {
	usleep(500 * 1000);
	atomic_store(&((locker *)arg)->release, 1);
	return NULL;
}

// A server read waits for the app's lock (rollback-journal mode) instead of failing at once.
static void test_server_waits_for_locks(void) {
	locker l = {0};
	snprintf(l.path, sizeof l.path, "%s/journal.db", g_dir);
	sqlite3 *app = open_app(l.path);
	exec_ok(app, "PRAGMA journal_mode=DELETE");
	exec_ok(app, "CREATE TABLE j(a); INSERT INTO j VALUES(1)");
	sqlite3_close(app);

	// the lock is released after 500 ms: the read waits, then succeeds
	pthread_t holder, releaser;
	pthread_create(&holder, NULL, locker_main, &l);
	while (!atomic_load(&l.locked)) usleep(1000);
	sqlite3 *srv = NULL;
	CHECK_EQ(sqlitedbg_open_server(l.path, 0, &srv), SQLITE_OK);
	struct timespec t0;
	clock_gettime(CLOCK_MONOTONIC, &t0);
	pthread_create(&releaser, NULL, release_later, &l);
	CHECK_EQ(step_all(srv, "SELECT * FROM j"), SQLITE_DONE);
	double waited = since_ms(&t0);
	CHECK(waited >= 300);
	CHECK(waited < SQLITEDBG_SERVER_BUSY_MS);
	pthread_join(releaser, NULL);
	pthread_join(holder, NULL);
	CHECK_EQ(sqlite3_close_v2(srv), SQLITE_OK);

	// a lock held past the timeout gives SQLITE_BUSY after about that long, not at once
	atomic_store(&l.locked, 0);
	atomic_store(&l.release, 0);
	pthread_create(&holder, NULL, locker_main, &l);
	while (!atomic_load(&l.locked)) usleep(1000);
	CHECK_EQ(sqlitedbg_open_server(l.path, 0, &srv), SQLITE_OK);
	clock_gettime(CLOCK_MONOTONIC, &t0);
	CHECK_EQ(step_all(srv, "SELECT * FROM j"), SQLITE_BUSY);
	waited = since_ms(&t0);
	CHECK(waited >= SQLITEDBG_SERVER_BUSY_MS - 500);
	CHECK(waited < SQLITEDBG_SERVER_BUSY_MS + 2000);
	atomic_store(&l.release, 1);
	pthread_join(holder, NULL);
	CHECK_EQ(step_all(srv, "SELECT * FROM j"), SQLITE_DONE);
	CHECK_EQ(sqlite3_close_v2(srv), SQLITE_OK);
}

typedef struct worker {
	int index;
	atomic_int *stop;
	long long stmts, closes;
	long long row_stmts;  // statements that return one row: each adds at most one row event
	int failed;
} worker;

static void *worker_main(void *arg) {
	worker *w = arg;
	sqlite3 *db = NULL;
	if (sqlite3_open(":memory:", &db) != SQLITE_OK) {
		w->failed = 1;
		return NULL;
	}
	sqlite3_stmt *st;
	sqlite3_exec(db, "CREATE TABLE w(a, b)", NULL, NULL, NULL);
	w->stmts++;
	long long n = 0;
	while (!atomic_load(w->stop)) {
		if (sqlite3_prepare_v2(db, "INSERT INTO w VALUES(?, ?)", -1, &st, NULL) != SQLITE_OK) {
			w->failed = 1;
			break;
		}
		sqlite3_bind_int64(st, 1, n);
		sqlite3_bind_text(st, 2, "value", -1, SQLITE_STATIC);
		if (sqlite3_step(st) != SQLITE_DONE) w->failed = 1;
		sqlite3_finalize(st);
		w->stmts++;
		if (n % 7 == 0) {
			if (sqlite3_exec(db, "SELECT count(*) FROM w", NULL, NULL, NULL) != SQLITE_OK) w->failed = 1;
			w->stmts++;
			w->row_stmts++;
		}
		if (n % 50 == 0) {
			// connection churn beside the other threads' statements
			sqlite3 *extra = NULL;
			if (sqlite3_open(":memory:", &extra) != SQLITE_OK) {
				w->failed = 1;
				break;
			}
			if (sqlite3_exec(extra, "SELECT 1", NULL, NULL, NULL) != SQLITE_OK) w->failed = 1;
			w->stmts++;
			w->row_stmts++;
			if (sqlite3_close(extra) != SQLITE_OK) w->failed = 1;
			w->closes++;
		}
		n++;
	}
	if (sqlite3_close(db) != SQLITE_OK) w->failed = 1;
	w->closes++;
	return NULL;
}

typedef struct reader {
	atomic_int *stop;
	uint64_t first;  // read from here: the earlier tests' events have triggers and nested statements
	int failed;
	long long reads;
} reader;

static void list_noop(void *context, const sqlitedbg_connection *c) {
	(void)context;
	if (c->id == 0 || !c->path) *(int *)context = 1;
}

// The last STATEMENT's execution id seen on each connection (by id modulo the table size), to check
// that every ROW and PROFILE carries its connection's current one.
#define RUNS 256
typedef struct run_table {
	uint64_t conn[RUNS], run[RUNS];
} run_table;

static void *reader_main(void *arg) {
	reader *r = arg;
	static unsigned char buf[2048];
	uint64_t after = r->first;
	run_table runs;
	memset(&runs, 0, sizeof runs);
	while (!atomic_load(r->stop)) {
		sqlitedbg_read_result res;
		sqlitedbg_read_events(after, buf, sizeof buf, &res);
		if (res.dropped) memset(&runs, 0, sizeof runs);
		size_t off = 0;
		uint64_t prev = after;
		for (size_t i = 0; i < res.count; i++) {
			const sqlitedbg_event_record *rec = (const sqlitedbg_event_record *)(void *)(buf + off);
			if (rec->seq <= prev || rec->record_bytes % 8 || rec->kind < 1 || rec->kind > 4 ||
			    rec->record_bytes < sizeof *rec + rec->data_bytes)
				r->failed = 1;
			// The workers run statements one at a time on each connection, so a STATEMENT's id is its
			// seq, later than the connection's last, and its ROWs and PROFILE carry it. Events dropped
			// before this read can have taken the STATEMENT, so the table is only trusted after it.
			uint64_t slot = rec->connection_id % RUNS;
			if (rec->kind == SQLITEDBG_EVENT_STATEMENT) {
				if (rec->execution_id != rec->seq) r->failed = 1;
				if (runs.conn[slot] == rec->connection_id && runs.run[slot] >= rec->execution_id) r->failed = 1;
				runs.conn[slot] = rec->connection_id;
				runs.run[slot] = rec->execution_id;
			} else if (rec->kind == SQLITEDBG_EVENT_CLOSE) {
				if (rec->execution_id != 0) r->failed = 1;
			} else if (runs.conn[slot] == rec->connection_id && rec->execution_id != runs.run[slot]) {
				r->failed = 1;
			}
			prev = rec->seq;
			off += rec->record_bytes;
		}
		if (off != res.bytes) r->failed = 1;
		after = res.next;
		int bad = 0;
		sqlitedbg_each_connection(list_noop, &bad);
		if (bad) r->failed = 1;
		// row recording switched on and off while the workers' statements return rows
		sqlitedbg_set_row_capture(r->reads % 2 ? 4 : 0, 0, 0);
		sqlitedbg_set_client_connected(r->reads++ % 3 == 0);
	}
	sqlitedbg_set_client_connected(0);
	sqlitedbg_set_row_capture(0, 0, 0);
	return NULL;
}

static void test_threads(void) {
	listing l;
	size_t before = list_conns(&l);
	uint64_t cur = cursor_now();
	enum { N = 8 };
	pthread_t th[N], rt;
	worker w[N];
	reader rd;
	atomic_int stop = 0;
	memset(w, 0, sizeof w);
	memset(&rd, 0, sizeof rd);
	rd.stop = &stop;
	rd.first = cur;
	pthread_create(&rt, NULL, reader_main, &rd);
	for (int i = 0; i < N; i++) {
		w[i].index = i;
		w[i].stop = &stop;
		pthread_create(&th[i], NULL, worker_main, &w[i]);
	}
	struct timespec two = {2, 0};
	nanosleep(&two, NULL);
	atomic_store(&stop, 1);
	for (int i = 0; i < N; i++) pthread_join(th[i], NULL);
	pthread_join(rt, NULL);

	long long stmts = 0, closes = 0, row_stmts = 0;
	for (int i = 0; i < N; i++) {
		CHECK_EQ(w[i].failed, 0);
		stmts += w[i].stmts;
		closes += w[i].closes;
		row_stmts += w[i].row_stmts;
	}
	CHECK_EQ(rd.failed, 0);
	CHECK(stmts > 1000);
	// every thread's connections are gone, and every event made was numbered
	CHECK_EQ(list_conns(&l), before);
	batch b;
	read_all(0, &b);
	// two events per statement, one per close, and one per recorded row: at most one per row statement
	uint64_t made = b.next - cur, base = 2 * (uint64_t)stmts + (uint64_t)closes;
	CHECK(made >= base);
	CHECK(made <= base + (uint64_t)row_stmts);
	batch_free(&b);
	printf("  threads: %lld statements, %lld closes, %lld reads\n", stmts, closes, rd.reads);
}

// Fixture for EventDecoder's JVM test: a known run, as bytes plus a table of what they hold.

// A ROW event's data as text: "<columns>/<kept>|" and then each value, comma-separated, as a type
// letter (i, f, t, b, n), "*" if it was cut, ":" and the value: an integer in decimal, a float with
// %.17g, text as is, a blob in lowercase hex, nothing for NULL. Returns 0 if the data is malformed.
static int write_row_data(FILE *f, const unsigned char *d, size_t n) {
	sqlitedbg_row_header h;
	if (n < sizeof h) return 0;
	memcpy(&h, d, sizeof h);
	fprintf(f, "%u/%u|", h.columns, h.kept);
	size_t off = sizeof h;
	for (uint32_t i = 0; i < h.kept; i++) {
		sqlitedbg_row_value v;
		if (n - off < sizeof v) return 0;
		memcpy(&v, d + off, sizeof v);
		off += sizeof v;
		if (v.stored_bytes > n - off) return 0;
		const unsigned char *p = d + off;
		const char *letter = v.type == SQLITE_INTEGER ? "i" : v.type == SQLITE_FLOAT ? "f" : v.type == SQLITE_TEXT ? "t"
		                     : v.type == SQLITE_BLOB  ? "b" : "n";
		fprintf(f, "%s%s%s:", i ? "," : "", letter, v.cut ? "*" : "");
		if (v.type == SQLITE_INTEGER || v.type == SQLITE_FLOAT) {
			if (v.stored_bytes != 8) return 0;
			long long x;
			double y;
			memcpy(&x, p, 8);
			memcpy(&y, p, 8);
			if (v.type == SQLITE_INTEGER) fprintf(f, "%lld", x);
			else fprintf(f, "%.17g", y);
		} else if (v.type == SQLITE_TEXT) {
			fprintf(f, "%.*s", (int)v.stored_bytes, (const char *)p);
		} else if (v.type == SQLITE_BLOB) {
			for (uint32_t k = 0; k < v.stored_bytes; k++) fprintf(f, "%02x", p[k]);
		}
		off += v.stored_bytes;
	}
	return off == n;
}

// seq, kind, connection, thread, time, duration, flags, rows, changes, execution id, the four counters, then the
// SQL or the row data.
static int write_tsv_row(FILE *f, const sqlitedbg_event_record *r, const char *data) {
	fprintf(f, "%llu\t%u\t%llu\t%lld\t%lld\t%lld\t%u\t%lld\t%lld\t%llu\t%u\t%u\t%u\t%u\t", (unsigned long long)r->seq, r->kind,
	        (unsigned long long)r->connection_id, (long long)r->thread_id, (long long)r->time_ns,
	        (long long)r->duration_ns, r->flags, (long long)r->rows, (long long)r->changes,
	        (unsigned long long)r->execution_id, r->full_scan_steps, r->sorts, r->auto_index_rows, r->vm_steps);
	int ok = 1;
	if (r->kind == SQLITEDBG_EVENT_ROW) ok = write_row_data(f, (const unsigned char *)data, r->data_bytes);
	else fprintf(f, "%.*s", (int)r->data_bytes, data);
	fputc('\n', f);
	return ok;
}

static void run_fixture_scenario(void) {
	char sql[256];
	exec_ok(g_main, "CREATE TABLE fx(a)");
	sqlite3_stmt *st;
	CHECK_EQ(sqlite3_prepare_v2(g_main, "INSERT INTO fx VALUES(?)", -1, &st, NULL), SQLITE_OK);
	sqlite3_bind_int(st, 1, 5);
	sqlite3_step(st);
	sqlite3_reset(st);
	sqlitedbg_set_client_connected(1);
	sqlite3_bind_int(st, 1, 6);
	sqlite3_step(st);
	sqlite3_finalize(st);
	sqlitedbg_set_client_connected(0);
	exec_ok(g_main, "SELECT 'h\xC3\xA9llo \xE2\x82\xAC \xF0\x9F\x98\x80'");
	exec_ok(g_main, "CREATE TABLE fxlog(a)");
	exec_ok(g_main, "CREATE TRIGGER fxt AFTER INSERT ON fx BEGIN INSERT INTO fxlog VALUES(new.a); END");
	exec_ok(g_main, "INSERT INTO fx VALUES(1)");
	size_t n = (size_t)snprintf(sql, sizeof sql, "SELECT '");
	for (int i = 0; i < 25; i++) n += (size_t)snprintf(sql + n, sizeof sql - n, "\xE2\x82\xAC");
	snprintf(sql + n, sizeof sql - n, "'");
	exec_ok(g_main, sql);
	sqlite3 *c = open_app(":memory:");
	exec_ok(c, "SELECT 1");
	CHECK_EQ(sqlite3_close(c), SQLITE_OK);
	// recorded rows (ADFA-7296): every type, a text cut at 4 bytes, a blob over the 4-byte limit (only
	// its size kept), and a profile with its counts and ROWS_CUT; then a write's change count
	sqlitedbg_set_row_capture(1, 4, 1024);
	sqlitedbg_set_client_connected(1);
	exec_ok(g_main, "SELECT 7, 2.5, 'h\xC3\xA9llo', x'0a0b0c0d0e', NULL UNION ALL SELECT -9, -0.125, 'ab', x'', NULL");
	sqlitedbg_set_client_connected(0);
	sqlitedbg_set_row_capture(0, 0, 0);
	exec_ok(g_main, "DELETE FROM fxlog");
}

static unsigned char *slurp(const char *path, size_t *n) {
	FILE *f = fopen(path, "rb");
	if (!f) {
		perror(path);
		return NULL;
	}
	fseek(f, 0, SEEK_END);
	long len = ftell(f);
	fseek(f, 0, SEEK_SET);
	unsigned char *buf = malloc((size_t)len + 1);
	if (fread(buf, 1, (size_t)len, f) != (size_t)len) len = 0;
	buf[len] = 0;
	fclose(f);
	*n = (size_t)len;
	return buf;
}

// Walks records in bin and rewrites them as the table; used both to write and to check the fixture.
static int bin_to_tsv(const unsigned char *bin, size_t n, char **out) {
	size_t cap = 1 << 16;
	char *s = malloc(cap);
	FILE *f = fmemopen(s, cap, "w");
	size_t off = 0;
	int ok = 1;
	while (off < n) {
		const sqlitedbg_event_record *r = (const sqlitedbg_event_record *)(const void *)(bin + off);
		if (off + sizeof *r > n || r->record_bytes % 8 || off + r->record_bytes > n ||
		    r->record_bytes < sizeof *r + r->data_bytes) {
			ok = 0;
			break;
		}
		if (!write_tsv_row(f, r, (const char *)bin + off + sizeof *r)) {
			ok = 0;
			break;
		}
		off += r->record_bytes;
	}
	fclose(f);
	*out = s;
	return ok;
}

static void write_fixture(const char *bin_path, const char *tsv_path) {
	uint64_t cur = cursor_now();
	run_fixture_scenario();
	size_t cap = 1 << 16;
	unsigned char *buf = malloc(cap);
	sqlitedbg_read_result r;
	sqlitedbg_read_events(cur, buf, cap, &r);
	CHECK_EQ(r.dropped, 0);
	CHECK(r.count > 10);
	FILE *f = fopen(bin_path, "wb");
	CHECK(f != NULL);
	if (f) {
		fwrite(buf, 1, r.bytes, f);
		fclose(f);
	}
	char *tsv;
	CHECK(bin_to_tsv(buf, r.bytes, &tsv));
	f = fopen(tsv_path, "wb");
	CHECK(f != NULL);
	if (f) {
		fputs(tsv, f);
		fclose(f);
	}
	free(tsv);
	free(buf);
}

// The committed fixture still has the layout of the header: its table is what its bytes hold
static void check_fixture(const char *bin_path, const char *tsv_path) {
	size_t bn, tn;
	unsigned char *bin = slurp(bin_path, &bn);
	unsigned char *tsv = slurp(tsv_path, &tn);
	CHECK(bin && tsv);
	if (!bin || !tsv) return;
	char *again;
	CHECK(bin_to_tsv(bin, bn, &again));
	CHECK(strcmp(again, (char *)tsv) == 0);
	free(again);
	free(bin);
	free(tsv);
}

static void count_access(void *count, int verb, const char *table, const char *column, const char *within) {
	if (verb == SQLITEDBG_VERB_READ && strcmp(table, "ta") == 0 && column && strcmp(column, "a") == 0 && !within) ++*(int *)count;
}

// The authorizer it leaves on the connection must not change what the app's own statements do.
static void test_table_access(void) {
	static const uint16_t sql[] = {'S', 'E', 'L', 'E', 'C', 'T', ' ', 'a', ' ', 'F', 'R', 'O', 'M', ' ', 't', 'a'};
	sqlite3 *db = open_app(g_db_path);
	exec_ok(db, "CREATE TABLE ta(a); INSERT INTO ta VALUES(7)");
	sqlite3_stmt *cached;
	CHECK_EQ(sqlite3_prepare_v2(db, "SELECT a + ? FROM ta", -1, &cached, NULL), SQLITE_OK);
	CHECK_EQ(sqlite3_bind_int(cached, 1, 1), SQLITE_OK);
	for (int i = 0; i < 3; i++) {
		int count = 0;
		CHECK_EQ(sqlitedbg_table_access(db, sql, sizeof sql, count_access, &count), SQLITE_OK);
		CHECK_EQ(count, 1);
		CHECK_EQ(sqlite3_step(cached), SQLITE_ROW);
		CHECK_EQ(sqlite3_column_int(cached, 0), 8);
		CHECK_EQ(sqlite3_reset(cached), SQLITE_OK);
	}
	// compiled again once, for the first call only
	CHECK_EQ(sqlite3_stmt_status(cached, SQLITE_STMTSTATUS_REPREPARE, 0), 1);
	sqlite3_finalize(cached);
	// SQLite's own modules prepare such a PRAGMA inside ours, as FTS3 does as it connects a table
	static const uint16_t pragma[] = {'P', 'R', 'A', 'G', 'M', 'A', ' ', 'p', 'a', 'g', 'e', '_', 's', 'i', 'z', 'e'};
	static const uint16_t setting[] = {'P', 'R', 'A', 'G', 'M', 'A', ' ', 'c', 'a', 'c', 'h', 'e', '_', 's', 'i', 'z', 'e', '=', '9'};
	CHECK_EQ(sqlitedbg_table_access(db, pragma, sizeof pragma, count_access, NULL), SQLITE_OK);
	// Left out, but with no error: Android logs each one
	CHECK_EQ(sqlitedbg_table_access(db, setting, sizeof setting, count_access, NULL), SQLITE_OK);
	exec_ok(db, "PRAGMA cache_size = 100; DELETE FROM ta; DROP TABLE ta");
	CHECK_EQ(sqlite3_close(db), SQLITE_OK);
	CHECK_EQ(sqlitedbg_table_access(db, sql, sizeof sql, count_access, NULL), SQLITE_NOTFOUND);
}

static int64_t ms_now(void) {
	struct timespec ts;
	clock_gettime(CLOCK_MONOTONIC, &ts);
	return (int64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

typedef struct lock_waiter {
	sqlite3 *db;
	int rc;
	int64_t waited_ms;
	int done;  // atomic
} lock_waiter;

static void *write_once(void *p) {
	lock_waiter *w = (lock_waiter *)p;
	int64_t from = ms_now();
	w->rc = sqlite3_exec(w->db, "INSERT INTO tl VALUES(2)", NULL, NULL, NULL);
	w->waited_ms = ms_now() - from;
	__atomic_store_n(&w->done, 1, __ATOMIC_RELEASE);
	return NULL;
}

static int busy_timeout_of(sqlite3 *db) {
	sqlite3_stmt *st;
	int ms = -1;
	CHECK_EQ(sqlite3_prepare_v2(db, "PRAGMA busy_timeout", -1, &st, NULL), SQLITE_OK);
	if (sqlite3_step(st) == SQLITE_ROW) ms = sqlite3_column_int(st, 0);
	sqlite3_finalize(st);
	return ms;
}

static void sleep_ms(int ms) {
	struct timespec ts = {ms / 1000, (ms % 1000) * 1000000L};
	nanosleep(&ts, NULL);
}

static void test_pauses_and_locks(void) {
	sqlite3 *a = open_app(g_db_path), *b = open_app(g_db_path);
	exec_ok(a, "CREATE TABLE tl(x)");
	CHECK_EQ(sqlitedbg_transaction(a), 0);
	exec_ok(a, "BEGIN");
	CHECK_EQ(sqlitedbg_transaction(a), SQLITEDBG_TRANSACTION_OPEN);
	exec_ok(a, "SELECT * FROM tl");
	CHECK_EQ(sqlitedbg_transaction(a), SQLITEDBG_TRANSACTION_OPEN | SQLITEDBG_TRANSACTION_LOCKS);
	exec_ok(a, "INSERT INTO tl VALUES(1)");
	const int writing = SQLITEDBG_TRANSACTION_OPEN | SQLITEDBG_TRANSACTION_LOCKS | SQLITEDBG_TRANSACTION_WRITES;
	CHECK_EQ(sqlitedbg_transaction(a), writing);

	CHECK_EQ(sqlite3_busy_timeout(b, 200), SQLITE_OK);
	for (int i = 0; i < 2; i++) CHECK_EQ(sqlitedbg_wait_out_pauses(b, 1), SQLITE_OK);
	// with no pause it gives up as the app's timeout does
	lock_waiter w = {b, 0, 0, 0};
	write_once(&w);
	CHECK_EQ(w.rc, SQLITE_BUSY);
	CHECK(w.waited_ms >= 190 && w.waited_ms < 2000);
	CHECK_EQ(sqlitedbg_waited_out_ms(b), 0);

	// in a pause it waits on, and has the whole timeout left after it
	sqlitedbg_pause_with_locks(1);
	w.done = 0;
	pthread_t t;
	pthread_create(&t, NULL, write_once, &w);
	sleep_ms(900);
	CHECK(!__atomic_load_n(&w.done, __ATOMIC_ACQUIRE));
	sqlitedbg_pause_with_locks(0);
	sleep_ms(60);
	exec_ok(a, "COMMIT");
	pthread_join(t, NULL);
	CHECK_EQ(w.rc, SQLITE_OK);
	CHECK(w.waited_ms >= 900);
	// only the pause counts, not the wait after it
	int64_t waited_out = sqlitedbg_waited_out_ms(b);
	CHECK(waited_out >= 800 && waited_out <= w.waited_ms - 40);
	CHECK_EQ(sqlitedbg_waited_out_ms(a), 0);

	// the app's timeout comes back, also one it changed meanwhile
	CHECK_EQ(sqlitedbg_wait_out_pauses(b, 0), SQLITE_OK);
	CHECK_EQ(busy_timeout_of(b), 200);
	exec_ok(b, "PRAGMA busy_timeout = 300");
	CHECK_EQ(sqlitedbg_wait_out_pauses(b, 1), SQLITE_OK);
	CHECK_EQ(sqlitedbg_wait_out_pauses(b, 0), SQLITE_OK);
	CHECK_EQ(busy_timeout_of(b), 300);
	// also while no breakpoint kept it from replacing the handler
	CHECK_EQ(sqlitedbg_wait_out_pauses(b, 1), SQLITE_OK);
	exec_ok(b, "PRAGMA busy_timeout = 400");
	CHECK_EQ(sqlitedbg_wait_out_pauses(b, 0), SQLITE_OK);
	CHECK_EQ(busy_timeout_of(b), 400);
	// an app that wants no wait gets none
	exec_ok(b, "PRAGMA busy_timeout = 0");
	CHECK_EQ(sqlitedbg_wait_out_pauses(b, 1), SQLITE_OK);
	exec_ok(a, "BEGIN IMMEDIATE; INSERT INTO tl VALUES(3)");
	sqlitedbg_pause_with_locks(1);
	write_once(&w);
	CHECK_EQ(w.rc, SQLITE_BUSY);
	CHECK(w.waited_ms < 150);
	sqlitedbg_pause_with_locks(0);

	// an abort frees the lock, saves nothing, and leaves a transaction for the app to end
	batch events;
	uint64_t cursor = 0;
	size_t read;
	do {
		read_all(cursor, &events);
		cursor = events.next;
		read = events.count;
		batch_free(&events);
	} while (read > 0);
	CHECK_EQ(sqlitedbg_abort_transaction(a), SQLITE_OK);
	CHECK_EQ(sqlitedbg_transaction(a), SQLITEDBG_TRANSACTION_OPEN);
	write_once(&w);
	CHECK_EQ(w.rc, SQLITE_OK);
	exec_ok(a, "ROLLBACK");
	CHECK_EQ(sqlitedbg_transaction(a), 0);
	CHECK_EQ(sqlitedbg_abort_transaction(a), SQLITE_ERROR);
	exec_ok(a, "BEGIN IMMEDIATE");
	CHECK_EQ(sqlitedbg_abort_transaction(a), SQLITE_OK);
	CHECK_EQ(sqlitedbg_end_aborted_transaction(a), SQLITE_OK);
	CHECK_EQ(sqlitedbg_transaction(a), 0);
	CHECK_EQ(sqlitedbg_wait_out_pauses(a, 1), SQLITE_OK);
	// of all that, the app's events show only what it ran and what it lost
	read_all(cursor, &events);
	CHECK(find_event(&events, SQLITEDBG_EVENT_STATEMENT, "ROLLBACK") != NULL);
	CHECK(find_event(&events, SQLITEDBG_EVENT_STATEMENT, "BEGIN") == NULL);
	CHECK(find_event(&events, SQLITEDBG_EVENT_STATEMENT, "PRAGMA busy_timeout") == NULL);
	batch_free(&events);
	sqlite3_stmt *st;
	CHECK_EQ(sqlite3_prepare_v2(a, "SELECT group_concat(x) FROM tl", -1, &st, NULL), SQLITE_OK);
	CHECK_EQ(sqlite3_step(st), SQLITE_ROW);
	CHECK(strcmp((const char *)sqlite3_column_text(st, 0), "1,2,2") == 0);
	sqlite3_finalize(st);
	exec_ok(a, "DROP TABLE tl");
	CHECK_EQ(sqlite3_close(b), SQLITE_OK);
	CHECK_EQ(sqlite3_close(a), SQLITE_OK);
	CHECK_EQ(sqlitedbg_transaction(a), 0);
	CHECK_EQ(sqlitedbg_wait_out_pauses(a, 1), SQLITE_NOTFOUND);
	CHECK_EQ(sqlitedbg_abort_transaction(a), SQLITE_NOTFOUND);
}

static int64_t int_of(sqlite3 *db, const char *sql) {
	sqlite3_stmt *st;
	CHECK_EQ(sqlite3_prepare_v2(db, sql, -1, &st, NULL), SQLITE_OK);
	CHECK_EQ(sqlite3_step(st), SQLITE_ROW);
	int64_t v = sqlite3_column_int64(st, 0);
	sqlite3_finalize(st);
	return v;
}

// Runs sql as a statement that can be undone; returns what ending that does.
static int run_undoable(sqlite3 *db, const char *sql, int undo) {
	CHECK_EQ(sqlitedbg_begin_undo(db, sql), 1);
	exec_ok(db, sql);
	return sqlitedbg_end_undo(db, undo, NULL, 0);
}

static void running_fn(sqlite3_context *ctx, int n, sqlite3_value **v) {
	(void)n;
	(void)v;
	sqlite3_result_int(ctx, sqlitedbg_running(sqlite3_context_db_handle(ctx)));
}

// Runs the user's sql on db; returns what it or ending it does, and keeps it if it worked.
static int run_guest(sqlite3 *db, const char *sql, int writes) {
	int rc = sqlitedbg_begin_guest(db, writes);
	if (rc != SQLITE_OK) return rc;
	rc = sqlite3_exec(db, sql, NULL, NULL, NULL);
	int ended = sqlitedbg_end_guest(db, rc == SQLITE_OK);
	return rc != SQLITE_OK ? rc : ended;
}

static int guest_int(sqlite3 *db, const char *sql) {
	CHECK_EQ(sqlitedbg_begin_guest(db, 0), SQLITE_OK);
	int n = int_of(db, sql);
	CHECK_EQ(sqlitedbg_end_guest(db, 1), SQLITE_OK);
	return n;
}

static void rows_fn(sqlite3_context *ctx, int n, sqlite3_value **v) {
	(void)n;
	(void)v;
	sqlite3_result_int(ctx, int_of(sqlite3_context_db_handle(ctx), "SELECT count(*) FROM t"));
}

// Evaluates a condition on db; returns its error, or its value as 1000 and up.
static int run_expression(sqlite3 *db, const char *sql) {
	CHECK_EQ(sqlitedbg_begin_expression(db), SQLITE_OK);
	sqlite3_stmt *st = NULL;
	int rc = sqlite3_prepare_v2(db, sql, -1, &st, NULL);
	CHECK_EQ(sqlitedbg_end_guest(db, 1), SQLITE_OK);
	sqlitedbg_own_statement(db, 1);
	if (rc == SQLITE_OK && sqlite3_step(st) == SQLITE_ROW) rc = 1000 + sqlite3_column_int(st, 0);
	sqlite3_finalize(st);
	sqlitedbg_own_statement(db, 0);
	return rc;
}

// ADFA-7872: the user's SQL inside the app's open transaction, and the rows that changed.
static void test_guest(void) {
	char path[512];
	snprintf(path, sizeof path, "%s/guest.db", g_dir);
	sqlite3 *a, *b;
	CHECK_EQ(sqlite3_open(path, &a), SQLITE_OK);
	CHECK_EQ(sqlite3_open(path, &b), SQLITE_OK);
	exec_ok(a, "CREATE TABLE t(id INTEGER PRIMARY KEY, x UNIQUE); CREATE TABLE log(x);"
	           "CREATE TRIGGER tr AFTER INSERT ON t BEGIN INSERT INTO log VALUES(new.x); END; INSERT INTO t VALUES(1, 1)");
	CHECK_EQ(sqlitedbg_track_changes(a, 1), SQLITE_OK);
	exec_ok(a, "BEGIN IMMEDIATE; INSERT INTO t VALUES(5, 50); UPDATE t SET x = 2 WHERE id = 1");

	batch events;
	uint64_t cursor = 0;
	size_t read;
	do {
		read_all(cursor, &events);
		cursor = events.next;
		read = events.count;
		batch_free(&events);
	} while (read > 0);

	// what is not saved yet, and which rows
	CHECK_EQ(guest_int(a, "SELECT count(*) FROM t"), 2);
	CHECK_EQ(guest_int(a, "SELECT count(*) FROM changed_rows"), 3);
	CHECK_EQ(guest_int(a, "SELECT row_id FROM changed_rows WHERE table_name = 't' AND change = 'insert'"), 5);
	CHECK_EQ(guest_int(a, "SELECT row_id FROM changed_rows WHERE change = 'update'"), 1);
	CHECK_EQ(guest_int(a, "SELECT count(*) FROM changed_rows WHERE table_name = 'log'"), 1);
	CHECK_EQ(guest_int(a, "SELECT count(*) FROM changed_rows c JOIN changed_rows d ON c.row_id = d.row_id"), 3);
	// only data, and a query changes none
	CHECK_EQ(run_guest(a, "DELETE FROM t", 0), SQLITE_AUTH);

	// a condition: functions, but no table, whether it reads a column or not, and nothing that loops or writes
	CHECK_EQ(run_expression(a, "SELECT (abs(-3) IN (3, 4)) IS TRUE"), 1001);
	CHECK_EQ(run_expression(a, "SELECT changes()"), 1001);
	CHECK_EQ(sqlite3_create_function(a, "rows_of_t", 0, SQLITE_UTF8, NULL, rows_fn, NULL, NULL), SQLITE_OK);
	CHECK_EQ(run_expression(a, "SELECT rows_of_t()"), 1002);
	static const char *const tables[] = {"SELECT x FROM t", "SELECT 1 FROM t", "SELECT count(*) FROM t", "SELECT 1 IN log",
	                                     "SELECT count(*) FROM changed_rows", "SELECT name FROM sqlite_master",
	                                     "WITH n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n) SELECT max(i) FROM n",
	                                     "DELETE FROM t", "COMMIT", "SAVEPOINT s", "PRAGMA user_version", "ATTACH ':memory:' AS x"};
	for (size_t i = 0; i < sizeof tables / sizeof tables[0]; i++) CHECK_EQ(run_expression(a, tables[i]), SQLITE_AUTH);
	CHECK_EQ(sqlite3_get_autocommit(a), 0);
	static const char *const refused[] = {"COMMIT", "ROLLBACK", "SAVEPOINT s", "RELEASE sqlitedbg_guest", "PRAGMA foreign_keys = 1",
	                                      "ATTACH ':memory:' AS m"};
	for (size_t i = 0; i < sizeof refused / sizeof refused[0]; i++) CHECK_EQ(run_guest(a, refused[i], 1), SQLITE_AUTH);
	CHECK_EQ(sqlitedbg_transaction(a), 7);
	// an edit, with its trigger, and one that fails halfway
	CHECK_EQ(run_guest(a, "INSERT INTO t VALUES(6, 60)", 1), SQLITE_OK);
	CHECK_EQ(run_guest(a, "INSERT OR FAIL INTO t VALUES(7, 70), (8, 60)", 1), SQLITE_CONSTRAINT);
	CHECK_EQ(guest_int(a, "SELECT count(*) FROM t"), 3);
	CHECK_EQ(guest_int(a, "SELECT count(*) FROM log"), 3);
	// a list that grows while it is read ends
	CHECK_EQ(run_guest(a, "INSERT INTO log SELECT row_id FROM changed_rows", 1), SQLITE_OK);
	CHECK(guest_int(a, "SELECT count(*) FROM log") < 20);
	CHECK_EQ(int_of(b, "SELECT count(*) FROM t"), 1);
	exec_ok(a, "COMMIT");
	CHECK_EQ(int_of(b, "SELECT count(*) FROM t"), 3);
	// the app has no such table, and its events show only its own: that query, and b's two
	CHECK(sqlite3_exec(a, "SELECT * FROM changed_rows", NULL, NULL, NULL) == SQLITE_ERROR);
	read_all(cursor, &events);
	int statements = 0;
	for (size_t k = 0; k < events.count; k++)
		statements += events.events[k].kind == SQLITEDBG_EVENT_STATEMENT && strstr(events.events[k].sql, "COMMIT") == NULL;
	CHECK_EQ(statements, 3);
	batch_free(&events);

	// no write without a transaction
	CHECK_EQ(run_guest(a, "DELETE FROM t", 1), SQLITE_MISUSE);
	CHECK_EQ(sqlitedbg_track_changes(a, 0), SQLITE_OK);
	CHECK_EQ(sqlitedbg_begin_guest(a, 0), SQLITE_OK);
	CHECK_EQ(sqlite3_exec(a, "SELECT * FROM changed_rows", NULL, NULL, NULL), SQLITE_ERROR);
	CHECK_EQ(sqlitedbg_end_guest(a, 1), SQLITE_OK);

	// an edit that ends the transaction: the app's later statements still find one, without a lock
	exec_ok(a, "BEGIN IMMEDIATE; INSERT INTO t VALUES(9, 90)");
	CHECK_EQ(run_guest(a, "INSERT OR ROLLBACK INTO t VALUES(10, 60)", 1), SQLITE_CONSTRAINT);
	CHECK_EQ(sqlitedbg_transaction(a), 0);
	CHECK_EQ(sqlitedbg_abort_transaction(a), SQLITE_OK);
	CHECK_EQ(sqlitedbg_transaction(a), SQLITEDBG_TRANSACTION_OPEN);
	exec_ok(a, "ROLLBACK");
	CHECK_EQ(sqlitedbg_abort_transaction(a), SQLITE_ERROR);
	CHECK_EQ(int_of(b, "SELECT count(*) FROM t"), 3);

	// a query that has to write the transaction's rows to a full disk ends it too
	exec_ok(a, "PRAGMA cache_size = 5; BEGIN IMMEDIATE; WITH n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 400)"
	           " INSERT INTO log SELECT randomblob(900) FROM n; UPDATE log SET x = zeroblob(901) WHERE rowid % 2");
	struct rlimit whole, none;
	getrlimit(RLIMIT_FSIZE, &whole);
	none = whole;
	none.rlim_cur = 1;
	signal(SIGXFSZ, SIG_IGN);
	setrlimit(RLIMIT_FSIZE, &none);
	int full = run_guest(a, "SELECT sum(length(x)) FROM log", 0);
	setrlimit(RLIMIT_FSIZE, &whole);
	CHECK(full != SQLITE_OK);
	CHECK_EQ(sqlitedbg_transaction(a), 0);
	CHECK_EQ(sqlitedbg_abort_transaction(a), SQLITE_OK);
	exec_ok(a, "ROLLBACK");

	// another writer is not waited for as long as this pause lasts: it could be waiting for this one
	CHECK_EQ(sqlite3_busy_timeout(a, 20), SQLITE_OK);
	CHECK_EQ(sqlitedbg_wait_out_pauses(a, 1), SQLITE_OK);
	sqlitedbg_pause_with_locks(1);
	exec_ok(b, "BEGIN IMMEDIATE");
	exec_ok(a, "BEGIN");
	CHECK_EQ(run_guest(a, "DELETE FROM log", 1), SQLITE_BUSY);
	exec_ok(a, "ROLLBACK");
	exec_ok(b, "ROLLBACK");
	sqlitedbg_pause_with_locks(0);

	// inside the savepoint of a statement that can be undone
	exec_ok(a, "BEGIN");
	CHECK_EQ(sqlitedbg_begin_undo(a, "DELETE FROM log"), 1);
	exec_ok(a, "DELETE FROM log");
	CHECK_EQ(run_guest(a, "INSERT INTO log VALUES(1)", 1), SQLITE_OK);
	CHECK_EQ(guest_int(a, "SELECT count(*) FROM log"), 1);
	CHECK_EQ(sqlitedbg_end_undo(a, 1, NULL, 0), SQLITE_OK);
	CHECK(int_of(a, "SELECT count(*) FROM log") > 1);
	exec_ok(a, "COMMIT");

	// the list is limited, and a new one empty
	CHECK_EQ(sqlitedbg_track_changes(a, 1), SQLITE_OK);
	exec_ok(a, "BEGIN; WITH n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 100005) INSERT INTO log SELECT i FROM n");
	CHECK_EQ(guest_int(a, "SELECT count(*) FROM changed_rows"), SQLITEDBG_MAX_CHANGES);
	CHECK_EQ(sqlitedbg_changes_left_out(a), 5);
	exec_ok(a, "ROLLBACK");
	CHECK_EQ(sqlitedbg_track_changes(a, 1), SQLITE_OK);
	CHECK_EQ(sqlitedbg_changes_left_out(a), 0);
	CHECK_EQ(guest_int(a, "SELECT count(*) FROM changed_rows"), 0);
	CHECK_EQ(sqlite3_close(a), SQLITE_OK);
	CHECK_EQ(sqlite3_close(b), SQLITE_OK);
}

// ADFA-7872: a savepoint around one statement of the app's, to keep or undo it.
static void test_undo(void) {
	char path[512];
	snprintf(path, sizeof path, "%s/undo.db", g_dir);
	sqlite3 *a, *b;
	CHECK_EQ(sqlite3_open(path, &a), SQLITE_OK);
	CHECK_EQ(sqlite3_open(path, &b), SQLITE_OK);
	exec_ok(a, "PRAGMA foreign_keys = 1; CREATE TABLE p(id INTEGER PRIMARY KEY); CREATE TABLE u(x UNIQUE);"
	           "CREATE TABLE c(p REFERENCES p DEFERRABLE INITIALLY DEFERRED)");

	batch events;
	uint64_t cursor = 0;
	size_t read;
	do {
		read_all(cursor, &events);
		cursor = events.next;
		read = events.count;
		batch_free(&events);
	} while (read > 0);

	// outside a transaction: not saved until kept, though the app is said to have none open
	CHECK_EQ(sqlitedbg_begin_undo(a, "INSERT INTO u VALUES(1), (2)"), 1);
	CHECK_EQ(sqlitedbg_begin_undo(a, "INSERT INTO u VALUES(1), (2)"), 0);
	exec_ok(a, "INSERT INTO u VALUES(1), (2)");
	CHECK_EQ(sqlitedbg_transaction(a), SQLITEDBG_TRANSACTION_LOCKS | SQLITEDBG_TRANSACTION_WRITES);
	CHECK_EQ(int_of(b, "SELECT count(*) FROM u"), 0);
	CHECK_EQ(sqlite3_exec(b, "DELETE FROM u", NULL, NULL, NULL), SQLITE_BUSY);
	CHECK_EQ(sqlitedbg_end_undo(a, 0, NULL, 0), SQLITE_OK);
	CHECK_EQ(sqlitedbg_transaction(a), 0);
	CHECK_EQ(int_of(b, "SELECT count(*) FROM u"), 2);
	// what the app asks its connection next is as without it
	CHECK_EQ(sqlite3_changes64(a), 2);
	CHECK_EQ(sqlite3_last_insert_rowid(a), 2);
	CHECK_EQ(run_undoable(a, "DELETE FROM u", 1), SQLITE_OK);
	CHECK_EQ(sqlitedbg_transaction(a), 0);
	CHECK_EQ(int_of(b, "SELECT count(*) FROM u"), 2);

	// in the app's transaction and its savepoint of the same name, only this statement
	exec_ok(a, "BEGIN; INSERT INTO u VALUES(3); SAVEPOINT sqlitedbg_undo; INSERT INTO u VALUES(4)");
	CHECK_EQ(run_undoable(a, "UPDATE u SET x = x + 10", 1), SQLITE_OK);
	CHECK_EQ(int_of(a, "SELECT sum(x) FROM u"), 10);
	CHECK_EQ(run_undoable(a, "INSERT INTO u VALUES(5)", 0), SQLITE_OK);
	CHECK_EQ(sqlitedbg_transaction(a), 7);
	exec_ok(a, "ROLLBACK TO sqlitedbg_undo; RELEASE sqlitedbg_undo; COMMIT");
	CHECK_EQ(int_of(b, "SELECT sum(x) FROM u"), 6);

	// the schema too
	CHECK_EQ(run_undoable(a, "/* x */ DROP TABLE u", 1), SQLITE_OK);
	CHECK_EQ(run_undoable(a, "create table v(y)", 1), SQLITE_OK);
	CHECK_EQ(int_of(a, "SELECT count(*) FROM sqlite_master WHERE type = 'table'"), 3);
	CHECK_EQ(run_undoable(a, "ALTER TABLE u ADD COLUMN z", 0), SQLITE_OK);
	CHECK_EQ(int_of(b, "SELECT count(z) FROM u"), 0);

	// a statement that fails, by itself or with the transaction
	CHECK_EQ(sqlitedbg_begin_undo(a, "INSERT INTO u(x) VALUES(9), (1)"), 1);
	CHECK_EQ(sqlite3_exec(a, "INSERT INTO u(x) VALUES(9), (1)", NULL, NULL, NULL), SQLITE_CONSTRAINT);
	CHECK_EQ(sqlitedbg_end_undo(a, 0, NULL, 0), SQLITE_OK);
	exec_ok(a, "BEGIN; INSERT INTO u(x) VALUES(9)");
	CHECK_EQ(sqlitedbg_begin_undo(a, "INSERT OR ROLLBACK INTO u(x) VALUES(1)"), 1);
	CHECK_EQ(sqlite3_exec(a, "INSERT OR ROLLBACK INTO u(x) VALUES(1)", NULL, NULL, NULL), SQLITE_CONSTRAINT);
	CHECK_EQ(sqlitedbg_end_undo(a, 0, NULL, 0), SQLITE_OK);
	CHECK_EQ(sqlitedbg_transaction(a), 0);
	CHECK_EQ(int_of(b, "SELECT count(*) FROM u"), 3);

	// one that cannot be saved is undone and says why, as without this
	char message[64] = "";
	CHECK_EQ(sqlitedbg_begin_undo(a, "INSERT INTO c VALUES(1)"), 1);
	exec_ok(a, "INSERT INTO c VALUES(1)");
	CHECK_EQ(sqlitedbg_end_undo(a, 0, message, sizeof message), SQLITE_CONSTRAINT_FOREIGNKEY);
	CHECK(strcmp(message, "FOREIGN KEY constraint failed") == 0);
	CHECK_EQ(sqlitedbg_transaction(a), 0);
	CHECK_EQ(int_of(a, "SELECT count(*) FROM c"), 0);
	exec_ok(b, "BEGIN; SELECT * FROM u");
	CHECK_EQ(run_undoable(a, "DELETE FROM u", 0), SQLITE_BUSY);
	CHECK_EQ(sqlitedbg_transaction(a), 0);
	exec_ok(b, "COMMIT");
	CHECK_EQ(int_of(b, "SELECT count(*) FROM u"), 3);

	// aborting: there is a transaction to leave to the app only if it began one
	CHECK_EQ(sqlitedbg_begin_undo(a, "DELETE FROM u"), 1);
	exec_ok(a, "DELETE FROM u");
	CHECK_EQ(sqlitedbg_abort_transaction(a), SQLITE_OK);
	CHECK_EQ(sqlitedbg_transaction(a), 0);
	exec_ok(a, "BEGIN");
	CHECK_EQ(sqlitedbg_begin_undo(a, "DELETE FROM u"), 1);
	exec_ok(a, "DELETE FROM u");
	CHECK_EQ(sqlitedbg_abort_transaction(a), SQLITE_OK);
	CHECK_EQ(sqlitedbg_transaction(a), SQLITEDBG_TRANSACTION_OPEN);
	CHECK_EQ(sqlitedbg_end_undo(a, 0, NULL, 0), SQLITE_OK);
	exec_ok(a, "ROLLBACK");
	CHECK_EQ(int_of(b, "SELECT count(*) FROM u"), 3);

	// the app's events have its own statements of that name, and none of the debugger's
	read_all(cursor, &events);
	size_t own = 0;
	for (size_t k = 0; k < events.count; k++)
		own += events.events[k].kind == SQLITEDBG_EVENT_STATEMENT && strstr(events.events[k].sql, "sqlitedbg_undo") != NULL;
	CHECK_EQ(own, 3);
	batch_free(&events);

	CHECK_EQ(sqlite3_create_function(a, "running", 0, SQLITE_UTF8, NULL, running_fn, NULL, NULL), SQLITE_OK);
	CHECK_EQ(int_of(a, "SELECT running()"), 1);
	CHECK_EQ(sqlitedbg_running(a), 0);

	// SQLite cannot undo anything without a journal
	exec_ok(a, "PRAGMA journal_mode = OFF");
	CHECK_EQ(sqlitedbg_begin_undo(a, "DELETE FROM u"), 0);
	exec_ok(a, "PRAGMA journal_mode = DELETE");

	static const char *const refused[] = {"BEGIN", "COMMIT;", "ROLLBACK;", "SAVEPOINT s", "RELEASE s", "VACUUM", "SELECT 1", "",
	                                      "PRAGMA journal_mode = WAL", "EXPLAIN DELETE FROM u", "WITH w AS (SELECT 1) SELECT * FROM w",
	                                      "ATTACH 'x' AS y", "REINDEX", "CREATED"};
	for (size_t i = 0; i < sizeof refused / sizeof refused[0]; i++) {
		CHECK_EQ(sqlitedbg_begin_undo(a, refused[i]), 0);
		CHECK_EQ(sqlite3_get_autocommit(a), 1);
	}
	exec_ok(a, "PRAGMA journal_mode = WAL");
	CHECK_EQ(run_undoable(a, "DELETE FROM u", 1), SQLITE_OK);
	CHECK_EQ(int_of(b, "SELECT count(*) FROM u"), 3);
	CHECK_EQ(run_undoable(a, "WITH w AS (SELECT 8) INSERT INTO u(x) SELECT * FROM w", 1), SQLITE_OK);
	CHECK_EQ(sqlite3_close(b), SQLITE_OK);
	CHECK_EQ(sqlite3_close(a), SQLITE_OK);
	CHECK_EQ(sqlitedbg_begin_undo(a, "DELETE FROM u"), 0);
	CHECK_EQ(sqlitedbg_end_undo(a, 0, NULL, 0), SQLITE_OK);
}

int main(int argc, char **argv) {
	snprintf(g_dir, sizeof g_dir, "/tmp/sqlitedbg-test-XXXXXX");
	if (!mkdtemp(g_dir)) {
		perror("mkdtemp");
		return 2;
	}
	snprintf(g_db_path, sizeof g_db_path, "%s/app.db", g_dir);
	install_counting_allocator();

	if (argc == 4 && strcmp(argv[1], "--check-fixture") == 0) {
		check_fixture(argv[2], argv[3]);
	} else {
		printf("# install\n");
		test_install();
		printf("# events\n");
		test_events();
		test_expanded();
		printf("# truncation\n");
		test_truncation();
		printf("# rows and changes\n");
		test_rows();
		test_internal_rows();
		test_changes();
		test_counters();
		test_interleaved_rows();
		test_row_limits();
		test_review_fixes();
		test_blob_over_limit();
		test_execution_id();
		test_schema_retry();
		test_ended_slot();
		test_slot_pressure();
		printf("# burst\n");
		test_burst();
		printf("# cursor reset\n");
		test_cursor_reset();
		printf("# close and list\n");
		test_close_and_list();
		printf("# init failure\n");
		test_init_failure();
		printf("# server connections\n");
		test_server();
		printf("# server holds no locks\n");
		test_server_holds_no_locks();
		test_server_pragma_allowlist();
		test_server_foreign_keys();
		test_server_ends_transaction();
		printf("# server waits for locks\n");
		test_server_waits_for_locks();
		printf("# table access\n");
		test_table_access();
		printf("# pauses and locks\n");
		test_pauses_and_locks();
		test_undo();
		test_guest();
		printf("# expert\n");
		test_expert();
		test_expert_upstream_fixes();
		printf("# threads\n");
		test_threads();
		if (argc == 4 && strcmp(argv[1], "--write-fixture") == 0) write_fixture(argv[2], argv[3]);
		sqlite3_close(g_main);
	}

	char cmd[300];
	snprintf(cmd, sizeof cmd, "rm -rf '%s'", g_dir);
	if (system(cmd) != 0) fprintf(stderr, "could not remove %s\n", g_dir);
	printf("%d checks, %d failures\n", g_checks, g_failures);
	return g_failures ? 1 : 0;
}
