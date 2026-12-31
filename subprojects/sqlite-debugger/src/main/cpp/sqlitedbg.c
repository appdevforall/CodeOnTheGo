// The SQLite debugger's extension (ADFA-7135). The contract is sqlitedbg.h.
//
// Built as a loadable-extension client (sqlite3ext.h): on a device every sqlite3_ call goes
// through the api table SQLite hands to the first sqlitedbg_extension_init, because libsqlitedbg.so
// links no SQLite of its own. Host tests define SQLITE_CORE, where the macros call SQLite directly.

#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include <ctype.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <time.h>
#include <unistd.h>
#include <sys/syscall.h>

#include "sqlite3ext.h"
#include "sqlitedbg.h"

SQLITE_EXTENSION_INIT1

#define DEFAULT_BUFFER_BYTES ((size_t)4 << 20)
#define DEFAULT_MAX_SQL_BYTES 4096u
#define DEFAULT_MAX_VALUE_BYTES 256u
#define DEFAULT_MAX_ROW_BYTES 4096u
#define RECORD_HEADER_BYTES 96u
// add_record: the record's own seq is its execution id.
#define EXEC_SELF UINT64_MAX
#define ROW_HEADER_BYTES 8u
#define ROW_VALUE_BYTES 12u
// A TEXT value larger than this, and larger than what the row can keep, is not read at all. A BLOB is
// read only when it fits what the row can keep (see record_row).
#define ROW_READ_MAX_BYTES ((size_t)1 << 20)

_Static_assert(sizeof(sqlitedbg_event_record) == RECORD_HEADER_BYTES, "event record layout");
_Static_assert(offsetof(sqlitedbg_event_record, execution_id) == 72, "execution_id offset");
_Static_assert(offsetof(sqlitedbg_event_record, full_scan_steps) == 80, "counters offset");
_Static_assert(sizeof(sqlitedbg_row_header) == ROW_HEADER_BYTES, "row header layout");
_Static_assert(sizeof(sqlitedbg_row_value) == ROW_VALUE_BYTES, "row value layout");

// Padding record written where the next record would not fit before the end of the ring, so a
// record is always contiguous. kind 0 is never a real event.
#define KIND_PAD 0u

// The sqlite3_stmt_status counters a PROFILE carries, in the order of the record's fields.
#define COUNTERS 4
static const int COUNTER_OPS[COUNTERS] = {SQLITE_STMTSTATUS_FULLSCAN_STEP, SQLITE_STMTSTATUS_SORT,
                                          SQLITE_STMTSTATUS_AUTOINDEX, SQLITE_STMTSTATUS_VM_STEP};

// A statement the extension saw start on a connection (a TRACE_STMT that is not a trigger's or a
// nested statement's), until its PROFILE event.
typedef struct stmt_slot {
	sqlite3_stmt *stmt;           // NULL: free
	int64_t rows;                 // TRACE_ROW events so far
	int64_t recorded;             // of those, recorded as SQLITEDBG_EVENT_ROW
	int rows_cut;                 // a row went unrecorded because of the per-statement limit
	sqlite3_int64 total_changes;  // sqlite3_total_changes64 when it started
	uint64_t last_use;            // for evicting the least recently used slot
	uint64_t exec_id;             // seq of the STATEMENT record that started this run
	int ended;                    // a PROFILE with no rows and not busy: kept in case of a SQLITE_SCHEMA rerun
	int reprepares;               // SQLITE_STMTSTATUS_REPREPARE at claim
	uint32_t counters[COUNTERS];  // COUNTER_OPS at claim
} stmt_slot;

// A row that a transaction changed (sqlitedbg_track_changes).
typedef struct row_change {
	int64_t rowid;
	int table;  // in conn_state.changed_tables
	int op;     // SQLITE_INSERT, _UPDATE or _DELETE
} row_change;

typedef struct conn_state {
	struct conn_state *prev, *next;
	uint64_t id;
	sqlite3 *db;
	char *path;
	int read_only;
	int closing;  // atomic: set by the close event, cleared by a later statement event
	int64_t opened_at_ns;
	int64_t open_thread_id;
	// Used only from the trace callback, which runs on the thread using the connection: requery's
	// SQLITE_THREADSAFE=2 means one thread at a time, so these need no lock.
	stmt_slot slots[SQLITEDBG_STATEMENT_SLOTS];
	uint64_t use_clock;
	// The statement whose trigger was traced last ("-- TRIGGER name", P the outer statement), until
	// that statement's PROFILE: its trigger's steps are traced as "-- " + step text, the same shape as a
	// statement an app runs in a callback, and must not be taken for one.
	sqlite3_stmt *trigger_owner;
	// sqlitedbg_table_access, on the same thread as the trace callback.
	int has_authorizer;
	sqlitedbg_access_fn access_fn;  // set only while it prepares
	void *access_context;
	int access_drops;  // it has reported a DROP TABLE
	// sqlitedbg_wait_out_pauses, on that thread too.
	int waits_out_pauses;
	int busy_timeout_ms;  // the app's, which wait_out_pauses keeps to
	int busy_naps, busy_slept_ms;
	int64_t waited_out_ns;  // slept so far because of a pause
	int own_statement;  // the extension's, on the app's connection: not an event
	// sqlitedbg_begin_undo's savepoint: none, one in the app's transaction, or one that began a transaction itself.
	enum { UNDO_NONE, UNDO_NESTED, UNDO_ALONE } undo;
	enum { GUEST_NONE, GUEST_READS, GUEST_WRITES, GUEST_EVALUATES } guest;  // sqlitedbg_begin_guest, sqlitedbg_begin_expression
	int guest_in_transaction;     // when it began
	int guest_ended_transaction;  // until sqlitedbg_abort_transaction
	int tracks_changes, has_changes_table;
	row_change *changes;
	int change_count, change_capacity;
	int64_t changes_left_out;
	char **changed_tables;
	int changed_table_count;
} conn_state;

// Taken only for the fields below; never while SQLite runs.
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
// Serialises sqlitedbg_install so a second caller does not return before the first registered.
static pthread_mutex_t g_install_lock = PTHREAD_MUTEX_INITIALIZER;

static int g_installed;         // g_install_lock
static int g_api_ready;         // g_lock: sqlite3_api has been saved
static uint32_t g_max_sql;      // set before g_installed, then read-only
static int g_client_connected;  // atomic
// Row recording (sqlitedbg_set_row_capture); each read on its own, so a change mid-row is harmless.
static uint32_t g_max_rows;       // atomic; 0: off
static uint32_t g_max_value = DEFAULT_MAX_VALUE_BYTES;  // atomic
static uint32_t g_max_row = DEFAULT_MAX_ROW_BYTES;      // atomic
static int g_pauses_with_locks;                         // atomic

static conn_state *g_first, *g_last;
static uint64_t g_next_conn_id = 1;

static unsigned char *g_ring;
static size_t g_cap;
static size_t g_head;   // where the next record goes
static size_t g_tail;   // the oldest record; never a padding record while g_used > 0
static size_t g_used;   // bytes between tail and head, padding included
static uint64_t g_next_seq = 1;

// Set around the server's own sqlite3_open_v2: auto extensions run on the opening thread, inside it.
static __thread int tls_opening_server;
// Set around sqlitedbg_end_transaction's ROLLBACK, which the authorizer checks on this thread.
static __thread int tls_ending_transaction;

