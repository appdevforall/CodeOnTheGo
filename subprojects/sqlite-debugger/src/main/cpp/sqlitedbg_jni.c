// JNI layer of the SQLite debugger (ADFA-7135): NativeBridge.kt over sqlitedbg.h. Like the
// extension it calls SQLite only through the api table (sqlite3ext.h), which sqlitedbg.c saves.
// Every handle here comes from sqlitedbg_open_server, which refuses to open before that.

#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include <dlfcn.h>
#include <jni.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include "sqlite3ext.h"
#include "expert/sqlite3expert.h"
#include "sqlitedbg.h"

SQLITE_EXTENSION_INIT3

#define BRIDGE_CLASS "org/appdevforall/sqlitedebugger/engine/NativeBridge"
#define EXCEPTION_CLASS "org/appdevforall/sqlitedebugger/engine/DebugEngineException"
// The most bytes of a column's name or declared type a query returns. A quoted name can be any length,
// SQLite keeps any run of identifiers, or one quoted identifier of any length, as the type, and neither
// is counted in max_total, so a short query naming such a column many times would otherwise copy it
// each time.
#define SQLITEDBG_MAX_COLUMN_META_BYTES 256

static jclass g_object, g_string, g_array_list, g_long, g_double, g_exception;
static jmethodID g_string_from_bytes, g_list_init, g_list_add, g_long_value_of, g_double_value_of, g_exception_init;
static jstring g_utf8_name;

// SQLite's parse tree of a statement as text (../sqlite-android/README.md, Parse tree). NULL when the app's
// libsqlite3x.so is a build without it, such as requery's own.
typedef char *(*parse_tree_fn)(sqlite3 *db, const char *sql, int max_bytes, int *rc);
static parse_tree_fn g_parse_tree;
#define NO_TREE_PRINTER "the app's SQLite library has no parse tree printer"
#define TREE_TOO_BIG "the parse tree is too long or too deep to print"
// The same for the column each parameter goes with (ADFA-7872)
typedef int (*parameter_columns_fn)(sqlite3 *db, const void *sql, int bytes,
                                    void (*fn)(void *context, int parameter, const char *table, const char *column), void *context);
static parameter_columns_fn g_parameter_columns;
// From the same patch: puts back what changes() returns
static void (*g_set_changes)(sqlite3 *db, sqlite3_int64 n);

// What SQLite writes to the log (ADFA-7872), from the app's library, ../sqlite-android's cogo_log.h. What it says about the
// debugger's own work stays out of the app's log: the debugger gets that error anyway. The rest is logged as always, and each
// thread keeps its last ones for the statement it runs.
#define KEPT_MESSAGES 8
#define MESSAGE_BYTES 256  // SQLite cuts each to 210
typedef struct kept_messages {
	int keeping;  // the g_keeping they are from
	unsigned count;
	char text[KEPT_MESSAGES][MESSAGE_BYTES];
} kept_messages;
static __thread kept_messages t_messages;
static __thread int t_own_work;
static int g_keeping, g_keepings;  // 0: keep none; a new number each time that starts

static int on_log(int code, const char *message) {
	if (t_own_work) return 1;
	int keeping = __atomic_load_n(&g_keeping, __ATOMIC_RELAXED);
	// Those that requery does not log either
	if (!keeping || code == SQLITE_OK || code == SQLITE_CONSTRAINT || code == SQLITE_SCHEMA) return 0;
	kept_messages *m = &t_messages;
	if (m->keeping != keeping) m->count = 0;
	m->keeping = keeping;
	snprintf(m->text[m->count++ % KEPT_MESSAGES], MESSAGE_BYTES, "(%d) %s", code, message);
	return 0;
}

static int own_work_begin(void) {
	return t_own_work++;
}

static void own_work_end(int *before) {
	t_own_work = *before;
}

// In a function: until it returns, what SQLite does on this thread is the debugger's own work.
#define OWN_WORK __attribute__((cleanup(own_work_end))) int own_work = own_work_begin()

static jclass global_class(JNIEnv *env, const char *name) {
	jclass local = (*env)->FindClass(env, name);
	if (!local) return NULL;
	jclass global = (jclass)(*env)->NewGlobalRef(env, local);
	(*env)->DeleteLocalRef(env, local);
	return global;
}

// A Java String from UTF-8 bytes. NewStringUTF takes modified UTF-8, which differs for NUL and for
// characters outside the BMP, and SQLite text can hold both.
static jstring utf8_string(JNIEnv *env, const char *bytes, int n) {
	jbyteArray array = (*env)->NewByteArray(env, n);
	if (!array) return NULL;
	(*env)->SetByteArrayRegion(env, array, 0, n, (const jbyte *)bytes);
	jstring s = (jstring)(*env)->NewObject(env, g_string, g_string_from_bytes, array, g_utf8_name);
	(*env)->DeleteLocalRef(env, array);
	return s;
}

static void throw_engine(JNIEnv *env, int code, const char *message) {
	if ((*env)->ExceptionCheck(env)) return;
	jstring text = utf8_string(env, message, (int)strlen(message));
	if (!text) return;
	jobject ex = (*env)->NewObject(env, g_exception, g_exception_init, (jint)code, text);
	if (ex) (*env)->Throw(env, (jthrowable)ex);
}

