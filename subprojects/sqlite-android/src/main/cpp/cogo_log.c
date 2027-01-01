/*
 * SQLite takes one log function, set before its first use, and requery sets its own. This is a second one that can
 * come later: the database debugger's, which loads after the library.
 */
#include "cogo_log.h"

static cogo_log_fn g_log;

void cogo_sqlite3_log_to(cogo_log_fn fn) {
	__atomic_store_n(&g_log, fn, __ATOMIC_RELEASE);
}

int cogo_log_taken(int code, const char* message) {
	cogo_log_fn fn = __atomic_load_n(&g_log, __ATOMIC_ACQUIRE);
	return fn && fn(code, message);
}