static int64_t now_ns(void) {
	struct timespec ts;
	clock_gettime(CLOCK_REALTIME, &ts);
	return (int64_t)ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

static int64_t this_thread_id(void) {
#ifdef __ANDROID__
	return (int64_t)gettid();
#else
	return (int64_t)syscall(SYS_gettid);
#endif
}

static sqlitedbg_event_record *record_at(size_t offset) {
	return (sqlitedbg_event_record *)(void *)(g_ring + offset);
}

// Drops the oldest record, then any padding that is now the oldest. g_lock held.
static void evict_oldest(void) {
	do {
		uint32_t bytes = record_at(g_tail)->record_bytes;
		g_used -= bytes;
		g_tail += bytes;
		if (g_tail >= g_cap) g_tail = 0;
	} while (g_used > 0 && record_at(g_tail)->kind == KIND_PAD);
}

// The seq of the oldest event still buffered, or the next one to be made if none is. g_lock held.
static uint64_t oldest_seq(void) {
	return g_used > 0 ? record_at(g_tail)->seq : g_next_seq;
}

// Makes room for one record of `need` bytes at g_head. g_lock held; need <= g_cap.
static void make_room(size_t need) {
	for (;;) {
		if (g_used == 0) {
			g_head = g_tail = 0;
			return;
		}
		if (g_head > g_tail) {
			if (g_cap - g_head >= need) return;
			if (g_tail >= need) {
				sqlitedbg_event_record *pad = record_at(g_head);
				pad->record_bytes = (uint32_t)(g_cap - g_head);
				pad->kind = KIND_PAD;
				g_used += g_cap - g_head;
				g_head = 0;
				return;
			}
		} else if (g_tail - g_head >= need) {
			return;
		}
		evict_oldest();
	}
}

// Longest prefix of sql, at most max bytes, that ends on a character boundary.
static size_t utf8_cut(const char *sql, size_t len, size_t max) {
	if (len <= max) return len;
	while (max > 0 && ((unsigned char)sql[max] & 0xC0) == 0x80) max--;
	return max;
}

// Adds one record with `len` bytes of data, already within the limits. counters NULL: unknown.
static uint64_t add_record(uint32_t kind, uint64_t connection_id, int64_t duration_ns, int64_t rows, int64_t changes,
                           uint32_t flags, const void *data, size_t len, uint64_t exec_id, const uint32_t *counters) {
	int64_t time = now_ns();
	int64_t tid = this_thread_id();
	size_t need = (RECORD_HEADER_BYTES + len + 7) & ~(size_t)7;

	pthread_mutex_lock(&g_lock);
	uint64_t seq = g_next_seq++;
	if (need <= g_cap) {
		make_room(need);
		sqlitedbg_event_record *r = record_at(g_head);
		r->record_bytes = (uint32_t)need;
		r->kind = kind;
		r->seq = seq;
		r->connection_id = connection_id;
		r->thread_id = tid;
		r->time_ns = time;
		r->duration_ns = duration_ns;
		r->flags = flags;
		r->data_bytes = (uint32_t)len;
		r->rows = rows;
		r->changes = changes;
		r->execution_id = exec_id == EXEC_SELF ? seq : exec_id;
		r->full_scan_steps = counters ? counters[0] : SQLITEDBG_COUNTER_UNKNOWN;
		r->sorts = counters ? counters[1] : SQLITEDBG_COUNTER_UNKNOWN;
		r->auto_index_rows = counters ? counters[2] : SQLITEDBG_COUNTER_UNKNOWN;
		r->vm_steps = counters ? counters[3] : SQLITEDBG_COUNTER_UNKNOWN;
		memcpy((unsigned char *)r + RECORD_HEADER_BYTES, data, len);
		memset((unsigned char *)r + RECORD_HEADER_BYTES + len, 0, need - RECORD_HEADER_BYTES - len);
		g_head += need;
		g_used += need;
		if (g_head >= g_cap) g_head = 0;
	}
	pthread_mutex_unlock(&g_lock);
	return seq;
}

static uint64_t add_event(uint32_t kind, uint64_t connection_id, int64_t duration_ns, int64_t rows, int64_t changes,
                      uint32_t flags, const char *sql, size_t sql_len, uint64_t exec_id, const uint32_t *counters) {
	size_t kept = utf8_cut(sql, sql_len, g_max_sql);
	if (kept < sql_len) flags |= SQLITEDBG_EVENT_TRUNCATED;
	return add_record(kind, connection_id, duration_ns, rows, changes, flags, sql, kept, exec_id, counters);
}

static stmt_slot *find_slot(conn_state *cs, sqlite3_stmt *stmt) {
	for (int i = 0; i < SQLITEDBG_STATEMENT_SLOTS; i++)
		if (cs->slots[i].stmt == stmt) return &cs->slots[i];
	return NULL;
}

// The slot for a statement that starts: its old one if it is restarting, else a free one, else an
// ended one, else the least recently used.
static stmt_slot *claim_slot(conn_state *cs, sqlite3_stmt *stmt) {
	stmt_slot *slot = find_slot(cs, stmt);
	if (!slot) slot = find_slot(cs, NULL);
	for (int i = 0; !slot && i < SQLITEDBG_STATEMENT_SLOTS; i++)
		if (cs->slots[i].ended) slot = &cs->slots[i];
	if (!slot) {
		slot = &cs->slots[0];
		for (int i = 1; i < SQLITEDBG_STATEMENT_SLOTS; i++)
			if (cs->slots[i].last_use < slot->last_use) slot = &cs->slots[i];
	}
	memset(slot, 0, sizeof *slot);
	slot->stmt = stmt;
	slot->last_use = ++cs->use_clock;
	// Counted from here. An app that calls sqlite3_stmt_status(..., REPREPARE, 1) mid-run resets the
	// count, and the rerun after SQLITE_SCHEMA then loses its rows (they never get a wrong id).
	slot->reprepares = sqlite3_stmt_status(stmt, SQLITE_STMTSTATUS_REPREPARE, 0);
	for (int i = 0; i < COUNTERS; i++) slot->counters[i] = (uint32_t)sqlite3_stmt_status(stmt, COUNTER_OPS[i], 0);
	return slot;
}

static size_t put_value(unsigned char *out, uint8_t type, uint8_t cut, uint32_t stored, uint32_t full) {
	sqlitedbg_row_value v = {type, cut, 0, stored, full};
	memcpy(out, &v, sizeof v);
	return sizeof v;
}

// Records the row the statement is on; returns 1 if a ROW event was added, 0 if not (the byte limit
// is below a row header, or an allocation failed). Each column is read with the accessor of its own
// type, so nothing is converted and the app's later sqlite3_column_type and values are unchanged.
static int record_row(conn_state *cs, sqlite3_stmt *stmt, int64_t number, uint64_t exec_id) {
	uint32_t max_value = __atomic_load_n(&g_max_value, __ATOMIC_RELAXED);
	size_t budget = __atomic_load_n(&g_max_row, __ATOMIC_RELAXED);
	// A record must fit beside a pad in the ring (see sqlitedbg_install).
	size_t ring_max = g_cap / 2 > RECORD_HEADER_BYTES ? g_cap / 2 - RECORD_HEADER_BYTES : 0;
	if (budget > ring_max) budget = ring_max;
	if (budget < ROW_HEADER_BYTES) return 0;
	unsigned char *data = (unsigned char *)malloc(budget);
	if (!data) return 0;
	int columns = sqlite3_column_count(stmt);
	size_t len = ROW_HEADER_BYTES;
	uint32_t kept = 0;
	uint32_t flags = 0;
	for (int i = 0; i < columns; i++) {
		if (budget - len < ROW_VALUE_BYTES) break;
		size_t room = budget - len - ROW_VALUE_BYTES;
		int type = sqlite3_column_type(stmt, i);
		unsigned char *v = data + len;
		if (type == SQLITE_INTEGER || type == SQLITE_FLOAT) {
			if (room < 8) break;
			if (type == SQLITE_INTEGER) {
				sqlite3_int64 n = sqlite3_column_int64(stmt, i);
				memcpy(v + ROW_VALUE_BYTES, &n, 8);
			} else {
				double d = sqlite3_column_double(stmt, i);
				memcpy(v + ROW_VALUE_BYTES, &d, 8);
			}
			len += put_value(v, (uint8_t)type, 0, 8, 8) + 8;
		} else if (type == SQLITE_TEXT || type == SQLITE_BLOB) {
			// The size first: in a UTF-8 database sqlite3_column_bytes does not copy a stored value, and it
			// is how a huge one is recognised before anything reads it (see ROW_READ_MAX_BYTES). In a
			// UTF-16 database it converts a whole TEXT value to UTF-8 first (a transient copy and the time
			// to make it, whatever the guard), which this does not avoid yet. The pointer accessor then
			// asks for the type the value already has, so nothing more is converted.
			size_t full = (size_t)sqlite3_column_bytes(stmt, i);
			size_t limit = room < max_value ? room : max_value;
			const void *p = NULL;
			// A BLOB is read only when it fits the limit. sqlite3_column_blob materializes a zeroblob (virtual
			// until read) on the app's own statement: an allocation of its full size, and if that fails, the
			// app's next step fails and its finalize returns SQLITE_NOMEM. SQLite's API cannot tell a
			// zeroblob from a stored BLOB, so a larger BLOB keeps only its size. A TEXT has no virtual form:
			// reading one up to ROW_READ_MAX_BYTES copies at most a value that sits on a page, to end it.
			if (full <= limit || (type == SQLITE_TEXT && full <= ROW_READ_MAX_BYTES))
				p = type == SQLITE_TEXT ? (const void *)sqlite3_column_text(stmt, i) : sqlite3_column_blob(stmt, i);
			// p is NULL for a value left unread and when SQLite is out of memory; utf8_cut would read through it.
			size_t stored = !p ? 0 : type == SQLITE_TEXT ? utf8_cut((const char *)p, full, limit) : (full < limit ? full : limit);
			uint8_t cut = stored < full;
			if (cut) flags |= SQLITEDBG_EVENT_TRUNCATED;
			if (stored) memcpy(v + ROW_VALUE_BYTES, p, stored);
			len += put_value(v, (uint8_t)type, cut, (uint32_t)stored, (uint32_t)full) + stored;
		} else {
			len += put_value(v, SQLITE_NULL, 0, 0, 0);
		}
		kept++;
	}
	if (kept < (uint32_t)columns) flags |= SQLITEDBG_EVENT_TRUNCATED;
	sqlitedbg_row_header h = {(uint32_t)columns, kept};
	memcpy(data, &h, sizeof h);
	add_record(SQLITEDBG_EVENT_ROW, cs->id, -1, number, -1, flags, data, len, exec_id, NULL);
	free(data);
	return 1;
}

// The index in words of the word sql starts with, ignoring case, after whitespace and comments; n if it is none of them.
static size_t first_word(const char *sql, const char *const *words, size_t n) {
	if (!sql) return n;
	for (;;) {
		while (*sql == ' ' || *sql == '\t' || *sql == '\n' || *sql == '\r' || *sql == '\f') sql++;
		if (sql[0] == '-' && sql[1] == '-') {
			while (*sql && *sql != '\n') sql++;
		} else if (sql[0] == '/' && sql[1] == '*') {
			sql += 2;
			while (*sql && !(sql[0] == '*' && sql[1] == '/')) sql++;
			if (*sql) sql += 2;
		} else {
			break;
		}
	}
	for (size_t i = 0; i < n; i++) {
		size_t len = strlen(words[i]);
		if (!strncasecmp(sql, words[i], len) && !isalnum((unsigned char)sql[len]) && sql[len] != '_') return i;
	}
	return n;
}

// Whether sql starts with INSERT, UPDATE, DELETE or REPLACE (a leading WITH counts): the statements that set
// sqlite3_changes64. with, if not NULL, is set to whether it is WITH, which can also be a SELECT's.
static int is_dml_sql(const char *sql, int *with) {
	static const char *const words[] = {"INSERT", "UPDATE", "DELETE", "REPLACE", "WITH"};
	const size_t n = sizeof words / sizeof words[0];
	size_t i = first_word(sql, words, n);
	if (with) *with = i == n - 1;
	return i < n;
}

// sqlite3_trace_v2 callback. C is the connection's conn_state, which lives until SQLite frees the
// connection, so it outlives every callback.
static int trace_cb(unsigned type, void *c, void *p, void *x) {
	conn_state *cs = (conn_state *)c;
	if (cs->own_statement) return 0;
	switch (type) {
		case SQLITE_TRACE_STMT:
		case SQLITE_TRACE_PROFILE: {
			// SQLite fires the close event before it checks for unfinalized statements, so a close that
			// then fails with SQLITE_BUSY leaves the connection open. A statement event proves it is.
			if (__atomic_load_n(&cs->closing, __ATOMIC_RELAXED)) __atomic_store_n(&cs->closing, 0, __ATOMIC_RELAXED);
			sqlite3_stmt *stmt = (sqlite3_stmt *)p;
			const char *sql = NULL;
			char *expanded = NULL;
			uint32_t flags = 0;
			int is_stmt = type == SQLITE_TRACE_STMT;
			if (is_stmt) sql = (const char *)x;
			else sql = sqlite3_sql(stmt);
			if (!sql) sql = "";
			// For a trigger, X is its own "-- ..." text while P is the outer statement, whose expansion
			// would be the wrong text. For the statement itself X is its SQL. Not a prefix test: app SQL
			// may start with a comment.
			int is_trigger = 0;
			if (is_stmt) {
				const char *own = sqlite3_sql(stmt);
				is_trigger = !own || strcmp(own, sql) != 0;
			}
			if (__atomic_load_n(&g_client_connected, __ATOMIC_RELAXED) && !is_trigger) {
				expanded = sqlite3_expanded_sql(stmt);
				if (expanded) {
					sql = expanded;
					flags |= SQLITEDBG_EVENT_EXPANDED;
				}
			}
			if (is_stmt && is_trigger && !strncmp(sql, "-- TRIGGER ", 11)) cs->trigger_owner = stmt;
			int64_t duration = is_stmt ? -1 : *(sqlite3_int64 *)x;
			int64_t rows = -1, changes = -1;
			uint64_t exec_id = 0;
			stmt_slot *claimed = NULL;
			uint32_t counters[COUNTERS];
			int counted = 0;
			if (is_stmt) {
				// A trigger's statements are traced with "-- " text and P the outer statement, so they get no
				// slot. A schema read sends no STATEMENT at all, and an app statement run inside a callback is
				// handled below.
				const char *own = sqlite3_sql(stmt);
				// A statement the app runs inside a callback is traced as "-- " + its own text, with P the
				// statement itself: it claims no slot, and one left at this address is not its. Not so for a
				// step of the running statement's own trigger, whose text may equal the statement's: P is
				// then the running statement, and its live slot stays.
				if (own && stmt != cs->trigger_owner && !strncmp(sql, "-- ", 3) && !strcmp(sql + 3, own)) {
					stmt_slot *old = find_slot(cs, stmt);
					if (old) memset(old, 0, sizeof *old);
				}
				if (!is_trigger) {
					if (cs->trigger_owner == stmt) cs->trigger_owner = NULL;
					claimed = claim_slot(cs, stmt);
					claimed->total_changes = sqlite3_total_changes64(sqlite3_db_handle(stmt));
				}
			} else {
				if (cs->trigger_owner == stmt) cs->trigger_owner = NULL;
				stmt_slot *slot = find_slot(cs, stmt);
				// An EXPLAIN is traced with no STATEMENT: a slot at its address is another statement's.
				if (slot && sqlite3_stmt_isexplain(stmt)) {
					memset(slot, 0, sizeof *slot);
					slot = NULL;
				}
				// A slot that ended is this run's again only if SQLite re-prepared the statement since.
				if (slot && slot->ended) {
					if (sqlite3_stmt_status(stmt, SQLITE_STMTSTATUS_REPREPARE, 0) > slot->reprepares) {
						slot->ended = 0;
					} else {
						memset(slot, 0, sizeof *slot);
						slot = NULL;
					}
				}
				// Still busy: the statement did not finish, because it was reset or finalized before its
				// last step, or its step returned SQLITE_BUSY.
				int unfinished = sqlite3_stmt_busy(stmt);
				if (slot) {
					rows = slot->rows;
					exec_id = slot->exec_id;
					if (slot->rows_cut) flags |= SQLITEDBG_EVENT_ROWS_CUT;
					counted = 1;
					for (int i = 0; i < COUNTERS; i++) {
						uint32_t now = (uint32_t)sqlite3_stmt_status(stmt, COUNTER_OPS[i], 0);
						counters[i] = now >= slot->counters[i] ? now - slot->counters[i] : SQLITEDBG_COUNTER_UNKNOWN;
					}
					if (!sqlite3_stmt_readonly(stmt)) {
						// sqlite3_changes64 is this statement's count once it has run, but only INSERT, UPDATE
						// and DELETE set it: after a CREATE TABLE it still holds the last write's. A total that
						// did not move means the statement changed nothing. If it moved and the statement is not
						// one of those (a PRAGMA stepped across another statement's INSERT), the count is
						// another statement's: unknown.
						sqlite3 *db = sqlite3_db_handle(stmt);
						// A statement stopped part way (an INSERT ... RETURNING stepped once) has made only part
						// of its changes, or all of them without sqlite3_changes64 knowing: unknown.
						if (unfinished) changes = -1;
						else if (sqlite3_total_changes64(db) == slot->total_changes) changes = 0;
						else changes = is_dml_sql(sqlite3_sql(stmt), NULL) ? sqlite3_changes64(db) : -1;
					}
					// A step that returned SQLITE_BUSY before any row also ends in this event, and SQLite
					// fires no other for the execution that resumes when the lock is free: keep the slot, so
					// its rows are still counted and recorded. A statement that went on to finish leaves it
					// until the statement starts again (claim_slot reuses it) or is evicted.
					// With no rows and not busy it may still be rerun after SQLITE_SCHEMA, with no STATEMENT:
					// the slot is kept, marked ended.
					if (slot->rows > 0) memset(slot, 0, sizeof *slot);
					else if (!unfinished) slot->ended = 1;
				}
			}
			uint32_t kind = is_stmt ? SQLITEDBG_EVENT_STATEMENT : SQLITEDBG_EVENT_PROFILE;
			uint64_t seq = add_event(kind, cs->id, duration, rows, changes, flags, sql, strlen(sql),
			                         claimed ? EXEC_SELF : exec_id, counted ? counters : NULL);
			if (claimed) claimed->exec_id = seq;
			if (expanded) sqlite3_free(expanded);
			break;
		}
		case SQLITE_TRACE_ROW: {
			sqlite3_stmt *stmt = (sqlite3_stmt *)p;
			// A schema read (sqlite3_sql NULL) sends only ROW traces: no slot is theirs.
			if (!sqlite3_sql(stmt)) break;
			stmt_slot *slot = find_slot(cs, stmt);
			if (!slot) break;
			if (slot->ended) {
				if (sqlite3_stmt_status(stmt, SQLITE_STMTSTATUS_REPREPARE, 0) <= slot->reprepares) {
					memset(slot, 0, sizeof *slot);
					break;
				}
				slot->ended = 0;
			}
			slot->rows++;
			slot->last_use = ++cs->use_clock;
			uint32_t max_rows = __atomic_load_n(&g_max_rows, __ATOMIC_RELAXED);
			if (!max_rows || !__atomic_load_n(&g_client_connected, __ATOMIC_RELAXED)) break;
			if (slot->recorded >= max_rows) {
				slot->rows_cut = 1;
				break;
			}
			// Counted only if a ROW event was added; otherwise the cut is flagged, as for the limit.
			if (record_row(cs, stmt, slot->rows, slot->exec_id)) slot->recorded++;
			else slot->rows_cut = 1;
			break;
		}
		case SQLITE_TRACE_CLOSE:
			// The close can still fail or leave a zombie, so only mark it: xDestroy frees.
			__atomic_store_n(&cs->closing, 1, __ATOMIC_RELAXED);
			add_event(SQLITEDBG_EVENT_CLOSE, cs->id, -1, -1, -1, 0, "", 0, 0, NULL);
			break;
	}
	return 0;
}

static void free_changes(conn_state *cs) {
	for (int i = 0; i < cs->changed_table_count; i++) free(cs->changed_tables[i]);
	free(cs->changed_tables);
	free(cs->changes);
	cs->changed_tables = NULL;
	cs->changes = NULL;
	cs->changed_table_count = cs->change_count = cs->change_capacity = 0;
	cs->changes_left_out = 0;
}

// SQLite calls this when it really frees the connection (or if registering the function failed).
static void conn_destroy(void *p) {
	conn_state *cs = (conn_state *)p;
	pthread_mutex_lock(&g_lock);
	if (cs->prev) cs->prev->next = cs->next;
	else g_first = cs->next;
	if (cs->next) cs->next->prev = cs->prev;
	else g_last = cs->prev;
	pthread_mutex_unlock(&g_lock);
	free_changes(cs);
	free(cs->path);
	free(cs);
}

static void connection_id_fn(sqlite3_context *ctx, int argc, sqlite3_value **argv) {
	(void)argc;
	(void)argv;
	sqlite3_result_int64(ctx, (sqlite3_int64)((conn_state *)sqlite3_user_data(ctx))->id);
}

#ifdef SQLITEDBG_TEST
// Host tests: 1 fails the allocation, 2 makes registering the function fail.
int sqlitedbg_test_fail_init;
// Host tests: the row limit in force, since the tests' 8 KiB buffer caps a row before it would.
uint32_t sqlitedbg_test_max_row_bytes(void) { return __atomic_load_n(&g_max_row, __ATOMIC_RELAXED); }
#endif

static int init_connection(sqlite3 *db, const sqlite3_api_routines *api);

// An internal failure must never fail the app's own sqlite3_open: log it and leave the connection
// untracked.
int sqlitedbg_extension_init(sqlite3 *db, char **err, const sqlite3_api_routines *api) {
	(void)err;
	if (tls_opening_server) return SQLITE_OK;
	int rc = init_connection(db, api);
	if (rc != SQLITE_OK) sqlite3_log(rc, "sqlitedbg: connection not tracked (%d)", rc);
	return SQLITE_OK;
}

static int init_connection(sqlite3 *db, const sqlite3_api_routines *api) {

	pthread_mutex_lock(&g_lock);
	if (!g_api_ready) {
		SQLITE_EXTENSION_INIT2(api);
		g_api_ready = 1;
	}
	pthread_mutex_unlock(&g_lock);

	conn_state *cs = (conn_state *)calloc(1, sizeof *cs);
#ifdef SQLITEDBG_TEST
	if (sqlitedbg_test_fail_init == 1) {
		free(cs);
		cs = NULL;
	}
#endif
	if (!cs) return SQLITE_NOMEM;
	const char *filename = sqlite3_db_filename(db, "main");
	cs->path = strdup(filename ? filename : "");
	if (!cs->path) {
		free(cs);
		return SQLITE_NOMEM;
	}
	cs->db = db;
	cs->read_only = sqlite3_db_readonly(db, "main") == 1;
	cs->opened_at_ns = now_ns();
	cs->open_thread_id = this_thread_id();

	pthread_mutex_lock(&g_lock);
	cs->id = g_next_conn_id++;
	cs->prev = g_last;
	if (g_last) g_last->next = cs;
	else g_first = cs;
	g_last = cs;
	pthread_mutex_unlock(&g_lock);

	// On failure SQLite has already called conn_destroy, so cs is gone.
	const char *fn_name = "sqlitedbg_connection_id";
#ifdef SQLITEDBG_TEST
	if (sqlitedbg_test_fail_init == 2) fn_name = NULL;  // SQLite refuses a NULL name
#endif
	int rc = sqlite3_create_function_v2(db, fn_name, 0, SQLITE_UTF8 | SQLITE_INNOCUOUS, cs,
	                                    connection_id_fn, NULL, NULL, conn_destroy);
	if (rc != SQLITE_OK) return rc;
	return sqlite3_trace_v2(db, SQLITE_TRACE_STMT | SQLITE_TRACE_PROFILE | SQLITE_TRACE_ROW | SQLITE_TRACE_CLOSE,
	                        trace_cb, cs);
}

int sqlitedbg_install(sqlitedbg_auto_extension_fn auto_extension, const sqlitedbg_config *config) {
	if (!auto_extension) return SQLITE_MISUSE;
	pthread_mutex_lock(&g_install_lock);
	if (g_installed) {
		pthread_mutex_unlock(&g_install_lock);
		return SQLITE_OK;
	}
	size_t cap = config && config->buffer_bytes ? config->buffer_bytes : DEFAULT_BUFFER_BYTES;
	uint32_t max_sql = config && config->max_sql_bytes ? config->max_sql_bytes : DEFAULT_MAX_SQL_BYTES;
	// Room for two of the largest records, or the ring could never hold one beside a pad.
	size_t min_cap = 2 * ((RECORD_HEADER_BYTES + (size_t)max_sql + 7) & ~(size_t)7);
	if (cap < min_cap) cap = min_cap;
	cap &= ~(size_t)7;
	unsigned char *ring = (unsigned char *)calloc(1, cap);
	if (!ring) {
		pthread_mutex_unlock(&g_install_lock);
		return SQLITE_NOMEM;
	}
	pthread_mutex_lock(&g_lock);
	g_ring = ring;
	g_cap = cap;
	g_head = g_tail = g_used = 0;
	g_max_sql = max_sql;
	pthread_mutex_unlock(&g_lock);

	int rc = auto_extension((void (*)(void))sqlitedbg_extension_init);
	if (rc == SQLITE_OK) {
		g_installed = 1;
	} else {
		pthread_mutex_lock(&g_lock);
		g_ring = NULL;
		g_cap = 0;
		pthread_mutex_unlock(&g_lock);
		free(ring);
	}
	pthread_mutex_unlock(&g_install_lock);
	return rc;
}

size_t sqlitedbg_each_connection(void (*fn)(void *context, const sqlitedbg_connection *connection),
                                 void *context) {
	size_t n = 0;
	pthread_mutex_lock(&g_lock);
	for (conn_state *cs = g_first; cs; cs = cs->next) {
		sqlitedbg_connection c;
		c.id = cs->id;
		c.path = cs->path;
		c.read_only = cs->read_only;
		c.closing = __atomic_load_n(&cs->closing, __ATOMIC_RELAXED);
		c.opened_at_ns = cs->opened_at_ns;
		c.open_thread_id = cs->open_thread_id;
		fn(context, &c);
		n++;
	}
	pthread_mutex_unlock(&g_lock);
	return n;
}

void sqlitedbg_read_events(uint64_t after, void *out, size_t out_bytes, sqlitedbg_read_result *result) {
	result->dropped = 0;
	result->bytes = 0;
	result->count = 0;
	result->reset = 0;
	pthread_mutex_lock(&g_lock);
	// seq restarts at 1 in every process, so a cursor at or past the next seq to be assigned comes from an
	// earlier process (or is made up): read from the start, and say so.
	if (after >= g_next_seq) {
		result->reset = 1;
		after = 0;
	}
	result->next = after;
	if (g_ring) {
		uint64_t oldest = oldest_seq();
		if (oldest > after && oldest - after > 1) {
			result->dropped = oldest - after - 1;
			// Past the dropped events, so they are reported once even if nothing is copied below.
			result->next = oldest - 1;
		}
		size_t offset = g_tail, left = g_used;
		while (left > 0) {
			const sqlitedbg_event_record *r = record_at(offset);
			uint32_t bytes = r->record_bytes;
			if (r->kind != KIND_PAD && r->seq > after) {
				if (result->bytes + bytes > out_bytes) break;
				memcpy((unsigned char *)out + result->bytes, r, bytes);
				result->bytes += bytes;
				result->count++;
				result->next = r->seq;
			}
			left -= bytes;
			offset += bytes;
			if (offset >= g_cap) offset = 0;
		}
	}
	pthread_mutex_unlock(&g_lock);
}

void sqlitedbg_set_client_connected(int connected) {
	__atomic_store_n(&g_client_connected, connected ? 1 : 0, __ATOMIC_RELAXED);
}

void sqlitedbg_set_row_capture(uint32_t max_rows_per_statement, uint32_t max_value_bytes, uint32_t max_row_bytes) {
	__atomic_store_n(&g_max_value, max_value_bytes ? max_value_bytes : DEFAULT_MAX_VALUE_BYTES, __ATOMIC_RELAXED);
	uint32_t row = max_row_bytes ? max_row_bytes : DEFAULT_MAX_ROW_BYTES;
	__atomic_store_n(&g_max_row, row < SQLITEDBG_MAX_ROW_BYTES ? row : SQLITEDBG_MAX_ROW_BYTES, __ATOMIC_RELAXED);
	__atomic_store_n(&g_max_rows, max_rows_per_statement, __ATOMIC_RELAXED);
}

static int server_authorizer(void *writable, int action, const char *a1, const char *a2, const char *db, const char *trigger);

// The user data of a writable server connection's authorizer; a read-only one gets NULL.
static const int k_writable = 1;

// On an app connection. It lets everything through, except while sqlitedbg_table_access prepares or a guest runs.
static int access_authorizer(void *p, int action, const char *a1, const char *a2, const char *db, const char *within) {
	conn_state *cs = (conn_state *)p;
	if (cs->guest == GUEST_EVALUATES) return action == SQLITE_SELECT || action == SQLITE_FUNCTION ? SQLITE_OK : SQLITE_DENY;
	if (cs->guest) return server_authorizer(cs->guest == GUEST_WRITES ? (void *)&k_writable : NULL, action, a1, a2, db, within);
	if (!cs->access_fn) return SQLITE_OK;
	int verb;
	const char *table = a1, *column = NULL;
	switch (action) {
		case SQLITE_READ:
			verb = SQLITEDBG_VERB_READ;
			// "" for a read of no column in particular
			column = a2 && *a2 ? a2 : NULL;
			break;
		case SQLITE_INSERT:
			verb = SQLITEDBG_VERB_INSERT;
			break;
		case SQLITE_UPDATE:
			verb = SQLITEDBG_VERB_UPDATE;
			column = a2;
			break;
		case SQLITE_DELETE:
			// SQLite reports a DROP TABLE as both.
			if (cs->access_drops) return SQLITE_OK;
			verb = SQLITEDBG_VERB_DELETE;
			break;
		case SQLITE_CREATE_TABLE:
		case SQLITE_CREATE_TEMP_TABLE:
		case SQLITE_CREATE_VTABLE:
			verb = SQLITEDBG_VERB_CREATE;
			break;
		case SQLITE_DROP_TABLE:
		case SQLITE_DROP_TEMP_TABLE:
		case SQLITE_DROP_VTABLE:
			cs->access_drops = 1;
			verb = SQLITEDBG_VERB_DROP;
			break;
		case SQLITE_ALTER_TABLE:
			verb = SQLITEDBG_VERB_ALTER;
			table = a2;
			break;
		case SQLITE_PRAGMA:
			// SQLite applies a setting while it prepares the statement, so this would run the app's for it. One without
			// a value only reads: FTS3 and FTS4 read page_size as they connect a table, and take 1024 if refused.
			// SQLITE_IGNORE leaves the PRAGMA out; SQLITE_DENY does too, but Android logs that as an error of the app's.
			return a2 ? SQLITE_IGNORE : SQLITE_OK;
		default:
			return SQLITE_OK;
	}
	// SQLite's own bookkeeping, as a CREATE TABLE's insert into sqlite_master, is not the app's.
	if (table && sqlite3_strnicmp(table, "sqlite_", 7) != 0) cs->access_fn(cs->access_context, verb, table, column, within);
	return SQLITE_OK;
}

static conn_state *find_connection(sqlite3 *db) {
	pthread_mutex_lock(&g_lock);
	conn_state *cs = g_first;
	while (cs && cs->db != db) cs = cs->next;
	pthread_mutex_unlock(&g_lock);
	return cs;
}

static int need_authorizer(conn_state *cs) {
	if (cs->has_authorizer) return SQLITE_OK;
	int rc = sqlite3_set_authorizer(cs->db, access_authorizer, cs);
	cs->has_authorizer = rc == SQLITE_OK;
	return rc;
}

int sqlitedbg_table_access(sqlite3 *db, const void *sql, int bytes, sqlitedbg_access_fn fn, void *context) {
	conn_state *cs = find_connection(db);
	if (!cs) return SQLITE_NOTFOUND;
	int allowed = need_authorizer(cs);
	if (allowed != SQLITE_OK) return allowed;
	cs->access_fn = fn;
	cs->access_context = context;
	cs->access_drops = 0;
	sqlite3_stmt *stmt = NULL;
	int rc = sqlite3_prepare16_v2(db, sql, bytes, &stmt, NULL);
	cs->access_fn = NULL;
	sqlite3_finalize(stmt);
	return rc;
}

int sqlitedbg_transaction(sqlite3 *db) {
	conn_state *cs = find_connection(db);
	if (!cs) return 0;
	int state = sqlite3_txn_state(db, NULL);
	return (sqlite3_get_autocommit(db) || cs->undo == UNDO_ALONE ? 0 : SQLITEDBG_TRANSACTION_OPEN) |
	       (state == SQLITE_TXN_NONE ? 0 : SQLITEDBG_TRANSACTION_LOCKS) |
	       (state == SQLITE_TXN_WRITE ? SQLITEDBG_TRANSACTION_WRITES : 0);
}

void sqlitedbg_pause_with_locks(int begins) { __atomic_add_fetch(&g_pauses_with_locks, begins ? 1 : -1, __ATOMIC_RELAXED); }

// The busy handler sqlite3_busy_timeout sets, except that time during such a pause does not count.
static int wait_out_pauses(void *p, int count) {
	static const int naps_ms[] = {1, 2, 5, 10, 15, 20, 25, 25, 25, 50, 50, 100};
	conn_state *cs = (conn_state *)p;
	int nap, in_pause = 0;
	if (!cs->guest && __atomic_load_n(&g_pauses_with_locks, __ATOMIC_RELAXED) > 0) {
		cs->busy_naps = cs->busy_slept_ms = 0;
		nap = 20;
		in_pause = 1;
	} else {
		if (count == 0) cs->busy_naps = cs->busy_slept_ms = 0;
		int last = (int)(sizeof naps_ms / sizeof naps_ms[0]) - 1;
		nap = naps_ms[cs->busy_naps < last ? cs->busy_naps++ : last];
		if (nap > cs->busy_timeout_ms - cs->busy_slept_ms) nap = cs->busy_timeout_ms - cs->busy_slept_ms;
		if (nap <= 0) return 0;
		cs->busy_slept_ms += nap;
	}
	// Not sqlite3_sleep: it sleeps whole seconds in a build without HAVE_USLEEP.
	struct timespec ts = {0, nap * 1000000L}, from, to;
	if (in_pause) clock_gettime(CLOCK_MONOTONIC, &from);
	nanosleep(&ts, NULL);
	if (in_pause) {
		clock_gettime(CLOCK_MONOTONIC, &to);
		cs->waited_out_ns += (to.tv_sec - from.tv_sec) * 1000000000LL + (to.tv_nsec - from.tv_nsec);
	}
	return 1;
}

// Compiles sql to tell a WITH that writes from a SELECT's.
static int writes_with(sqlite3 *db, const char *sql) {
	sqlite3_stmt *stmt = NULL;
	int writes = sqlite3_prepare_v2(db, sql, -1, &stmt, NULL) == SQLITE_OK && !sqlite3_stmt_readonly(stmt);
	sqlite3_finalize(stmt);
	return writes;
}

int64_t sqlitedbg_changed_rows(sqlite3 *db, const char *sql) {
	int with;
	if (!find_connection(db) || !is_dml_sql(sql, &with) || (with && !writes_with(db, sql))) return -1;
	return sqlite3_changes64(db);
}

int64_t sqlitedbg_waited_out_ms(sqlite3 *db) {
	conn_state *cs = find_connection(db);
	return cs ? cs->waited_out_ns / 1000000 : 0;
}

static int exec_own(conn_state *cs, const char *sql) {
	cs->own_statement = 1;
	int rc = sqlite3_exec(cs->db, sql, NULL, NULL, NULL);
	cs->own_statement = 0;
	return rc;
}

void sqlitedbg_own_statement(sqlite3 *db, int on) {
	conn_state *cs = find_connection(db);
	if (cs) cs->own_statement = on;
}

// 0 for none, also while a handler is set.
static int read_busy_timeout(conn_state *cs, int *ms) {
	sqlite3_stmt *stmt = NULL;
	*ms = 0;
	cs->own_statement = 1;
	int rc = sqlite3_prepare_v2(cs->db, "PRAGMA busy_timeout", -1, &stmt, NULL);
	if (rc == SQLITE_OK) {
		if (sqlite3_step(stmt) == SQLITE_ROW) *ms = sqlite3_column_int(stmt, 0);
		rc = sqlite3_finalize(stmt);
	}
	cs->own_statement = 0;
	return rc;
}

int sqlitedbg_wait_out_pauses(sqlite3 *db, int on) {
	conn_state *cs = find_connection(db);
	if (!cs) return SQLITE_NOTFOUND;
	if (!on == !cs->waits_out_pauses) return SQLITE_OK;
	int ms;
	int rc = read_busy_timeout(cs, &ms);
	if (rc != SQLITE_OK) return rc;
	cs->waits_out_pauses = on;
	if (on) {
		cs->busy_timeout_ms = ms;
		return ms > 0 ? sqlite3_busy_handler(db, wait_out_pauses, cs) : SQLITE_OK;
	}
	// ms > 0: the app has set one since, with no breakpoint on.
	return ms == 0 && cs->busy_timeout_ms > 0 ? sqlite3_busy_timeout(db, cs->busy_timeout_ms) : SQLITE_OK;
}

int sqlitedbg_abort_transaction(sqlite3 *db) {
	conn_state *cs = find_connection(db);
	if (!cs) return SQLITE_NOTFOUND;
	// The app has none to end then.
	if (cs->undo == UNDO_ALONE) return sqlitedbg_end_undo(db, 1, NULL, 0);
	cs->undo = UNDO_NONE;
	// An edit of the user's can have ended it already (sqlitedbg_end_guest).
	int rc = cs->guest_ended_transaction ? SQLITE_OK : sqlite3_exec(db, "ROLLBACK", NULL, NULL, NULL);
	cs->guest_ended_transaction = 0;
	return rc == SQLITE_OK ? exec_own(cs, "BEGIN") : rc;
}

int sqlitedbg_running(sqlite3 *db) {
	if (!find_connection(db)) return 0;
	for (sqlite3_stmt *s = sqlite3_next_stmt(db, NULL); s; s = sqlite3_next_stmt(db, s))
		if (sqlite3_stmt_busy(s)) return 1;
	return 0;
}

static int has_journal(conn_state *cs) {
	sqlite3_stmt *stmt = NULL;
	int has = 0;
	cs->own_statement = 1;
	if (sqlite3_prepare_v2(cs->db, "PRAGMA main.journal_mode", -1, &stmt, NULL) == SQLITE_OK && sqlite3_step(stmt) == SQLITE_ROW)
		has = sqlite3_stricmp((const char *)sqlite3_column_text(stmt, 0), "off") != 0;
	sqlite3_finalize(stmt);
	cs->own_statement = 0;
	return has;
}

int sqlitedbg_begin_undo(sqlite3 *db, const char *sql) {
	static const char *const schema_words[] = {"CREATE", "DROP", "ALTER"};
	const size_t n = sizeof schema_words / sizeof schema_words[0];
	conn_state *cs = find_connection(db);
	int with;
	if (!cs || cs->undo) return 0;
	if (is_dml_sql(sql, &with) ? with && !writes_with(db, sql) : first_word(sql, schema_words, n) == n) return 0;
	// SQLite would report that it undid the statement, and leave the change.
	if (!has_journal(cs)) return 0;
	int alone = sqlite3_get_autocommit(db);
	if (exec_own(cs, "SAVEPOINT sqlitedbg_undo") != SQLITE_OK) return 0;
	cs->undo = alone ? UNDO_ALONE : UNDO_NESTED;
	return 1;
}

int sqlitedbg_end_undo(sqlite3 *db, int undo, char *message, size_t message_bytes) {
	conn_state *cs = find_connection(db);
	if (!cs || !cs->undo) return SQLITE_OK;
	int alone = cs->undo == UNDO_ALONE;
	cs->undo = UNDO_NONE;
	// An error such as a full disk has rolled everything back, the savepoint too.
	if (sqlite3_get_autocommit(db)) return SQLITE_OK;
	const char *undoes = alone ? "ROLLBACK" : "ROLLBACK TO sqlitedbg_undo; RELEASE sqlitedbg_undo";
	int rc = exec_own(cs, undo ? undoes : "RELEASE sqlitedbg_undo");
	if (rc == SQLITE_OK) return SQLITE_OK;
	rc = sqlite3_extended_errcode(db);
	if (message_bytes) sqlite3_snprintf((int)message_bytes, message, "%s", sqlite3_errmsg(db));
	// A failed save undoes the statement, as when SQLite saves it by itself.
	if (!sqlite3_get_autocommit(db)) exec_own(cs, undoes);
	return rc;
}

int sqlitedbg_end_aborted_transaction(sqlite3 *db) {
	conn_state *cs = find_connection(db);
	return cs ? exec_own(cs, "ROLLBACK") : SQLITE_NOTFOUND;
}

// The rows a transaction changed

// The index of table in cs->changed_tables, or -1 if there is no memory for it.
static int changed_table(conn_state *cs, const char *table) {
	// Most often that of the change before.
	for (int i = cs->changed_table_count - 1; i >= 0; i--)
		if (strcmp(cs->changed_tables[i], table) == 0) return i;
	char **tables = realloc(cs->changed_tables, (size_t)(cs->changed_table_count + 1) * sizeof *tables);
	if (!tables) return -1;
	cs->changed_tables = tables;
	if (!(tables[cs->changed_table_count] = strdup(table))) return -1;
	return cs->changed_table_count++;
}

static void add_change(void *p, int op, const char *db, const char *table, sqlite3_int64 rowid) {
	(void)db;
	conn_state *cs = (conn_state *)p;
	if (cs->change_count == cs->change_capacity && cs->change_count < SQLITEDBG_MAX_CHANGES) {
		int capacity = cs->change_capacity ? cs->change_capacity * 4 : 256;
		if (capacity > SQLITEDBG_MAX_CHANGES) capacity = SQLITEDBG_MAX_CHANGES;
		row_change *changes = realloc(cs->changes, (size_t)capacity * sizeof *changes);
		if (changes) {
			cs->changes = changes;
			cs->change_capacity = capacity;
		}
	}
	int i = cs->change_count < cs->change_capacity ? changed_table(cs, table) : -1;
	if (i < 0) cs->changes_left_out++;
	else cs->changes[cs->change_count++] = (row_change){rowid, i, op};
}

// The table changed_rows: eponymous, so that nothing is written to the app's schema, and an app's own table of that name comes first.
typedef struct changes_vtab {
	sqlite3_vtab base;
	conn_state *cs;
} changes_vtab;

typedef struct changes_cursor {
	sqlite3_vtab_cursor base;
	int at, end;
} changes_cursor;

static int changes_connect(sqlite3 *db, void *aux, int argc, const char *const *argv, sqlite3_vtab **out, char **err) {
	(void)argc;
	(void)argv;
	conn_state *cs = (conn_state *)aux;
	if (!cs->guest) {
		*err = sqlite3_mprintf("no such table: changed_rows");
		return SQLITE_ERROR;
	}
	int rc = sqlite3_declare_vtab(db, "CREATE TABLE x(table_name TEXT, row_id INTEGER, change TEXT)");
	if (rc != SQLITE_OK) return rc;
	changes_vtab *tab = sqlite3_malloc(sizeof *tab);
	if (!tab) return SQLITE_NOMEM;
	memset(tab, 0, sizeof *tab);
	tab->cs = cs;
	*out = &tab->base;
	return SQLITE_OK;
}

static int changes_disconnect(sqlite3_vtab *tab) {
	sqlite3_free(tab);
	return SQLITE_OK;
}

static int changes_best_index(sqlite3_vtab *tab, sqlite3_index_info *info) {
	int n = ((changes_vtab *)tab)->cs->change_count;
	info->estimatedRows = n;
	info->estimatedCost = n + 1;
	return SQLITE_OK;
}

static int changes_open(sqlite3_vtab *tab, sqlite3_vtab_cursor **out) {
	(void)tab;
	changes_cursor *cursor = sqlite3_malloc(sizeof *cursor);
	if (!cursor) return SQLITE_NOMEM;
	memset(cursor, 0, sizeof *cursor);
	*out = &cursor->base;
	return SQLITE_OK;
}

static int changes_close(sqlite3_vtab_cursor *cursor) {
	sqlite3_free(cursor);
	return SQLITE_OK;
}

static int changes_filter(sqlite3_vtab_cursor *base, int plan, const char *name, int argc, sqlite3_value **argv) {
	(void)plan;
	(void)name;
	(void)argc;
	(void)argv;
	conn_state *cs = ((changes_vtab *)base->pVtab)->cs;
	if (!cs->guest || !cs->tracks_changes) {
		sqlite3_free(base->pVtab->zErrMsg);
		base->pVtab->zErrMsg = sqlite3_mprintf(
		    "changed_rows is known only in a transaction that began while a breakpoint with at_commit was on, until it ends");
		return SQLITE_ERROR;
	}
	changes_cursor *cursor = (changes_cursor *)base;
	cursor->at = 0;
	// Without what an edit that reads the table changes itself
	cursor->end = cs->change_count;
	return SQLITE_OK;
}

static int changes_next(sqlite3_vtab_cursor *cursor) {
	((changes_cursor *)cursor)->at++;
	return SQLITE_OK;
}

static int changes_eof(sqlite3_vtab_cursor *base) {
	changes_cursor *cursor = (changes_cursor *)base;
	return cursor->at >= cursor->end;
}

static int changes_column(sqlite3_vtab_cursor *base, sqlite3_context *ctx, int column) {
	conn_state *cs = ((changes_vtab *)base->pVtab)->cs;
	const row_change *change = &cs->changes[((changes_cursor *)base)->at];
	if (column == 0) sqlite3_result_text(ctx, cs->changed_tables[change->table], -1, SQLITE_TRANSIENT);
	else if (column == 1) sqlite3_result_int64(ctx, change->rowid);
	else {
		const char *name = change->op == SQLITE_INSERT ? "insert" : change->op == SQLITE_UPDATE ? "update" : "delete";
		sqlite3_result_text(ctx, name, -1, SQLITE_STATIC);
	}
	return SQLITE_OK;
}

static int changes_rowid(sqlite3_vtab_cursor *cursor, sqlite3_int64 *rowid) {
	*rowid = ((changes_cursor *)cursor)->at + 1;
	return SQLITE_OK;
}

static const sqlite3_module k_changes_module = {
    .xConnect = changes_connect,
    .xBestIndex = changes_best_index,
    .xDisconnect = changes_disconnect,
    .xOpen = changes_open,
    .xClose = changes_close,
    .xFilter = changes_filter,
    .xNext = changes_next,
    .xEof = changes_eof,
    .xColumn = changes_column,
    .xRowid = changes_rowid,
};

int sqlitedbg_track_changes(sqlite3 *db, int on) {
	conn_state *cs = find_connection(db);
	if (!cs) return SQLITE_NOTFOUND;
	free_changes(cs);
	if (!on == !cs->tracks_changes) return SQLITE_OK;
	cs->tracks_changes = on;
	sqlite3_update_hook(db, on ? add_change : NULL, on ? cs : NULL);
	return SQLITE_OK;
}

int64_t sqlitedbg_changes_left_out(sqlite3 *db) {
	conn_state *cs = find_connection(db);
	return cs ? cs->changes_left_out : 0;
}

int sqlitedbg_is_dml(const char *sql) {
	int with;
	return is_dml_sql(sql, &with);
}

int sqlitedbg_begin_guest(sqlite3 *db, int writes) {
	conn_state *cs = find_connection(db);
	if (!cs) return SQLITE_NOTFOUND;
	int rc = need_authorizer(cs);
	if (rc == SQLITE_OK && !cs->has_changes_table) {
		rc = sqlite3_create_module_v2(db, "changed_rows", &k_changes_module, cs, NULL);
		cs->has_changes_table = rc == SQLITE_OK;
	}
	if (rc != SQLITE_OK) return rc;
	if (writes) {
		if (sqlite3_get_autocommit(db) || cs->undo == UNDO_ALONE) return SQLITE_MISUSE;
		if ((rc = exec_own(cs, "SAVEPOINT sqlitedbg_guest")) != SQLITE_OK) return rc;
	}
	cs->guest_in_transaction = !sqlite3_get_autocommit(db) && cs->undo != UNDO_ALONE;
	cs->guest = writes ? GUEST_WRITES : GUEST_READS;
	cs->own_statement = 1;
	return SQLITE_OK;
}

int sqlitedbg_begin_expression(sqlite3 *db) {
	conn_state *cs = find_connection(db);
	if (!cs) return SQLITE_NOTFOUND;
	int rc = need_authorizer(cs);
	if (rc != SQLITE_OK) return rc;
	cs->guest_in_transaction = 0;
	cs->guest = GUEST_EVALUATES;
	cs->own_statement = 1;
	return SQLITE_OK;
}

int sqlitedbg_end_guest(sqlite3 *db, int keep) {
	conn_state *cs = find_connection(db);
	if (!cs || !cs->guest) return SQLITE_OK;
	int wrote = cs->guest == GUEST_WRITES;
	cs->guest = GUEST_NONE;
	cs->own_statement = 0;
	// A query can end it too, when making room in the cache finds the disk full. The savepoint is gone then.
	int autocommit = sqlite3_get_autocommit(db);
	if (cs->guest_in_transaction && autocommit) cs->guest_ended_transaction = 1;
	if (!wrote || autocommit) return SQLITE_OK;
	return exec_own(cs, keep ? "RELEASE sqlitedbg_guest" : "ROLLBACK TO sqlitedbg_guest; RELEASE sqlitedbg_guest");
}

// PRAGMAs that read and take a table, an index or a check limit as their argument, the ones a client
// needs to read a schema.
static const char *const k_read_pragmas[] = {"table_info", "table_xinfo", "table_list", "index_info", "index_xinfo",
                                             "index_list", "foreign_key_list", "foreign_key_check", "integrity_check",
                                             "quick_check"};

// Whether a PRAGMA given an argument (PRAGMA x = v, PRAGMA x(v)) may run: a read of that kind, or
// user_version on a writable connection.
static int pragma_argument_allowed(const char *name, int writable) {
	if (writable && sqlite3_stricmp(name, "user_version") == 0) return 1;
	for (size_t i = 0; i < sizeof k_read_pragmas / sizeof k_read_pragmas[0]; i++)
		if (sqlite3_stricmp(name, k_read_pragmas[i]) == 0) return 1;
	return 0;
}

static int server_authorizer(void *writable, int action, const char *a1, const char *a2, const char *db,
                             const char *trigger) {
	(void)db;
	(void)trigger;
	switch (action) {
		case SQLITE_INSERT:
		case SQLITE_UPDATE:
		case SQLITE_DELETE:
		case SQLITE_CREATE_INDEX:
		case SQLITE_CREATE_TABLE:
		case SQLITE_CREATE_TEMP_INDEX:
		case SQLITE_CREATE_TEMP_TABLE:
		case SQLITE_CREATE_TEMP_TRIGGER:
		case SQLITE_CREATE_TEMP_VIEW:
		case SQLITE_CREATE_TRIGGER:
		case SQLITE_CREATE_VIEW:
		case SQLITE_CREATE_VTABLE:
		case SQLITE_DROP_INDEX:
		case SQLITE_DROP_TABLE:
		case SQLITE_DROP_TEMP_INDEX:
		case SQLITE_DROP_TEMP_TABLE:
		case SQLITE_DROP_TEMP_TRIGGER:
		case SQLITE_DROP_TEMP_VIEW:
		case SQLITE_DROP_TRIGGER:
		case SQLITE_DROP_VIEW:
		case SQLITE_DROP_VTABLE:
		case SQLITE_ALTER_TABLE:
		case SQLITE_REINDEX:
		case SQLITE_ANALYZE:
			return writable ? SQLITE_OK : SQLITE_DENY;
		// ATTACH would open a file the app may not have open (ADFA-7131, Design 3), writable or not.
		case SQLITE_ATTACH:
		case SQLITE_DETACH:
		// A client could open a transaction or savepoint and hold a lock on the app's database.
		case SQLITE_SAVEPOINT:
			return SQLITE_DENY;
		case SQLITE_TRANSACTION:
			// Only the ROLLBACK of sqlitedbg_end_transaction, which ends one, gets past.
			return tls_ending_transaction && a1 && strcmp(a1, "ROLLBACK") == 0 ? SQLITE_OK : SQLITE_DENY;
		case SQLITE_PRAGMA:
			// Refused on every server connection, as they would reach the app's own connections or its
			// file format, not just data. locking_mode=EXCLUSIVE keeps the lock after a statement, and
			// busy_timeout (any form) lets a statement wait on the app's lock for as long as the client
			// likes. The heap limits and temp_store_directory are process-wide. query_only is the
			// server's own guard. writable_schema can leave a schema the app's SQLite reads as corrupt.
			if (a1 && (sqlite3_stricmp(a1, "query_only") == 0 || sqlite3_stricmp(a1, "writable_schema") == 0 ||
			           sqlite3_stricmp(a1, "locking_mode") == 0 || sqlite3_stricmp(a1, "busy_timeout") == 0 ||
			           sqlite3_stricmp(a1, "hard_heap_limit") == 0 || sqlite3_stricmp(a1, "soft_heap_limit") == 0 ||
			           sqlite3_stricmp(a1, "temp_store_directory") == 0))
				return SQLITE_DENY;
			// A PRAGMA with an argument sets a value, unless it is a read that takes a name or a limit.
			// SQLite applies a setting while it prepares the statement, so refusing the write later
			// (sqlite3_stmt_readonly) is too late: foreign_keys, ignore_check_constraints, journal_mode,
			// schema_version, cache_size ... would stay changed on the cached connection.
			if (a1 && a2 && !pragma_argument_allowed(a1, writable != NULL)) return SQLITE_DENY;
			if (writable) return SQLITE_OK;
			// Read-only: a PRAGMA that writes the file is a write.
			if (a1 && (sqlite3_stricmp(a1, "wal_checkpoint") == 0 || sqlite3_stricmp(a1, "incremental_vacuum") == 0 ||
			           sqlite3_stricmp(a1, "optimize") == 0))
				return SQLITE_DENY;
			return SQLITE_OK;
		default:
			return SQLITE_OK;
	}
}

#ifdef SQLITEDBG_TEST
// Host tests: the authorizer, to put back after opening a transaction with it cleared, as a way past
// it would leave a server connection.
int (*const sqlitedbg_test_server_authorizer)(void *, int, const char *, const char *, const char *,
                                              const char *) = server_authorizer;
#endif

int sqlitedbg_end_transaction(sqlite3 *db) {
	if (sqlite3_get_autocommit(db)) return SQLITE_OK;
	tls_ending_transaction = 1;
	int rc = sqlite3_exec(db, "ROLLBACK", NULL, NULL, NULL);
	tls_ending_transaction = 0;
	return rc;
}

void sqlitedbg_private_open(int on) { tls_opening_server = on; }

int sqlitedbg_authorize(sqlite3 *db, int writable) {
	return sqlite3_set_authorizer(db, server_authorizer, writable ? (void *)&k_writable : NULL);
}

int sqlitedbg_open_server(const char *path, int writable, sqlite3 **db) {
	*db = NULL;
	pthread_mutex_lock(&g_lock);
	int ready = g_api_ready;
	pthread_mutex_unlock(&g_lock);
	if (!ready) return SQLITE_MISUSE;

	tls_opening_server = 1;
	int rc = sqlite3_open_v2(path, db, writable ? SQLITE_OPEN_READWRITE : SQLITE_OPEN_READONLY, NULL);
	tls_opening_server = 0;
	if (rc == SQLITE_OK && !writable) rc = sqlite3_exec(*db, "PRAGMA query_only=1", NULL, NULL, NULL);
	// A write must not leave orphan rows whatever the app's own connections do. db_config, not a PRAGMA:
	// the authorizer refuses PRAGMA foreign_keys, and is not installed yet.
	if (rc == SQLITE_OK && writable) rc = sqlite3_db_config(*db, SQLITE_DBCONFIG_ENABLE_FKEY, 1, NULL);
	if (rc == SQLITE_OK) rc = sqlitedbg_authorize(*db, writable);
	// In rollback-journal mode a reader fails at once while the app holds a write lock. Wait a little,
	// well under the tools' 50 s deadline; the client cannot change it (PRAGMA busy_timeout is refused).
	if (rc == SQLITE_OK) rc = sqlite3_busy_timeout(*db, SQLITEDBG_SERVER_BUSY_MS);
	if (rc != SQLITE_OK && *db) {
		sqlite3_close_v2(*db);
		*db = NULL;
	}
	return rc;
}