static int64_t now_ms(void) {
	struct timespec ts;
	clock_gettime(CLOCK_REALTIME, &ts);
	return (int64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

// install

static jint bridge_install(JNIEnv *env, jclass cls) {
	(void)env;
	(void)cls;
	// requery's library is already loaded by System.loadLibrary; NOLOAD only finds it, and its
	// sqlite3_ functions are all exported, so no separate handle to SQLite is needed
	void *lib = dlopen("libsqlite3x.so", RTLD_NOW | RTLD_NOLOAD);
	if (!lib) return -1;
	sqlitedbg_auto_extension_fn auto_extension = (sqlitedbg_auto_extension_fn)dlsym(lib, "sqlite3_auto_extension");
	g_parse_tree = (parse_tree_fn)dlsym(lib, "cogo_sqlite3_parse_tree");
	g_parameter_columns = (parameter_columns_fn)dlsym(lib, "cogo_sqlite3_parameter_columns");
	g_set_changes = (void (*)(sqlite3 *, sqlite3_int64))dlsym(lib, "cogo_sqlite3_set_changes");
	int rc = auto_extension ? sqlitedbg_install(auto_extension, NULL) : -1;
	void (*log_to)(int (*)(int, const char *)) = (void (*)(int (*)(int, const char *)))dlsym(lib, "cogo_sqlite3_log_to");
	if (log_to && rc == SQLITE_OK) log_to(on_log);
	dlclose(lib);
	return rc;
}

// messages

static void bridge_keep_messages(JNIEnv *env, jclass cls, jboolean on) {
	(void)env;
	(void)cls;
	__atomic_store_n(&g_keeping, on ? __atomic_add_fetch(&g_keepings, 1, __ATOMIC_RELAXED) : 0, __ATOMIC_RELAXED);
}

// Those of the calling thread since the last call, or the last KEPT_MESSAGES of them, oldest first; NULL if there are none
static jobjectArray bridge_take_messages(JNIEnv *env, jclass cls) {
	(void)cls;
	kept_messages *m = &t_messages;
	unsigned end = m->count, n = end < KEPT_MESSAGES ? end : KEPT_MESSAGES;
	m->count = 0;
	if (!n || m->keeping != __atomic_load_n(&g_keeping, __ATOMIC_RELAXED)) return NULL;
	jobjectArray out = (*env)->NewObjectArray(env, (jsize)n, g_string, NULL);
	for (unsigned i = 0; out && i < n; i++) {
		const char *text = m->text[(end - n + i) % KEPT_MESSAGES];
		jstring s = utf8_string(env, text, (int)strlen(text));
		if (!s) return NULL;
		(*env)->SetObjectArrayElement(env, out, (jsize)i, s);
		(*env)->DeleteLocalRef(env, s);
	}
	return out;
}

// connections

typedef struct conn_list {
	jlong *meta;
	char **paths;
	size_t n, cap;
	int oom;
} conn_list;

static void collect_connection(void *context, const sqlitedbg_connection *c) {
	conn_list *l = (conn_list *)context;
	if (l->oom) return;
	if (l->n == l->cap) {
		size_t cap = l->cap ? l->cap * 2 : 16;
		jlong *meta = realloc(l->meta, cap * 5 * sizeof(jlong));
		if (meta) l->meta = meta;
		char **paths = realloc(l->paths, cap * sizeof(char *));
		if (paths) l->paths = paths;
		if (!meta || !paths) {
			l->oom = 1;
			return;
		}
		l->cap = cap;
	}
	char *path = strdup(c->path);
	if (!path) {
		l->oom = 1;
		return;
	}
	jlong *m = l->meta + l->n * 5;
	m[0] = (jlong)c->id;
	m[1] = c->read_only;
	m[2] = c->closing;
	m[3] = (jlong)c->opened_at_ns;
	m[4] = (jlong)c->open_thread_id;
	l->paths[l->n++] = path;
}

static jobjectArray bridge_connections(JNIEnv *env, jclass cls) {
	(void)cls;
	conn_list l = {0};
	sqlitedbg_each_connection(collect_connection, &l);
	jobjectArray result = NULL;
	if (l.oom) {
		throw_engine(env, SQLITE_NOMEM, "out of memory");
		goto done;
	}
	jlongArray meta = (*env)->NewLongArray(env, (jsize)(l.n * 5));
	jobjectArray paths = meta ? (*env)->NewObjectArray(env, (jsize)l.n, g_string, NULL) : NULL;
	if (!paths) goto done;
	(*env)->SetLongArrayRegion(env, meta, 0, (jsize)(l.n * 5), l.meta ? l.meta : (jlong[]){0});
	for (size_t i = 0; i < l.n; i++) {
		jstring s = utf8_string(env, l.paths[i], (int)strlen(l.paths[i]));
		if (!s) goto done;
		(*env)->SetObjectArrayElement(env, paths, (jsize)i, s);
		(*env)->DeleteLocalRef(env, s);
	}
	result = (*env)->NewObjectArray(env, 2, g_object, NULL);
	if (result) {
		(*env)->SetObjectArrayElement(env, result, 0, meta);
		(*env)->SetObjectArrayElement(env, result, 1, paths);
	}
done:
	for (size_t i = 0; i < l.n; i++) free(l.paths[i]);
	free(l.paths);
	free(l.meta);
	return result;
}

// events

static void bridge_read_events(JNIEnv *env, jclass cls, jlong after, jbyteArray buf, jlongArray out) {
	(void)cls;
	jsize cap = (*env)->GetArrayLength(env, buf);
	void *tmp = malloc((size_t)cap);
	if (!tmp) {
		throw_engine(env, SQLITE_NOMEM, "out of memory");
		return;
	}
	sqlitedbg_read_result r;
	sqlitedbg_read_events((uint64_t)after, tmp, (size_t)cap, &r);
	(*env)->SetByteArrayRegion(env, buf, 0, (jsize)r.bytes, (const jbyte *)tmp);
	free(tmp);
	jlong values[4] = {(jlong)r.next, (jlong)r.dropped, (jlong)r.bytes, (jlong)r.reset};
	(*env)->SetLongArrayRegion(env, out, 0, 4, values);
}

static void bridge_set_client_connected(JNIEnv *env, jclass cls, jboolean connected) {
	(void)env;
	(void)cls;
	sqlitedbg_set_client_connected(connected ? 1 : 0);
}

static void bridge_set_row_capture(JNIEnv *env, jclass cls, jint max_rows, jint max_value_bytes, jint max_row_bytes) {
	(void)env;
	(void)cls;
	sqlitedbg_set_row_capture(max_rows > 0 ? (uint32_t)max_rows : 0, max_value_bytes > 0 ? (uint32_t)max_value_bytes : 0,
	                          max_row_bytes > 0 ? (uint32_t)max_row_bytes : 0);
}

// pauses and locks

static jint bridge_transaction(JNIEnv *env, jclass cls, jlong sqlite) {
	(void)env;
	(void)cls;
	return sqlitedbg_transaction((sqlite3 *)(intptr_t)sqlite);
}

static void bridge_pause_with_locks(JNIEnv *env, jclass cls, jboolean begins) {
	(void)env;
	(void)cls;
	sqlitedbg_pause_with_locks(begins);
}

static void bridge_wait_out_pauses(JNIEnv *env, jclass cls, jlong sqlite, jboolean on) {
	(void)cls;
	int rc = sqlitedbg_wait_out_pauses((sqlite3 *)(intptr_t)sqlite, on);
	if (rc != SQLITE_OK) throw_engine(env, rc, "could not set how the connection waits for a lock");
}

static jlong bridge_waited_out_ms(JNIEnv *env, jclass cls, jlong sqlite) {
	(void)env;
	(void)cls;
	return sqlitedbg_waited_out_ms((sqlite3 *)(intptr_t)sqlite);
}

// To free, or NULL with an exception pending.
static char *utf8_copy(JNIEnv *env, jbyteArray utf8) {
	jsize len = (*env)->GetArrayLength(env, utf8);
	char *s = malloc((size_t)len + 1);
	if (!s) {
		throw_engine(env, SQLITE_NOMEM, "out of memory");
		return NULL;
	}
	(*env)->GetByteArrayRegion(env, utf8, 0, len, (jbyte *)s);
	s[len] = 0;
	return s;
}

static jlong bridge_changed_rows(JNIEnv *env, jclass cls, jlong sqlite, jbyteArray sql_utf8) {
	(void)cls;
	OWN_WORK;
	char *sql = utf8_copy(env, sql_utf8);
	if (!sql) return -1;
	jlong rows = sqlitedbg_changed_rows((sqlite3 *)(intptr_t)sqlite, sql);
	free(sql);
	return rows;
}

static jboolean bridge_begin_undo(JNIEnv *env, jclass cls, jlong sqlite, jbyteArray sql_utf8) {
	(void)cls;
	OWN_WORK;
	char *sql = utf8_copy(env, sql_utf8);
	if (!sql) return JNI_FALSE;
	int began = sqlitedbg_begin_undo((sqlite3 *)(intptr_t)sqlite, sql);
	free(sql);
	return began ? JNI_TRUE : JNI_FALSE;
}

static jboolean bridge_running(JNIEnv *env, jclass cls, jlong sqlite) {
	(void)env;
	(void)cls;
	return sqlitedbg_running((sqlite3 *)(intptr_t)sqlite) ? JNI_TRUE : JNI_FALSE;
}

static void bridge_end_undo(JNIEnv *env, jclass cls, jlong sqlite, jboolean undo) {
	(void)cls;
	char message[512] = "";
	int rc = sqlitedbg_end_undo((sqlite3 *)(intptr_t)sqlite, undo, message, sizeof message);
	if (rc != SQLITE_OK) throw_engine(env, rc, message);
}

static void bridge_abort_transaction(JNIEnv *env, jclass cls, jlong sqlite) {
	(void)cls;
	OWN_WORK;
	int rc = sqlitedbg_abort_transaction((sqlite3 *)(intptr_t)sqlite);
	if (rc != SQLITE_OK) throw_engine(env, rc, "could not roll the transaction back");
}

static void bridge_end_aborted_transaction(JNIEnv *env, jclass cls, jlong sqlite) {
	(void)cls;
	OWN_WORK;
	int rc = sqlitedbg_end_aborted_transaction((sqlite3 *)(intptr_t)sqlite);
	if (rc != SQLITE_OK) throw_engine(env, rc, "could not end the aborted transaction");
}

// table access

typedef struct access_list {
	struct table_access {
		int verb;
		// table, column, within; the last two can be NULL
		char *text[3];
	} *items;
	size_t n, cap;
	int oom;
} access_list;

static int same_text(const char *a, const char *b) { return a && b ? strcmp(a, b) == 0 : a == b; }

static void collect_access(void *context, int verb, const char *table, const char *column, const char *within) {
	access_list *l = (access_list *)context;
	if (l->oom) return;
	for (size_t i = 0; i < l->n; i++) {
		const struct table_access *a = &l->items[i];
		if (a->verb == verb && same_text(a->text[1], column) && same_text(a->text[0], table) && same_text(a->text[2], within)) return;
	}
	if (l->n == l->cap) {
		size_t cap = l->cap ? l->cap * 2 : 8;
		struct table_access *items = realloc(l->items, cap * sizeof *items);
		if (!items) {
			l->oom = 1;
			return;
		}
		l->items = items;
		l->cap = cap;
	}
	struct table_access *a = &l->items[l->n];
	a->verb = verb;
	const char *text[3] = {table, column, within};
	for (int k = 0; k < 3; k++) {
		a->text[k] = text[k] ? strdup(text[k]) : NULL;
		if (text[k] && !a->text[k]) l->oom = 1;
	}
	l->n++;
}

static jobjectArray bridge_table_access(JNIEnv *env, jclass cls, jlong sqlite, jstring sql) {
	(void)cls;
	OWN_WORK;
	jsize len = (*env)->GetStringLength(env, sql);
	const jchar *chars = (*env)->GetStringChars(env, sql, NULL);
	if (!chars) return NULL;
	access_list l = {0};
	int rc = sqlitedbg_table_access((sqlite3 *)(intptr_t)sqlite, chars, len * (int)sizeof(jchar), collect_access, &l);
	(*env)->ReleaseStringChars(env, sql, chars);
	jobjectArray result = NULL;
	if (l.oom || rc == SQLITE_NOTFOUND) {
		throw_engine(env, l.oom ? SQLITE_NOMEM : rc, l.oom ? "out of memory" : "the debugger does not know this connection");
		goto done;
	}
	// Any other error is one the app is about to get itself; what was reported until then still counts.
	jintArray verbs = (*env)->NewIntArray(env, (jsize)l.n);
	jobjectArray names = verbs ? (*env)->NewObjectArray(env, (jsize)(l.n * 3), g_string, NULL) : NULL;
	if (!names) goto done;
	for (size_t i = 0; i < l.n; i++) {
		jint verb = l.items[i].verb;
		(*env)->SetIntArrayRegion(env, verbs, (jsize)i, 1, &verb);
		for (int k = 0; k < 3; k++) {
			const char *text = l.items[i].text[k];
			if (!text) continue;
			jstring s = utf8_string(env, text, (int)strlen(text));
			if (!s) goto done;
			(*env)->SetObjectArrayElement(env, names, (jsize)(i * 3) + k, s);
			(*env)->DeleteLocalRef(env, s);
		}
	}
	result = (*env)->NewObjectArray(env, 2, g_object, NULL);
	if (result) {
		(*env)->SetObjectArrayElement(env, result, 0, verbs);
		(*env)->SetObjectArrayElement(env, result, 1, names);
	}
done:
	for (size_t i = 0; i < l.n; i++)
		for (int k = 0; k < 3; k++) free(l.items[i].text[k]);
	free(l.items);
	return result;
}

typedef struct column_list {
	char **names;  // table and column of each parameter
	int n;         // parameters
	int oom;
} column_list;

static void collect_column(void *context, int parameter, const char *table, const char *column) {
	column_list *l = (column_list *)context;
	if (parameter < 1 || parameter > l->n) return;
	char **names = l->names + (size_t)(parameter - 1) * 2;
	if (names[1]) return;  // the first place it is used counts
	names[0] = table ? strdup(table) : NULL;
	names[1] = strdup(column);
	if (!names[1] || (table && !names[0])) l->oom = 1;
}

// Any error in sql is one the app is about to get itself.
static jobjectArray bridge_parameter_columns(JNIEnv *env, jclass cls, jlong sqlite, jstring sql, jint count) {
	(void)cls;
	OWN_WORK;
	if (!g_parameter_columns || count < 0) return NULL;
	column_list l = {calloc((size_t)count * 2 + 1, sizeof(char *)), count, 0};
	const jchar *chars = l.names ? (*env)->GetStringChars(env, sql, NULL) : NULL;
	if (chars) {
		jsize len = (*env)->GetStringLength(env, sql);
		g_parameter_columns((sqlite3 *)(intptr_t)sqlite, chars, len * (int)sizeof(jchar), collect_column, &l);
		(*env)->ReleaseStringChars(env, sql, chars);
	}
	jobjectArray result = NULL;
	if (!chars || l.oom) throw_engine(env, SQLITE_NOMEM, "out of memory");
	else result = (*env)->NewObjectArray(env, count * 2, g_string, NULL);
	for (jsize i = 0; l.names && i < count * 2; i++) {
		if (result && l.names[i]) {
			jstring s = utf8_string(env, l.names[i], (int)strlen(l.names[i]));
			if (s) {
				(*env)->SetObjectArrayElement(env, result, i, s);
				(*env)->DeleteLocalRef(env, s);
			} else {
				result = NULL;  // with the exception pending
			}
		}
		free(l.names[i]);
	}
	free(l.names);
	return result;
}

// server connections

static jlong bridge_open_server(JNIEnv *env, jclass cls, jbyteArray path, jboolean writable) {
	(void)cls;
	OWN_WORK;
	jsize n = (*env)->GetArrayLength(env, path);
	char *c_path = malloc((size_t)n + 1);
	if (!c_path) {
		throw_engine(env, SQLITE_NOMEM, "out of memory");
		return 0;
	}
	(*env)->GetByteArrayRegion(env, path, 0, n, (jbyte *)c_path);
	c_path[n] = 0;
	sqlite3 *db = NULL;
	int rc = sqlitedbg_open_server(c_path, writable ? 1 : 0, &db);
	free(c_path);
	if (rc != SQLITE_OK) {
		throw_engine(env, rc, rc == SQLITE_MISUSE ? "no app connection has opened yet" : sqlite3_errstr(rc));
		return 0;
	}
	return (jlong)(intptr_t)db;
}

static void bridge_close(JNIEnv *env, jclass cls, jlong handle) {
	(void)env;
	(void)cls;
	OWN_WORK;
	sqlite3_close_v2((sqlite3 *)(intptr_t)handle);
}

#define CANCELLED_MESSAGE "the query was cancelled"

typedef struct deadline {
	sqlite3 *db;
	int64_t at_ms;   // when the statement is stopped: the call's deadline, or the cap once that has started
	int64_t cap_ms;  // the cap's length, 0 for none (see start_cap_once_locked)
	int64_t slept_ms;  // busy_cb's waits so far
	int cap_started;
	int capped;    // at_ms is the cap, earlier than the call's own deadline
	int hit;       // stopped at at_ms
	int busy_hit;  // stopped at at_ms by busy_cb, while waiting for a lock
	int cancelled;  // set by bridge_interrupt from another thread; read and written with __atomic
} deadline;

// The calls running in bridge_query and bridge_suggest_indexes, so bridge_interrupt reaches a handle only
// while a call is inside it: sqlite3_interrupt must not be called on a connection that is closed or closing.
// Each node lives on its call's stack, linked in and out under g_active_mu.
typedef struct active_call {
	sqlite3 *db;
	deadline *dl;
	struct active_call *next;
} active_call;
static pthread_mutex_t g_active_mu = PTHREAD_MUTEX_INITIALIZER;
static active_call *g_active;

static void active_add(active_call *a) {
	pthread_mutex_lock(&g_active_mu);
	a->next = g_active;
	g_active = a;
	pthread_mutex_unlock(&g_active_mu);
}

static void active_remove(active_call *a) {
	pthread_mutex_lock(&g_active_mu);
	for (active_call **p = &g_active; *p; p = &(*p)->next) {
		if (*p == a) {
			*p = a->next;
			break;
		}
	}
	pthread_mutex_unlock(&g_active_mu);
}

// The flag is what stops the statement: SQLite clears sqlite3_interrupt's own flag when a statement or a
// prepare starts with no other statement active, so an interrupt that lands between two statements of
// this call (the journal-mode check, then the query) would be lost. progress_cb sees the flag at its next
// check; sqlite3_interrupt also stops a step that is between checks.
static jboolean bridge_interrupt(JNIEnv *env, jclass cls, jlong handle) {
	(void)env;
	(void)cls;
	sqlite3 *db = (sqlite3 *)(intptr_t)handle;
	jboolean hit = JNI_FALSE;
	pthread_mutex_lock(&g_active_mu);
	for (active_call *a = g_active; a; a = a->next) {
		if (a->db == db) {
			__atomic_store_n(&a->dl->cancelled, 1, __ATOMIC_RELAXED);
			sqlite3_interrupt(db);
			hit = JNI_TRUE;
		}
	}
	pthread_mutex_unlock(&g_active_mu);
	return hit;
}

// The cap bounds how long a statement holds a lock on the database, which is when the app's own writes
// wait for it, so it starts once the statement holds one: a wait for the app's lock is not counted.
// SQLite takes the lock in the statement's first instructions, before the first progress callback, and
// still holds it in busy_cb while a write waits for the commit's EXCLUSIVE lock.
static void start_cap_once_locked(deadline *d) {
	if (!d->cap_ms || d->cap_started || sqlite3_txn_state(d->db, "main") == SQLITE_TXN_NONE) return;
	d->cap_started = 1;
	int64_t cap_at = now_ms() + d->cap_ms;
	if (cap_at < d->at_ms) {
		d->at_ms = cap_at;
		d->capped = 1;
	}
}

// Whether the database is in WAL mode. PRAGMA journal_mode without a value only reads the mode. Any
// failure counts as not WAL, which is the safe answer: the statement then gets the short cap.
static int is_wal_mode(sqlite3 *db) {
	sqlite3_stmt *st = NULL;
	int wal = 0;
	if (sqlite3_prepare_v2(db, "PRAGMA journal_mode", -1, &st, NULL) == SQLITE_OK && sqlite3_step(st) == SQLITE_ROW) {
		const unsigned char *mode = sqlite3_column_text(st, 0);
		wal = mode && sqlite3_stricmp((const char *)mode, "wal") == 0;
	}
	sqlite3_finalize(st);
	return wal;
}

// Brings d forward to SQLITEDBG_SERVER_NON_WAL_MS from now on a database that is not in WAL mode, and
// marks it capped. Counted from after the mode check, which can wait on the app's lock.
static void cap_non_wal(sqlite3 *db, deadline *d) {
	if (now_ms() + SQLITEDBG_SERVER_NON_WAL_MS < d->at_ms && !is_wal_mode(db)) {
		int64_t cap_at = now_ms() + SQLITEDBG_SERVER_NON_WAL_MS;
		if (cap_at < d->at_ms) {
			d->at_ms = cap_at;
			d->capped = 1;
		}
	}
}

static int progress_cb(void *p) {
	deadline *d = (deadline *)p;
	if (__atomic_load_n(&d->cancelled, __ATOMIC_RELAXED)) return 1;
	start_cap_once_locked(d);
	if (now_ms() < d->at_ms) return 0;
	d->hit = 1;
	return 1;
}

// execute's busy handler, in place of the connection's sqlite3_busy_timeout: it waits as that does, up
// to SQLITEDBG_SERVER_BUSY_MS in all (SQLite counts one statement's waits together too), and also gives
// up at d's limit. SQLite does not call the progress handler during a busy wait, so without this a write
// waiting for the commit's EXCLUSIVE lock, while an app reader holds SHARED (rollback journal), kept
// the write lock, and the app's writes waiting, up to 3 s past the cap.
static int busy_cb(void *p, int count) {
	static const int naps_ms[] = {1, 2, 5, 10, 15, 20, 25, 25, 25, 50, 50, 100};  // sqlite3_busy_timeout's
	deadline *d = (deadline *)p;
	start_cap_once_locked(d);
	int64_t now = now_ms();
	if (now >= d->at_ms) {
		d->hit = 1;
		d->busy_hit = 1;
		return 0;
	}
	int64_t nap = naps_ms[count < 11 ? count : 11];
	if (nap > SQLITEDBG_SERVER_BUSY_MS - d->slept_ms) nap = SQLITEDBG_SERVER_BUSY_MS - d->slept_ms;
	if (nap > d->at_ms - now) nap = d->at_ms - now;
	if (nap <= 0) return 0;
	struct timespec ts = {(time_t)(nap / 1000), (long)(nap % 1000) * 1000000L};
	nanosleep(&ts, NULL);
	d->slept_ms += nap;
	return 1;
}

// Binds v (null, Long, Double, String or byte[]) to parameter idx (from 1).
static int bind_value(JNIEnv *env, sqlite3 *db, sqlite3_stmt *st, int idx, jobject v, const char **message) {
	int rc;
	if (!v) {
		rc = sqlite3_bind_null(st, idx);
	} else if ((*env)->IsInstanceOf(env, v, g_long)) {
		jmethodID m = (*env)->GetMethodID(env, g_long, "longValue", "()J");
		rc = sqlite3_bind_int64(st, idx, (sqlite3_int64)(*env)->CallLongMethod(env, v, m));
	} else if ((*env)->IsInstanceOf(env, v, g_double)) {
		jmethodID m = (*env)->GetMethodID(env, g_double, "doubleValue", "()D");
		rc = sqlite3_bind_double(st, idx, (*env)->CallDoubleMethod(env, v, m));
	} else if ((*env)->IsInstanceOf(env, v, g_string)) {
		jsize len = (*env)->GetStringLength(env, (jstring)v);
		const jchar *chars = (*env)->GetStringChars(env, (jstring)v, NULL);
		if (!chars) return SQLITE_NOMEM;
		rc = sqlite3_bind_text16(st, idx, chars, len * 2, SQLITE_TRANSIENT);
		(*env)->ReleaseStringChars(env, (jstring)v, chars);
	} else {
		jclass bytes_class = (*env)->FindClass(env, "[B");
		int is_bytes = bytes_class && (*env)->IsInstanceOf(env, v, bytes_class);
		if (bytes_class) (*env)->DeleteLocalRef(env, bytes_class);
		if (!is_bytes) {
			*message = "unsupported argument type";
			return SQLITE_MISUSE;
		}
		jsize len = (*env)->GetArrayLength(env, (jbyteArray)v);
		void *copy = malloc(len ? (size_t)len : 1);
		if (!copy) return SQLITE_NOMEM;
		(*env)->GetByteArrayRegion(env, (jbyteArray)v, 0, len, (jbyte *)copy);
		rc = sqlite3_bind_blob64(st, idx, copy, (sqlite3_uint64)len, SQLITE_TRANSIENT);
		free(copy);
	}
	if (rc != SQLITE_OK) {
		*message = sqlite3_errmsg(db);
		return rc;
	}
	return (*env)->ExceptionCheck(env) ? SQLITE_ERROR : SQLITE_OK;
}

// Binds args by position, ? and ?NNN alike: args[i] to parameter i + 1. Their number must be the
// statement's parameter count: a missing one would be bound as NULL and the query would run,
// returning a plausible empty result.
static int bind_positional(JNIEnv *env, sqlite3 *db, sqlite3_stmt *st, jobjectArray args, const char **message) {
	int wanted = sqlite3_bind_parameter_count(st);
	jsize count = (*env)->GetArrayLength(env, args);
	if (count != wanted) {
		char msg[96];
		snprintf(msg, sizeof msg, "the statement has %d parameter(s) but %d argument(s) were given", wanted, (int)count);
		throw_engine(env, SQLITE_RANGE, msg);
		return SQLITE_RANGE;
	}
	for (jsize i = 0; i < count; i++) {
		jobject v = (*env)->GetObjectArrayElement(env, args, i);
		int rc = bind_value(env, db, st, i + 1, v, message);
		if (v) (*env)->DeleteLocalRef(env, v);
		if (rc != SQLITE_OK) return rc;
	}
	return SQLITE_OK;
}

typedef struct {
	char *name;  // UTF-8, not terminated
	size_t len;
	int used;
} bind_key;

// Whether SQLite's parameter name (":id", "@id", "$id" or "?3") is key: written the same, or key
// without the prefix (":", "@" or "$").
static int key_matches(const char *param, const bind_key *key) {
	size_t plen = strlen(param);
	if (plen == key->len && memcmp(param, key->name, plen) == 0) return 1;
	if (key->len == 0 || strchr(":@$?", key->name[0])) return 0;
	return strchr(":@$", param[0]) && plen - 1 == key->len && memcmp(param + 1, key->name, key->len) == 0;
}

// A UTF-8 prefix of at most max bytes ending on a character boundary.
static int utf8_prefix(const unsigned char *s, int len, int max) {
	if (len <= max) return len;
	while (max > 0 && (s[max] & 0xC0) == 0x80) max--;
	return max;
}

// Binds args by name: names[i] (UTF-8) names the parameter args[i] goes to. Every parameter must
// get exactly one value and every name must be used, so a misspelt name fails instead of leaving a
// NULL. The error names a name that matches no parameter even when a parameter also has no value,
// since that name is most likely the parameter's, misspelt.
static int bind_named(JNIEnv *env, sqlite3 *db, sqlite3_stmt *st, jobjectArray args, jobjectArray names,
                      const char **message) {
	jsize n = (*env)->GetArrayLength(env, names);
	if ((*env)->GetArrayLength(env, args) != n) {
		*message = "names and args differ in length";
		return SQLITE_MISUSE;
	}
	bind_key *keys = calloc(n ? (size_t)n : 1, sizeof *keys);
	if (!keys) return SQLITE_NOMEM;
	int rc = SQLITE_OK;
	char msg[320];
	const char *missing = NULL;  // the first parameter with no value; SQLite owns the string
	for (jsize i = 0; i < n && rc == SQLITE_OK; i++) {
		jbyteArray b = (jbyteArray)(*env)->GetObjectArrayElement(env, names, i);
		if (!b) {
			*message = "a parameter name is null";
			rc = SQLITE_MISUSE;
			break;
		}
		jsize len = (*env)->GetArrayLength(env, b);
		keys[i].name = malloc(len ? (size_t)len : 1);
		if (!keys[i].name) rc = SQLITE_NOMEM;
		else {
			(*env)->GetByteArrayRegion(env, b, 0, len, (jbyte *)keys[i].name);
			keys[i].len = (size_t)len;
		}
		(*env)->DeleteLocalRef(env, b);
	}
	int count = sqlite3_bind_parameter_count(st);
	for (int p = 1; p <= count && rc == SQLITE_OK; p++) {
		const char *param = sqlite3_bind_parameter_name(st, p);
		if (!param) {
			snprintf(msg, sizeof msg,
			         "parameter %d has no name (a ? or a gap in the ?NNN numbers): pass args as an array instead", p);
			throw_engine(env, SQLITE_RANGE, msg);
			rc = SQLITE_RANGE;
			break;
		}
		jsize found = -1;
		for (jsize i = 0; i < n; i++) {
			if (!key_matches(param, &keys[i])) continue;
			if (found >= 0) {
				snprintf(msg, sizeof msg, "parameter %.*s is given more than once",
				         utf8_prefix((const unsigned char *)param, (int)strlen(param), 100), param);
				throw_engine(env, SQLITE_RANGE, msg);
				rc = SQLITE_RANGE;
				break;
			}
			found = i;
		}
		if (rc != SQLITE_OK) break;
		if (found < 0) {
			if (!missing) missing = param;
			continue;
		}
		keys[found].used = 1;
		jobject v = (*env)->GetObjectArrayElement(env, args, found);
		rc = bind_value(env, db, st, p, v, message);
		if (v) (*env)->DeleteLocalRef(env, v);
	}
	jsize unused = -1;
	for (jsize i = 0; i < n && unused < 0; i++) {
		if (!keys[i].used) unused = i;
	}
	if (rc == SQLITE_OK && unused >= 0) {
		int shown = utf8_prefix((const unsigned char *)keys[unused].name, (int)keys[unused].len, 100);
		int shown_missing = missing ? utf8_prefix((const unsigned char *)missing, (int)strlen(missing), 100) : 0;
		if (missing) {
			snprintf(msg, sizeof msg, "the statement has no parameter named %.*s, and no value was given for parameter %.*s",
			         shown, keys[unused].name, shown_missing, missing);
		} else {
			snprintf(msg, sizeof msg, "the statement has no parameter named %.*s", shown, keys[unused].name);
		}
		throw_engine(env, SQLITE_RANGE, msg);
		rc = SQLITE_RANGE;
	} else if (rc == SQLITE_OK && missing) {
		snprintf(msg, sizeof msg, "no value was given for parameter %.*s",
		         utf8_prefix((const unsigned char *)missing, (int)strlen(missing), 100), missing);
		throw_engine(env, SQLITE_RANGE, msg);
		rc = SQLITE_RANGE;
	}
	for (jsize i = 0; i < n; i++) free(keys[i].name);
	free(keys);
	return rc;
}

// Prepares sql, which must hold exactly one statement: SQLite compiles only the first statement of a
// string and reads no further than a NUL, so anything after either would be dropped without a word.
// Returns SQLITE_OK with *st set, or a code with *message set (left NULL for sqlite3_errmsg).
static int prepare_one(sqlite3 *db, const jchar *sql, jsize len, sqlite3_stmt **st, const char **message) {
	*st = NULL;
	for (jsize i = 0; i < len; i++) {
		if (sql[i] == 0) {
			*message = "the SQL holds a NUL character, and SQLite reads no further than it";
			return SQLITE_ERROR;
		}
	}
	const void *tail = NULL;
	int rc = sqlite3_prepare16_v2(db, sql, len * 2, st, &tail);
	if (rc != SQLITE_OK) return rc;
	if (!*st) {
		*message = "the SQL holds no statement, only whitespace or comments";
		return SQLITE_ERROR;
	}
	// Whitespace, comments and semicolons prepare to no statement. Anything else is a second
	// statement, also when it fails to prepare: the server's authorizer refuses a write then.
	int left = len * 2 - (int)((const char *)tail - (const char *)sql);
	sqlite3_stmt *next = NULL;
	if (left > 0 && (sqlite3_prepare16_v2(db, tail, left, &next, NULL) != SQLITE_OK || next)) {
		sqlite3_finalize(next);
		sqlite3_finalize(*st);
		*st = NULL;
		*message = "the SQL holds more than one statement; run one statement per call";
		return SQLITE_ERROR;
	}
	return SQLITE_OK;
}

// Makes db read the schema again if the app has changed it (see answers_from_old_schema). Any read of the
// database checks that; a schema that is current is not read again.
static int refresh_schema(sqlite3 *db) {
	sqlite3_stmt *st = NULL;
	int rc = sqlite3_prepare_v2(db, "SELECT 1 FROM sqlite_master LIMIT 0", -1, &st, NULL);
	if (rc == SQLITE_OK) rc = sqlite3_step(st);
	sqlite3_finalize(st);
	return rc;
}

// Whether sql may be a statement that answers from the schema the connection last read, without checking that
// it is current: EXPLAIN (a plan without the index the app just made), PRAGMA foreign_key_check,
// foreign_key_list, index_list, index_info and index_xinfo (nothing for a table the app just made). Not every
// PRAGMA: some, such as compile_options, answer while the app holds an exclusive lock, and a refresh would
// make them wait for it. A word found in a name or a comment costs one short read.
static int answers_from_old_schema(JNIEnv *env, jstring sql) {
	static const char *const words[] = {"explain", "foreign_key_", "index_"};
	jsize len = (*env)->GetStringLength(env, sql);
	const jchar *s = (*env)->GetStringChars(env, sql, NULL);
	if (!s) return 0;
	int found = 0;
	for (size_t w = 0; !found && w < sizeof words / sizeof *words; w++) {
		jsize n = (jsize)strlen(words[w]);
		for (jsize i = 0; !found && i + n <= len; i++) {
			jsize k = 0;
			while (k < n && (s[i + k] >= 'A' && s[i + k] <= 'Z' ? s[i + k] + 32 : s[i + k]) == words[w][k]) k++;
			found = k == n;
		}
	}
	(*env)->ReleaseStringChars(env, sql, s);
	return found;
}

// Prepares sql (one statement, see prepare_one) and binds args to it, by name when names is not NULL
// (bind_named), else by position. Returns 1 with *st set, or 0 with an exception pending and *st NULL.
static int prepare_bound(JNIEnv *env, sqlite3 *db, jstring sql, jobjectArray args, jobjectArray names,
                         sqlite3_stmt **st) {
	*st = NULL;
	const char *message = NULL;
	// A refresh that fails (a busy lock, an I/O error) ends the call: the answer could come from the old schema.
	if (answers_from_old_schema(env, sql)) {
		int rc = refresh_schema(db);
		if (rc != SQLITE_DONE) {
			throw_engine(env, rc, sqlite3_errmsg(db));
			return 0;
		}
	}
	if ((*env)->ExceptionCheck(env)) return 0;
	jsize sql_len = (*env)->GetStringLength(env, sql);
	const jchar *sql_chars = (*env)->GetStringChars(env, sql, NULL);
	if (!sql_chars) return 0;
	int rc = prepare_one(db, sql_chars, sql_len, st, &message);
	(*env)->ReleaseStringChars(env, sql, sql_chars);
	if (rc != SQLITE_OK) {
		throw_engine(env, rc, message ? message : sqlite3_errmsg(db));
		return 0;
	}
	// Both check that every parameter gets a value: a missing one would be bound as NULL and the statement
	// would run, with a plausible result.
	rc = names ? bind_named(env, db, *st, args, names, &message) : bind_positional(env, db, *st, args, &message);
	if (rc != SQLITE_OK && !(*env)->ExceptionCheck(env)) throw_engine(env, rc, message ? message : "cannot bind");
	if ((*env)->ExceptionCheck(env)) {
		sqlite3_finalize(*st);
		*st = NULL;
		return 0;
	}
	return 1;
}

// After the statement: rolls back a transaction left open (a way past the authorizer), which would
// hold a lock on the app's database until the next call. A failure is the call's error unless the
// call already failed: that error is kept. Returns 0 when it threw.
static int end_transaction_backstop(JNIEnv *env, sqlite3 *db) {
	int rc = sqlitedbg_end_transaction(db);
	if (rc == SQLITE_OK) return 1;
	char msg[256];
	snprintf(msg, sizeof msg, "a transaction was left open and rolling it back failed: %s", sqlite3_errmsg(db));
	throw_engine(env, rc, msg);
	return 0;
}

// One cell as a Java object, or NULL for SQL NULL (or on failure, with an exception pending).
// *cut is set when a TEXT or BLOB was cut at its limit, and *bytes grows by what the cell costs the
// result: the TEXT or BLOB bytes kept, 8 for a number.
static jobject cell_value(JNIEnv *env, sqlite3_stmt *st, int col, jint max_text, jint max_blob, int *cut,
                          int64_t *bytes) {
	*cut = 0;
	switch (sqlite3_column_type(st, col)) {
		case SQLITE_INTEGER:
			*bytes += 8;
			return (*env)->CallStaticObjectMethod(env, g_long, g_long_value_of, (jlong)sqlite3_column_int64(st, col));
		case SQLITE_FLOAT:
			*bytes += 8;
			return (*env)->CallStaticObjectMethod(env, g_double, g_double_value_of, (jdouble)sqlite3_column_double(st, col));
		case SQLITE_TEXT: {
			const unsigned char *text = sqlite3_column_text(st, col);
			if (!text) {  // out of memory
				throw_engine(env, SQLITE_NOMEM, "out of memory");
				return NULL;
			}
			int len = sqlite3_column_bytes(st, col);
			int keep = utf8_prefix(text, len, max_text);
			if (keep < len) *cut = 1;
			*bytes += keep;
			return utf8_string(env, (const char *)text, keep);
		}
		case SQLITE_BLOB: {
			const void *blob = sqlite3_column_blob(st, col);
			int len = sqlite3_column_bytes(st, col);
			if (!blob && len > 0) {  // out of memory
				throw_engine(env, SQLITE_NOMEM, "out of memory");
				return NULL;
			}
			int keep = len > max_blob ? max_blob : len;
			if (keep < len) *cut = 1;
			*bytes += keep;
			jbyteArray array = (*env)->NewByteArray(env, keep);
			if (array && keep > 0) (*env)->SetByteArrayRegion(env, array, 0, keep, (const jbyte *)blob);
			return array;
		}
		default:
			return NULL;
	}
}

// Steps st, skipping offset rows, and collects at most max_rows rows within max_total bytes of cells (the
// first row always goes in, so a page makes progress), each TEXT and BLOB cut at max_text and max_blob.
// Returns [columns, rows, counts, decltypes] as NativeBridge.query describes, with *rc the last
// sqlite3_step result and *has_more set when rows were left unread. When *has_more is 0 and *rc is not
// SQLITE_DONE the statement failed: the caller reports it and drops the result. NULL with an exception
// pending when a JNI allocation failed.
#ifdef SQLITEDBG_TEST
enum { TEST_FAIL_NONE, TEST_FAIL_NAMES, TEST_FAIL_ROW, TEST_FAIL_RESULT };
// Host tests: a column named sqlitedbg_test_oom_names, _row or _result makes read_rows fail as a JNI
// allocation would: before the first step, at the first row it keeps, or after the last step.
static int test_fail_point(sqlite3_stmt *st) {
	static const char *const names[] = {"sqlitedbg_test_oom_names", "sqlitedbg_test_oom_row",
	                                    "sqlitedbg_test_oom_result"};
	for (int c = 0; c < sqlite3_column_count(st); c++) {
		const char *name = sqlite3_column_name(st, c);
		for (int i = 0; name && i < 3; i++)
			if (strcmp(name, names[i]) == 0) return i + 1;
	}
	return TEST_FAIL_NONE;
}
#define TEST_FAILS_AT(point) (fail_at == (point))
#else
#define TEST_FAILS_AT(point) 0
#endif

// cancelled, when not NULL, is checked at each row (see bridge_query); execute passes NULL.
static jobjectArray read_rows(JNIEnv *env, sqlite3_stmt *st, jlong offset, jint max_rows, jint max_text, jint max_blob,
                              jint max_total, const int *cancelled, int *rc, int *has_more) {
	jobjectArray result = NULL;
	jlong *cut_cells = NULL;  // row * columns + column of each cut cell
	size_t cut_n = 0, cut_cap = 0;
	*rc = SQLITE_OK;
	*has_more = 0;
#ifdef SQLITEDBG_TEST
	int fail_at = test_fail_point(st);
	if (TEST_FAILS_AT(TEST_FAIL_NAMES)) {
		throw_engine(env, SQLITE_NOMEM, "out of memory");
		return NULL;
	}
#endif

	int ncols = sqlite3_column_count(st);
	jobjectArray columns = (*env)->NewObjectArray(env, ncols, g_string, NULL);
	// The declared type of each column, null for an expression (sqlite3_column_decltype), cut on a
	// character boundary to SQLITEDBG_MAX_COLUMN_META_BYTES, as is each name
	jobjectArray decltypes = columns ? (*env)->NewObjectArray(env, ncols, g_string, NULL) : NULL;
	jobject rows = decltypes ? (*env)->NewObject(env, g_array_list, g_list_init) : NULL;
	if (!rows) goto done;
	for (int c = 0; c < ncols; c++) {
		const char *name = sqlite3_column_name(st, c);
		int name_keep =
		    name ? utf8_prefix((const unsigned char *)name, (int)strlen(name), SQLITEDBG_MAX_COLUMN_META_BYTES) : 0;
		jstring s = utf8_string(env, name ? name : "", name_keep);
		if (!s) goto done;
		(*env)->SetObjectArrayElement(env, columns, c, s);
		(*env)->DeleteLocalRef(env, s);
		const char *decl = sqlite3_column_decltype(st, c);
		if (decl) {
			int keep = utf8_prefix((const unsigned char *)decl, (int)strlen(decl), SQLITEDBG_MAX_COLUMN_META_BYTES);
			jstring d = utf8_string(env, decl, keep);
			if (!d) goto done;
			(*env)->SetObjectArrayElement(env, decltypes, c, d);
			(*env)->DeleteLocalRef(env, d);
		}
	}

	int row_count = 0;
	int64_t total = 0;
	jlong skipped = 0;
	while ((*rc = sqlite3_step(st)) == SQLITE_ROW) {
		if (cancelled && __atomic_load_n(cancelled, __ATOMIC_RELAXED)) {
			throw_engine(env, SQLITE_INTERRUPT, CANCELLED_MESSAGE);
			goto done;
		}
		// A statement with no result columns, such as PRAGMA incremental_vacuum (one empty row per page it
		// frees), does its work row by row: it runs to SQLITE_DONE, uncounted and uncapped, as a reset would
		// stop it part way. The progress handler still bounds it.
		if (ncols == 0) continue;
		if (skipped < offset) {
			skipped++;
			continue;
		}
		if (row_count >= max_rows) {
			*has_more = 1;
			break;
		}
		if (TEST_FAILS_AT(TEST_FAIL_ROW)) {
			throw_engine(env, SQLITE_NOMEM, "out of memory");
			goto done;
		}
		jobjectArray row = (*env)->NewObjectArray(env, ncols, g_object, NULL);
		if (!row) goto done;
		int64_t row_bytes = 0;
		size_t cut_before = cut_n;
		for (int c = 0; c < ncols; c++) {
			int cut;
			jobject cell = cell_value(env, st, c, max_text, max_blob, &cut, &row_bytes);
			if ((*env)->ExceptionCheck(env)) goto done;
			if (cut) {
				if (cut_n == cut_cap) {
					size_t cap = cut_cap ? cut_cap * 2 : 16;
					jlong *grown = realloc(cut_cells, cap * sizeof(jlong));
					if (!grown) {
						throw_engine(env, SQLITE_NOMEM, "out of memory");
						goto done;
					}
					cut_cells = grown;
					cut_cap = cap;
				}
				cut_cells[cut_n++] = (jlong)row_count * ncols + c;
			}
			if (cell) {
				(*env)->SetObjectArrayElement(env, row, c, cell);
				(*env)->DeleteLocalRef(env, cell);
			}
		}
		// The total bounds the host app's heap. One row is bounded by the per-cell limits.
		if (row_count > 0 && total + row_bytes > max_total) {
			(*env)->DeleteLocalRef(env, row);
			cut_n = cut_before;
			*has_more = 1;
			break;
		}
		total += row_bytes;
		(*env)->CallBooleanMethod(env, rows, g_list_add, row);
		(*env)->DeleteLocalRef(env, row);
		if ((*env)->ExceptionCheck(env)) goto done;
		row_count++;
	}

	if (TEST_FAILS_AT(TEST_FAIL_RESULT)) {
		throw_engine(env, SQLITE_NOMEM, "out of memory");
		goto done;
	}
	// {cut cell count, hasMore, then the index of each cut cell}
	jlongArray counts = (*env)->NewLongArray(env, (jsize)(2 + cut_n));
	result = counts ? (*env)->NewObjectArray(env, 4, g_object, NULL) : NULL;
	if (!result) goto done;
	jlong head[2] = {(jlong)cut_n, *has_more};
	(*env)->SetLongArrayRegion(env, counts, 0, 2, head);
	if (cut_n) (*env)->SetLongArrayRegion(env, counts, 2, (jsize)cut_n, cut_cells);
	(*env)->SetObjectArrayElement(env, result, 0, columns);
	(*env)->SetObjectArrayElement(env, result, 1, rows);
	(*env)->SetObjectArrayElement(env, result, 2, counts);
	(*env)->SetObjectArrayElement(env, result, 3, decltypes);

done:
	free(cut_cells);
	return result;
}

static jobjectArray bridge_query(JNIEnv *env, jclass cls, jlong handle, jstring sql, jobjectArray args,
                                 jobjectArray names, jlong offset,
                                 jint max_rows, jint max_text, jint max_blob, jint max_total, jlong deadline_ms) {
	(void)cls;
	OWN_WORK;
	sqlite3 *db = (sqlite3 *)(intptr_t)handle;
	sqlite3_stmt *st = NULL;
	jobjectArray result = NULL;
	deadline dl = {.db = db, .at_ms = (int64_t)deadline_ms};
	active_call active = {db, &dl, NULL};
	int handler_set = 0;
	int rc, has_more;

	// From here until done, bridge_interrupt can reach this call; it is removed there.
	active_add(&active);
	if (now_ms() >= dl.at_ms) {
		throw_engine(env, SQLITE_INTERRUPT, "the time limit passed before the query started");
		goto done;
	}
	if (!prepare_bound(env, db, sql, args, names, &st)) {
		if (__atomic_load_n(&dl.cancelled, __ATOMIC_RELAXED) && sqlite3_errcode(db) == SQLITE_INTERRUPT) {
			(*env)->ExceptionClear(env);
			throw_engine(env, SQLITE_INTERRUPT, CANCELLED_MESSAGE);
		}
		goto done;
	}
	// Preparing can wait on the app's lock to read the schema. A short read would then return its rows
	// before the progress handler's first callback, so check again before it starts, as execute does.
	if (now_ms() >= dl.at_ms) {
		throw_engine(env, SQLITE_INTERRUPT, "the time limit passed while the query waited to start");
		goto done;
	}

	// Every server tool runs its statements here, so this is the one place that bounds a read on a database
	// that is not in WAL mode: it holds a SHARED lock until the statement ends, and the app's commit gives
	// up after requery's 2500 ms busy timeout (see SQLITEDBG_SERVER_NON_WAL_MS). The mode is read per call.
	// The cap starts once the read holds its lock (start_cap_once_locked).
	if (now_ms() + SQLITEDBG_SERVER_NON_WAL_MS < dl.at_ms && !is_wal_mode(db)) dl.cap_ms = SQLITEDBG_SERVER_NON_WAL_MS;

	// SQLite checks the handler every 1000 virtual machine steps and stops the statement when it
	// returns non-zero; it is cleared before this returns, so it never outlives `dl`.
	sqlite3_progress_handler(db, 1000, progress_cb, &dl);
	handler_set = 1;

	// A statement that ends within 1,000 VM steps never reaches progress_cb, and its first step clears
	// sqlite3_interrupt's flag: a cancel that came before it would otherwise be ignored. This check stops
	// one that came before here; read_rows' check of each row stops one that came between here and the
	// first step. A statement that ends with no row after such a late cancel has finished and keeps its
	// result.
	if (__atomic_load_n(&dl.cancelled, __ATOMIC_RELAXED)) {
		throw_engine(env, SQLITE_INTERRUPT, CANCELLED_MESSAGE);
		goto done;
	}
#ifdef SQLITEDBG_JNI_TEST
	// Host JNI test only (test.sh defines it; the CMake build never does): a cancel that lands between the
	// check above and the first step, which a race reaches only by chance.
	if (strncmp(sqlite3_sql(st), "/*cancel-before-first-step*/", 28) == 0) bridge_interrupt(env, cls, handle);
#endif
	result = read_rows(env, st, offset, max_rows, max_text, max_blob, max_total, &dl.cancelled, &rc, &has_more);
	if (result && !has_more && rc != SQLITE_DONE) {
		result = NULL;
		// Cancelled only when the statement was stopped: one that finished first keeps its result.
		if (rc == SQLITE_INTERRUPT && __atomic_load_n(&dl.cancelled, __ATOMIC_RELAXED)) {
			throw_engine(env, SQLITE_INTERRUPT, CANCELLED_MESSAGE);
		} else if (dl.hit && rc == SQLITE_INTERRUPT && dl.capped) {
			char msg[256];
			snprintf(msg, sizeof msg,
			         "the statement was stopped after %.1f s: this database is not in WAL mode, so a longer read would "
			         "block the app's own writes. Use a narrower query or a LIMIT; a database in WAL mode has no such limit",
			         SQLITEDBG_SERVER_NON_WAL_MS / 1000.0);
			throw_engine(env, SQLITE_INTERRUPT, msg);
		} else if (dl.hit && rc == SQLITE_INTERRUPT) throw_engine(env, SQLITE_INTERRUPT, "the query ran past its time limit");
		else throw_engine(env, rc, sqlite3_errmsg(db));
	}

done:
	if (handler_set) sqlite3_progress_handler(db, 0, NULL, NULL);
	sqlite3_finalize(st);
	// Before the rollback below: an interrupt that reached it could make it fail. A late sqlite3_interrupt
	// left set is cleared by SQLite when the next statement or prepare starts.
	active_remove(&active);
	if (!end_transaction_backstop(env, db)) result = NULL;
	return result;
}

// Reports a statement that the time limit or the cap stopped, as execute's error, and returns 1; returns 0
// when rc is not that, for the caller to report. Used for a failed step and for a failed commit at reset.
static int throw_if_stopped(JNIEnv *env, const deadline *dl, int rc) {
	// busy_cb giving up makes the step or the commit fail with SQLITE_BUSY; SQLite then rolls back
	if (dl->busy_hit && rc == SQLITE_BUSY && dl->capped) {
		char msg[320];
		snprintf(msg, sizeof msg,
		         "the statement was stopped after %.1f s and rolled back: it was waiting for another connection to finish "
		         "reading the database, and a write holds the database's write lock, so waiting longer would make the "
		         "app's own writes fail. Try it again",
		         SQLITEDBG_SERVER_NON_WAL_MS / 1000.0);
		throw_engine(env, SQLITE_INTERRUPT, msg);
	} else if (dl->hit && rc == SQLITE_INTERRUPT && dl->capped) {
		char msg[256];
		snprintf(msg, sizeof msg,
		         "the statement was stopped after %.1f s and rolled back: a write holds the database's write lock, so a "
		         "longer one would make the app's own writes fail. Change fewer rows per call",
		         SQLITEDBG_SERVER_NON_WAL_MS / 1000.0);
		throw_engine(env, SQLITE_INTERRUPT, msg);
	} else if (dl->hit && (rc == SQLITE_INTERRUPT || rc == SQLITE_BUSY)) {
		throw_engine(env, SQLITE_INTERRUPT, "the statement ran past its time limit");
	} else return 0;
	return 1;
}

// Whether SQLite rolled back a writing statement whose commit failed with rc: it does for a lock, a
// constraint, a full disk or an interrupt; after an I/O error or corruption it cannot say what reached the file.
static int commit_failure_rolled_back(int rc) {
	int primary = rc & 0xff;
	return primary == SQLITE_BUSY || primary == SQLITE_LOCKED || primary == SQLITE_CONSTRAINT || primary == SQLITE_FULL ||
	       primary == SQLITE_INTERRUPT;
}

// Replaces the exception pending from a failed allocation while execute built its result, for one that also
// says what became of the write, so a caller can tell whether a retry repeats it. The statement had run, and
// finalize (finalize_rc) commits what an unfinished one changed: execute runs only in autocommit, so a
// finalize that succeeds has committed it. The code stays SQLITE_NOMEM, so no caller takes finalize_rc (an
// interrupt, say) for the cause. If the replacement cannot be built either, the OutOfMemoryError from building
// it is pending instead, and does not say what became of the write: accepted, as that takes a second
// allocation failure right after the first, and reserving the replacement would mean building it before every
// write. The pending exception is put back only if building the replacement fails without an exception.
static void report_unfinished_write(JNIEnv *env, int finalize_rc) {
	char msg[256];
	if (finalize_rc == SQLITE_OK)
		snprintf(msg, sizeof msg,
		         "out of memory while reading the rows the statement returned; the write was committed, so do not repeat it");
	else if (commit_failure_rolled_back(finalize_rc))
		snprintf(msg, sizeof msg,
		         "out of memory while reading the rows the statement returned; committing the write failed (%.100s), "
		         "and nothing it changed was kept",
		         sqlite3_errstr(finalize_rc));
	else
		snprintf(msg, sizeof msg,
		         "out of memory while reading the rows the statement returned; finishing the write failed (%.100s), "
		         "so it may not have been committed",
		         sqlite3_errstr(finalize_rc));
	jthrowable pending = (*env)->ExceptionOccurred(env);
	(*env)->ExceptionClear(env);
	throw_engine(env, SQLITE_NOMEM, msg);
	if (pending && !(*env)->ExceptionCheck(env)) (*env)->Throw(env, pending);
}

// Runs one statement that writes on a writable server connection (ADFA-7298), and returns the rows it
// returns (RETURNING) as read_rows does, within the same limits (ADFA-7304): [columns, rows, counts,
// decltypes, {changes, last_insert_rowid}]. changes is the rows the statement itself inserted, updated or
// deleted (sqlite3_changes64), or 0 when it changed none, such as CREATE TABLE, which leaves
// sqlite3_changes64 at the previous write's count (ADFA-7131 comment 41489). last_insert_rowid is the rowid
// of the last row the statement inserted into a rowid table, and INT64_MIN when it inserted none: SQLite
// never assigns that rowid itself, so only a row inserted explicitly with it reads as none (accepted), while
// 0 and other negative rowids are reported as they are. Inserts made by a trigger do not count: SQLite
// restores the value when the trigger ends.
// With RETURNING, SQLite makes every change, and buffers every returned row, in the first sqlite3_step
// (ADFA-7304 comment 41621). So a statement stopped at the row limit is reset, which commits all its changes
// and leaves changes counting every row written, even when the cap's time ran out after the last progress
// callback: the reset's commit calls none. A statement with no result columns that steps once per change,
// such as PRAGMA incremental_vacuum, is not capped: read_rows runs it to SQLITE_DONE. A statement that fails at any
// step, even after rows came back, returns only the error. SQLite rolls it back whole, except that FAIL conflict
// resolution keeps the rows changed before the failing one, which the error then counts, and may keep rows triggers
// or foreign key actions wrote, which it cannot.
static jobjectArray bridge_execute(JNIEnv *env, jclass cls, jlong handle, jstring sql, jobjectArray args,
                                   jobjectArray names, jint max_rows, jint max_text, jint max_blob, jint max_total,
                                   jlong deadline_ms) {
	(void)cls;
	OWN_WORK;
	sqlite3 *db = (sqlite3 *)(intptr_t)handle;
	sqlite3_stmt *st = NULL;
	jobjectArray result = NULL;
	deadline dl = {.db = db, .at_ms = (int64_t)deadline_ms};
	int handler_set = 0;
	int report_write_outcome = 0;  // building the result failed with an exception pending: say what became of the write
	int rc, has_more;

	if (now_ms() >= dl.at_ms) {
		throw_engine(env, SQLITE_INTERRUPT, "the time limit passed before the statement started");
		goto done;
	}
	// A transaction left open (a way past the authorizer, then a refused rollback) would hold this write
	// uncommitted until the backstop below rolled it back, after the call reported it as written.
	if (!end_transaction_backstop(env, db)) goto done;
	if (!prepare_bound(env, db, sql, args, names, &st)) goto done;
	// Preparing can wait on the app's lock to read the schema. A short write would then run to its
	// commit before the progress handler's first callback, so check again before it starts.
	if (now_ms() >= dl.at_ms) {
		throw_engine(env, SQLITE_INTERRUPT, "the time limit passed while the statement waited to start");
		goto done;
	}
	// query is the tool for a read; a statement that changes nothing here would only cost an approval.
	if (sqlite3_stmt_readonly(st)) {
		throw_engine(env, SQLITE_ERROR, "the statement does not write; run it with query");
		goto done;
	}

	// A write holds the database's write lock until it ends, in every journal mode, and the app's own
	// writes wait for it only as long as requery's busy timeout: cap it as a non-WAL read is capped,
	// from when it holds the lock (start_cap_once_locked), and while it waits to commit (busy_cb).
	dl.cap_ms = SQLITEDBG_SERVER_NON_WAL_MS;
	sqlite3_progress_handler(db, 1000, progress_cb, &dl);
	sqlite3_busy_handler(db, busy_cb, &dl);
	handler_set = 1;

	sqlite3_int64 total_before = sqlite3_total_changes64(db);
	// the connection is cached and keeps its value across statements: without this an UPDATE would
	// report the rowid of an earlier execute's INSERT. Not 0, SQLite's own "none": 0 is a valid rowid.
	sqlite3_set_last_insert_rowid(db, INT64_MIN);
	jobjectArray rows = read_rows(env, st, 0, max_rows, max_text, max_blob, max_total, NULL, &rc, &has_more);
	if (!rows) {
		if (rc == SQLITE_OK || rc == SQLITE_ROW || rc == SQLITE_DONE) {
			report_write_outcome = 1;
			goto done;
		}
		// The statement failed before its result was built: that failure, and what SQLite kept of the
		// write, are the outcome, not the allocation.
		(*env)->ExceptionClear(env);
	}
	if (rows && has_more) {
		// Commits every change, not only those of the rows read; the commit itself can fail.
		rc = sqlite3_reset(st);
		if (rc != SQLITE_OK) {
			if (throw_if_stopped(env, &dl, rc)) goto done;
			int rolled_back = commit_failure_rolled_back(rc);
			char msg[256];
			snprintf(msg, sizeof msg, "the statement could not be committed, and %s: %s",
			         rolled_back ? "nothing it changed was kept" : "what it changed may not have been kept",
			         sqlite3_errmsg(db));
			throw_engine(env, rc, msg);
			goto done;
		}
	} else if (rc != SQLITE_DONE) {
		if (throw_if_stopped(env, &dl, rc)) {
			// reported
		} else if (sqlite3_total_changes64(db) != total_before) {
			// FAIL conflict resolution (OR FAIL, ON CONFLICT FAIL, RAISE(FAIL)) keeps, and in autocommit
			// commits, the rows changed before the failing one, and sqlite3_changes64 counts them; ABORT and
			// ROLLBACK keep none, and set it to 0. The total cannot tell them apart: it also counts the rows
			// triggers wrote, and moves even when ABORT rolls them back. A trigger's own RAISE(FAIL) keeps what
			// the trigger wrote before it, with sqlite3_changes64 at 0, so 0 does not prove nothing was kept.
			sqlite3_int64 kept = sqlite3_changes64(db);
			char msg[512];
			// The total also counts what triggers and foreign key actions wrote: only a total past the statement's
			// own count means they wrote rows that may have been kept with it.
			int others = sqlite3_total_changes64(db) - total_before > kept;
			if (kept > 0)
				snprintf(msg, sizeof msg, "%.300s. The %lld %s it changed before the failure %s kept: FAIL conflict resolution keeps them%s",
				         sqlite3_errmsg(db), (long long)kept, kept == 1 ? "row" : "rows", kept == 1 ? "was" : "were",
				         others ? ", and rows written by triggers or foreign key actions may also have been kept" : "");
			else
				snprintf(msg, sizeof msg,
				         "%.300s. Rows written by triggers or foreign key actions may have been kept: check the data before retrying",
				         sqlite3_errmsg(db));
			throw_engine(env, rc, msg);
		} else throw_engine(env, rc, sqlite3_errmsg(db));
		goto done;
	}
	jlong out[2];
	out[0] = sqlite3_total_changes64(db) == total_before ? 0 : (jlong)sqlite3_changes64(db);
	out[1] = (jlong)sqlite3_last_insert_rowid(db);
	jlongArray counts = (*env)->NewLongArray(env, 2);
	result = counts ? (*env)->NewObjectArray(env, 5, g_object, NULL) : NULL;
	if (!result) {
		report_write_outcome = 1;
		goto done;
	}
	(*env)->SetLongArrayRegion(env, counts, 0, 2, out);
	for (int i = 0; i < 4; i++) {
		jobject part = (*env)->GetObjectArrayElement(env, rows, i);
		(*env)->SetObjectArrayElement(env, result, i, part);
		(*env)->DeleteLocalRef(env, part);
	}
	(*env)->SetObjectArrayElement(env, result, 4, counts);

done:
	// The progress handler goes first, as it can no longer matter. Finalizing commits a statement that is
	// unfinished (a JNI or SQLite allocation failed while rows were read), and busy_cb, still set, bounds
	// that commit's wait; only then is the connection's busy timeout restored, as sqlitedbg_open_server set it.
	if (handler_set) sqlite3_progress_handler(db, 0, NULL, NULL);
	// A statement that ran and was left unfinished is committed by finalize, whose result says whether it was.
	int ran = st && sqlite3_stmt_status(st, SQLITE_STMTSTATUS_RUN, 0) > 0;
	int finalize_rc = sqlite3_finalize(st);
	if (handler_set) sqlite3_busy_timeout(db, SQLITEDBG_SERVER_BUSY_MS);
	if (report_write_outcome && ran) report_unfinished_write(env, finalize_rc);
	if (!end_transaction_backstop(env, db)) result = NULL;
	return result;
}

// Index suggestions: [candidates, then sql, indexes and plan for each statement] (sqlite3_expert_report).
static void bridge_track_changes(JNIEnv *env, jclass cls, jlong sqlite, jboolean on) {
	(void)cls;
	OWN_WORK;
	int rc = sqlitedbg_track_changes((sqlite3 *)(intptr_t)sqlite, on);
	if (rc != SQLITE_OK) throw_engine(env, rc, "cannot list the rows a transaction changes");
}

// Runs sql, a SELECT of one value without a table, on the app's connection sqlite, which this thread is using, and returns whether
// the value is true. Without tables and recursion, which the authorizer refuses, only a function of the app's can take long.
static jboolean bridge_evaluate(JNIEnv *env, jclass cls, jlong sqlite, jstring sql, jobjectArray args) {
	(void)cls;
	OWN_WORK;
	sqlite3 *db = (sqlite3 *)(intptr_t)sqlite;
	sqlite3_stmt *st = NULL;
	const char *message = NULL;
	jboolean met = JNI_FALSE;
	jsize len = (*env)->GetStringLength(env, sql);
	const jchar *chars = (*env)->GetStringChars(env, sql, NULL);
	if (!chars) return JNI_FALSE;
	int rc = sqlitedbg_begin_expression(db);
	if (rc != SQLITE_OK) {
		(*env)->ReleaseStringChars(env, sql, chars);
		throw_engine(env, rc, sqlite3_errstr(rc));
		return JNI_FALSE;
	}
	// Not prepare_bound, which can read the schema.
	rc = prepare_one(db, chars, len, &st, &message);
	(*env)->ReleaseStringChars(env, sql, chars);
	// The app's functions may use tables.
	sqlitedbg_end_guest(db, 1);
	sqlitedbg_own_statement(db, 1);
	if (rc == SQLITE_OK) rc = bind_positional(env, db, st, args, &message);
	if (rc == SQLITE_OK) {
		rc = sqlite3_step(st);
		met = rc == SQLITE_ROW && sqlite3_column_int(st, 0) != 0;
		if (rc == SQLITE_ROW || rc == SQLITE_DONE) rc = SQLITE_OK;
	}
	if (rc != SQLITE_OK && !(*env)->ExceptionCheck(env)) throw_engine(env, rc, message ? message : sqlite3_errmsg(db));
	sqlite3_finalize(st);
	sqlitedbg_own_statement(db, 0);
	return met;
}

// Interrupts what runs on the app's connection sqlite, from another thread. The caller knows that the connection is open.
static void bridge_interrupt_app(JNIEnv *env, jclass cls, jlong sqlite) {
	(void)env;
	(void)cls;
	sqlite3_interrupt((sqlite3 *)(intptr_t)sqlite);
}

// The type a table's column was declared with, or NULL if there is none or no such column, as in a view.
static jstring bridge_column_type(JNIEnv *env, jclass cls, jlong sqlite, jbyteArray table, jbyteArray column) {
	(void)cls;
	OWN_WORK;
	const char *type = NULL;
	char *t = utf8_copy(env, table), *c = t ? utf8_copy(env, column) : NULL;
	int rc = c ? sqlite3_table_column_metadata((sqlite3 *)(intptr_t)sqlite, NULL, t, c, &type, NULL, NULL, NULL, NULL) : SQLITE_NOMEM;
	free(t);
	free(c);
	return rc == SQLITE_OK && type ? utf8_string(env, type, (int)strlen(type)) : NULL;
}

// Runs one statement of the user's on the app's connection sqlite, which this thread is using and which runs none: a query, or with
// writes an INSERT, UPDATE, DELETE or REPLACE inside the app's transaction. Returns what bridge_execute does, with a third
// count, of sqlitedbg_changes_left_out. The app's changes() and last_insert_rowid() stay. A write that fails changes nothing;
// one that the time limit stops, among others, ends the app's transaction, so the caller must check. bridge_interrupt reaches
// a query only.
static jobjectArray bridge_run_as_guest(JNIEnv *env, jclass cls, jlong sqlite, jstring sql, jbyteArray sql_utf8, jobjectArray args,
                                        jobjectArray names, jlong offset, jint max_rows, jint max_text, jint max_blob,
                                        jint max_total, jlong deadline_ms, jboolean writes) {
	(void)cls;
	OWN_WORK;
	sqlite3 *db = (sqlite3 *)(intptr_t)sqlite;
	sqlite3_stmt *st = NULL;
	jobjectArray result = NULL;
	deadline dl = {.db = db, .at_ms = (int64_t)deadline_ms};
	active_call active = {db, &dl, NULL};
	int rc, has_more, keep = 0;
	if (writes) {
		char *text = utf8_copy(env, sql_utf8);
		if (!text) return NULL;
		int dml = sqlitedbg_is_dml(text);
		free(text);
		if (!dml || !g_set_changes) {
			throw_engine(env, SQLITE_ERROR, dml ? "the app's SQLite library is too old for this" : "only an INSERT, UPDATE, DELETE or REPLACE can run here");
			return NULL;
		}
	}
	sqlite3_int64 rowid = sqlite3_last_insert_rowid(db), changes = sqlite3_changes64(db);
	if ((rc = sqlitedbg_begin_guest(db, writes)) != SQLITE_OK) {
		throw_engine(env, rc, rc == SQLITE_MISUSE ? "no transaction is open" : sqlite3_errstr(rc));
		return NULL;
	}
	if (!writes) active_add(&active);
	if (now_ms() >= dl.at_ms) {
		throw_engine(env, SQLITE_INTERRUPT, "the time limit passed before the statement started");
		goto done;
	}
	if (!prepare_bound(env, db, sql, args, names, &st)) goto done;
	if (!sqlite3_stmt_readonly(st) == !writes) {
		throw_engine(env, SQLITE_ERROR, writes ? "the statement does not write" : "the statement writes; only a query can run here");
		goto done;
	}
	if (__atomic_load_n(&dl.cancelled, __ATOMIC_RELAXED)) {
		throw_engine(env, SQLITE_INTERRUPT, CANCELLED_MESSAGE);
		goto done;
	}
	// requery sets its own only while a statement of the app's runs.
	sqlite3_progress_handler(db, 1000, progress_cb, &dl);
	sqlite3_set_last_insert_rowid(db, INT64_MIN);
	jobjectArray rows = read_rows(env, st, offset, max_rows, max_text, max_blob, max_total, &dl.cancelled, &rc, &has_more);
	if (rows && !has_more && rc != SQLITE_DONE) {
		const char *message = rc != SQLITE_INTERRUPT                                 ? sqlite3_errmsg(db)
		                      : __atomic_load_n(&dl.cancelled, __ATOMIC_RELAXED) ? CANCELLED_MESSAGE
		                      : dl.hit                                               ? "the statement ran past its time limit"
		                                                                             : sqlite3_errmsg(db);
		throw_engine(env, rc, message);
		goto done;
	}
	if (!rows) goto done;
	jlong counts[3] = {writes ? (jlong)sqlite3_changes64(db) : 0, (jlong)sqlite3_last_insert_rowid(db),
	                   (jlong)sqlitedbg_changes_left_out(db)};
	jlongArray out = (*env)->NewLongArray(env, 3);
	result = out ? (*env)->NewObjectArray(env, 5, g_object, NULL) : NULL;
	if (!result) goto done;
	(*env)->SetLongArrayRegion(env, out, 0, 3, counts);
	for (int i = 0; i < 4; i++) {
		jobject part = (*env)->GetObjectArrayElement(env, rows, i);
		(*env)->SetObjectArrayElement(env, result, i, part);
		(*env)->DeleteLocalRef(env, part);
	}
	(*env)->SetObjectArrayElement(env, result, 4, out);
	keep = 1;

done:
	sqlite3_progress_handler(db, 0, NULL, NULL);
	sqlite3_finalize(st);
	if (!writes) active_remove(&active);
	rc = sqlitedbg_end_guest(db, keep);
	sqlite3_set_last_insert_rowid(db, rowid);
	if (writes) g_set_changes(db, changes);
	if (rc != SQLITE_OK && !(*env)->ExceptionCheck(env)) {
		throw_engine(env, rc, sqlite3_errmsg(db));
		return NULL;
	}
	return result;
}

static jobjectArray bridge_suggest_indexes(JNIEnv *env, jclass cls, jlong handle, jbyteArray sql_utf8, jint sample,
                                           jlong deadline_ms) {
	(void)cls;
	OWN_WORK;
	sqlite3 *db = (sqlite3 *)(intptr_t)handle;
	deadline dl = {.db = db, .at_ms = (int64_t)deadline_ms};
	active_call active = {db, &dl, NULL};
	sqlite3expert *ex = NULL;
	char *err = NULL;
	jobjectArray result = NULL;

	if (now_ms() >= dl.at_ms) {
		throw_engine(env, SQLITE_INTERRUPT, "the time limit passed before the analysis started");
		return NULL;
	}
	jsize len = (*env)->GetArrayLength(env, sql_utf8);
	char *text = malloc((size_t)len + 1);
	if (!text) {
		throw_engine(env, SQLITE_NOMEM, "out of memory");
		return NULL;
	}
	(*env)->GetByteArrayRegion(env, sql_utf8, 0, len, (jbyte *)text);
	text[len] = 0;
	if (memchr(text, 0, (size_t)len)) {
		free(text);
		throw_engine(env, SQLITE_ERROR, "the SQL holds a NUL character, and SQLite reads no further than it");
		return NULL;
	}
	// As in bridge_query: bridge_interrupt reaches this call from here until it is removed below. progress_cb
	// sees the flag on expert's own connections too, and sqlitedbg_expert_run checks it between its steps.
	active_add(&active);
	// Sampling reads the app's rows on db, holding its SHARED lock on a database not in WAL mode: the same cap as a query.
	if (sample > 0) cap_non_wal(db, &dl);
	sqlite3_progress_handler(db, 1000, progress_cb, &dl);
	int rc = sqlitedbg_expert_run(db, text, sample, progress_cb, &dl, &ex, &err);
	sqlite3_progress_handler(db, 0, NULL, NULL);
	active_remove(&active);
	free(text);
	if (rc != SQLITE_OK) {
		// An interrupt can surface as another code (expert reading the schema fails with SQLITE_ERROR): once the
		// call is cancelled any failure is the cancel.
		if (__atomic_load_n(&dl.cancelled, __ATOMIC_RELAXED)) {
			throw_engine(env, SQLITE_INTERRUPT, CANCELLED_MESSAGE);
		} else if (dl.hit && dl.capped) {
			char msg[256];
			snprintf(msg, sizeof msg,
			         "sampling was stopped after %.1f s: this database is not in WAL mode, so a longer read would block "
			         "the app's own writes. Use a lower sample, or 0; a database in WAL mode has no such limit",
			         SQLITEDBG_SERVER_NON_WAL_MS / 1000.0);
			throw_engine(env, SQLITE_INTERRUPT, msg);
		} else if (dl.hit) throw_engine(env, SQLITE_INTERRUPT, "the analysis ran past its time limit");
		else throw_engine(env, rc, err ? err : sqlite3_errstr(rc));
		sqlite3_free(err);
		return NULL;
	}
	int n = sqlite3_expert_count(ex);
	result = (*env)->NewObjectArray(env, 1 + 3 * n, g_string, NULL);
	for (int i = -1; result && i < n; i++) {
		static const int kinds[] = {EXPERT_REPORT_SQL, EXPERT_REPORT_INDEXES, EXPERT_REPORT_PLAN};
		for (int k = 0; k < (i < 0 ? 1 : 3); k++) {
			const char *r = sqlite3_expert_report(ex, i < 0 ? 0 : i, i < 0 ? EXPERT_REPORT_CANDIDATES : kinds[k]);
			if (!r) continue;
			jstring js = utf8_string(env, r, (int)strlen(r));
			if (!js) {
				result = NULL;
				break;
			}
			(*env)->SetObjectArrayElement(env, result, i < 0 ? 0 : 1 + 3 * i + k, js);
			(*env)->DeleteLocalRef(env, js);
		}
	}
	sqlite3_expert_destroy(ex);
	return result;
}

// SQLite's parse tree of sql, one statement, which is prepared but never run; NULL for a statement that has none.
static jstring bridge_parse_tree(JNIEnv *env, jclass cls, jlong handle, jstring sql, jint max_bytes) {
	(void)cls;
	OWN_WORK;
	sqlite3 *db = (sqlite3 *)(intptr_t)handle;
	if (!g_parse_tree) {
		throw_engine(env, SQLITE_ERROR, NO_TREE_PRINTER);
		return NULL;
	}
	jsize len = (*env)->GetStringLength(env, sql);
	const jchar *chars = (*env)->GetStringChars(env, sql, NULL);
	if (!chars) return NULL;
	sqlite3_stmt *st = NULL;
	const char *message = NULL;
	char *tree = NULL;
	// A write is prepared as execute would: preparing changes nothing, and st is never stepped.
	int rc = sqlitedbg_authorize(db, 1);
	if (rc == SQLITE_OK) rc = prepare_one(db, chars, len, &st, &message);
	(*env)->ReleaseStringChars(env, sql, chars);
	if (rc == SQLITE_OK) {
		tree = g_parse_tree(db, sqlite3_sql(st), max_bytes, &rc);
		if (rc == SQLITE_TOOBIG) message = TREE_TOO_BIG;
	}
	if (rc != SQLITE_OK) throw_engine(env, rc, message ? message : sqlite3_errmsg(db));
	sqlite3_finalize(st);
	int restored = sqlitedbg_authorize(db, 0);
	if (restored != SQLITE_OK) throw_engine(env, restored, "cannot make the connection read-only again");
	jstring result = tree && !(*env)->ExceptionCheck(env) ? utf8_string(env, tree, (int)strlen(tree)) : NULL;
	sqlite3_free(tree);
	return result;
}

// Sets element i to text, if not NULL. Returns 0 with an exception pending.
static int set_utf8(JNIEnv *env, jobjectArray array, jsize i, const char *text) {
	if (!text) return 1;
	jstring s = utf8_string(env, text, (int)strlen(text));
	if (!s) return 0;
	(*env)->SetObjectArrayElement(env, array, i, s);
	(*env)->DeleteLocalRef(env, s);
	return 1;
}

// {tree, error, and an id, a parent and a detail for each step of the plan} of the first statement in sql_utf8, on a
// connection of the app that this thread is using. Not through prepare_one: that compiles a PRAGMA, which SQLite can
// carry out there and then, also after EXPLAIN. So only a statement with a tree gets a plan.
static jobjectArray bridge_explain_statement(JNIEnv *env, jclass cls, jlong sqlite, jbyteArray sql_utf8, jint max_bytes) {
	(void)cls;
	OWN_WORK;
	static const char explain[] = "EXPLAIN QUERY PLAN ";
	const size_t prefix = sizeof explain - 1;
	sqlite3 *db = (sqlite3 *)(intptr_t)sqlite;
	if (!g_parse_tree || !g_set_changes) {
		throw_engine(env, SQLITE_ERROR, NO_TREE_PRINTER);
		return NULL;
	}
	jsize len = (*env)->GetArrayLength(env, sql_utf8);
	char *text = malloc(prefix + (size_t)len + 1);
	if (!text) {
		throw_engine(env, SQLITE_NOMEM, "out of memory");
		return NULL;
	}
	memcpy(text, explain, prefix);
	(*env)->GetByteArrayRegion(env, sql_utf8, 0, len, (jbyte *)text + prefix);
	text[prefix + (size_t)len] = 0;

	sqlitedbg_own_statement(db, 1);
	int rc = SQLITE_OK;
	char *tree = g_parse_tree(db, text + prefix, max_bytes, &rc);
	// Copied, as the plan's own calls replace it
	char *error = rc == SQLITE_OK ? NULL : sqlite3_mprintf("%s", rc == SQLITE_TOOBIG ? TREE_TOO_BIG : sqlite3_errmsg(db));
	sqlite3_stmt *plan = NULL;
	jsize steps = 0;
	// The app's statement can depend on it: INSERT ... SELECT ... WHERE changes() = 0
	const sqlite3_int64 changes = sqlite3_changes64(db);
	if (rc == SQLITE_TOOBIG || (rc == SQLITE_OK && tree)) {
		rc = sqlite3_prepare_v2(db, text, -1, &plan, NULL);
		if (rc == SQLITE_OK) {
			while ((rc = sqlite3_step(plan)) == SQLITE_ROW) steps++;
			if (rc == SQLITE_DONE) rc = sqlite3_reset(plan);
		}
		if (rc != SQLITE_OK) {
			steps = 0;
			if (!error) error = sqlite3_mprintf("no query plan: %s", sqlite3_errmsg(db));
		}
	}
	free(text);

	jobjectArray result = (*env)->NewObjectArray(env, 2 + steps * 3, g_string, NULL);
	int ok = result && set_utf8(env, result, 0, tree) && set_utf8(env, result, 1, error);
	for (jsize i = 0; ok && i < steps && sqlite3_step(plan) == SQLITE_ROW; i++) {
		static const int columns[] = {0, 1, 3};  // id, parent and detail; 2 is not used
		for (int c = 0; ok && c < 3; c++) ok = set_utf8(env, result, 2 + i * 3 + c, (const char *)sqlite3_column_text(plan, columns[c]));
	}
	sqlite3_finalize(plan);
	g_set_changes(db, changes);
	sqlitedbg_own_statement(db, 0);
	sqlite3_free(error);
	sqlite3_free(tree);
	return ok ? result : NULL;
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
	(void)reserved;
	JNIEnv *env;
	if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;

	g_object = global_class(env, "java/lang/Object");
	if (!g_object) return JNI_ERR;
	g_string = global_class(env, "java/lang/String");
	if (!g_string) return JNI_ERR;
	g_array_list = global_class(env, "java/util/ArrayList");
	if (!g_array_list) return JNI_ERR;
	g_long = global_class(env, "java/lang/Long");
	if (!g_long) return JNI_ERR;
	g_double = global_class(env, "java/lang/Double");
	if (!g_double) return JNI_ERR;
	g_exception = global_class(env, EXCEPTION_CLASS);
	if (!g_exception) return JNI_ERR;
	jstring utf8 = (*env)->NewStringUTF(env, "UTF-8");
	if (!utf8) return JNI_ERR;
	g_utf8_name = (jstring)(*env)->NewGlobalRef(env, utf8);
	(*env)->DeleteLocalRef(env, utf8);
	if (!g_utf8_name) return JNI_ERR;

	g_string_from_bytes = (*env)->GetMethodID(env, g_string, "<init>", "([BLjava/lang/String;)V");
	g_list_init = (*env)->GetMethodID(env, g_array_list, "<init>", "()V");
	g_list_add = (*env)->GetMethodID(env, g_array_list, "add", "(Ljava/lang/Object;)Z");
	g_long_value_of = (*env)->GetStaticMethodID(env, g_long, "valueOf", "(J)Ljava/lang/Long;");
	g_double_value_of = (*env)->GetStaticMethodID(env, g_double, "valueOf", "(D)Ljava/lang/Double;");
	g_exception_init = (*env)->GetMethodID(env, g_exception, "<init>", "(ILjava/lang/String;)V");
	if (!g_string_from_bytes || !g_list_init || !g_list_add || !g_long_value_of || !g_double_value_of || !g_exception_init)
		return JNI_ERR;

	static const JNINativeMethod methods[] = {
	    {"install", "()I", (void *)bridge_install},
	    {"connections", "()[Ljava/lang/Object;", (void *)bridge_connections},
	    {"readEvents", "(J[B[J)V", (void *)bridge_read_events},
	    {"setClientConnected", "(Z)V", (void *)bridge_set_client_connected},
	    {"openServer", "([BZ)J", (void *)bridge_open_server},
	    {"setRowCapture", "(III)V", (void *)bridge_set_row_capture},
	    {"query", "(JLjava/lang/String;[Ljava/lang/Object;[[BJIIIIJ)[Ljava/lang/Object;", (void *)bridge_query},
	    {"suggestIndexes", "(J[BIJ)[Ljava/lang/String;", (void *)bridge_suggest_indexes},
	    {"execute", "(JLjava/lang/String;[Ljava/lang/Object;[[BIIIIJ)[Ljava/lang/Object;", (void *)bridge_execute},
	    {"parseTree", "(JLjava/lang/String;I)Ljava/lang/String;", (void *)bridge_parse_tree},
	    {"explainStatement", "(J[BI)[Ljava/lang/String;", (void *)bridge_explain_statement},
	    {"tableAccess", "(JLjava/lang/String;)[Ljava/lang/Object;", (void *)bridge_table_access},
	    {"parameterColumns", "(JLjava/lang/String;I)[Ljava/lang/String;", (void *)bridge_parameter_columns},
	    {"transaction", "(J)I", (void *)bridge_transaction},
	    {"pauseWithLocks", "(Z)V", (void *)bridge_pause_with_locks},
	    {"waitOutPauses", "(JZ)V", (void *)bridge_wait_out_pauses},
	    {"waitedOutMs", "(J)J", (void *)bridge_waited_out_ms},
	    {"changedRows", "(J[B)J", (void *)bridge_changed_rows},
	    {"trackChanges", "(JZ)V", (void *)bridge_track_changes},
	    {"runAsGuest", "(JLjava/lang/String;[B[Ljava/lang/Object;[[BJIIIIJZ)[Ljava/lang/Object;", (void *)bridge_run_as_guest},
	    {"evaluate", "(JLjava/lang/String;[Ljava/lang/Object;)Z", (void *)bridge_evaluate},
	    {"interruptApp", "(J)V", (void *)bridge_interrupt_app},
	    {"columnType", "(J[B[B)Ljava/lang/String;", (void *)bridge_column_type},
	    {"beginUndo", "(J[B)Z", (void *)bridge_begin_undo},
	    {"endUndo", "(JZ)V", (void *)bridge_end_undo},
	    {"running", "(J)Z", (void *)bridge_running},
	    {"abortTransaction", "(J)V", (void *)bridge_abort_transaction},
	    {"endAbortedTransaction", "(J)V", (void *)bridge_end_aborted_transaction},
	    {"keepMessages", "(Z)V", (void *)bridge_keep_messages},
	    {"takeMessages", "()[Ljava/lang/String;", (void *)bridge_take_messages},
	    {"interrupt", "(J)Z", (void *)bridge_interrupt},
	    {"close", "(J)V", (void *)bridge_close},
	};
	jclass bridge = (*env)->FindClass(env, BRIDGE_CLASS);
	if (!bridge || (*env)->RegisterNatives(env, bridge, methods, sizeof methods / sizeof methods[0]) != JNI_OK)
		return JNI_ERR;
	return JNI_VERSION_1_6;
}
