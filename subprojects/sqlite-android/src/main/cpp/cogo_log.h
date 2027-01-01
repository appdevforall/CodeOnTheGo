/*
 * Lets another library see what SQLite writes to the log (ADFA-7872). See cogo_log.c.
 */
#ifndef COGO_LOG_H
#define COGO_LOG_H

#ifdef __cplusplus
extern "C" {
#endif

/** Called on the thread that SQLite reports from. Returns nonzero to keep the message out of the log. It must not use SQLite. */
typedef int (*cogo_log_fn)(int code, const char* message);

/** Has fn called for each message, before it is logged; NULL stops that. Any thread can call it at any time. */
__attribute__((visibility("default"))) void cogo_sqlite3_log_to(cogo_log_fn fn);

/** Whether the message is not to be logged. Called from requery's sqliteLogCallback (patches/0005). */
int cogo_log_taken(int code, const char* message);

#ifdef __cplusplus
}
#endif

#endif
