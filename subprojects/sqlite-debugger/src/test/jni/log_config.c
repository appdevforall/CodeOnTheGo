// Stands in for requery's sqliteLogCallback, which patches/0005 in ../sqlite-android has ask cogo_log.c: writes what it would
// log to the file $SQLITE_LOG, before anything uses SQLite.
#include <stdio.h>
#include <stdlib.h>

#include "cogo_log.h"
#include "sqlite3.h"

static void log_line(void *file, int code, const char *message) {
	if (cogo_log_taken(code, message)) return;
	FILE *f = fopen(file, "a");
	if (!f) return;
	fprintf(f, "(%d) %s\n", code, message);
	fclose(f);
}

__attribute__((constructor)) static void configure(void) {
	char *file = getenv("SQLITE_LOG");
	if (file) sqlite3_config(SQLITE_CONFIG_LOG, log_line, file);
}
