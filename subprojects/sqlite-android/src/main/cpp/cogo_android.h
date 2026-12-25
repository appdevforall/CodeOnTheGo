/*
 * Android's own SQL functions, in our SQLite (ADFA-7457). See cogo_android.cpp.
 */
#ifndef COGO_ANDROID_H
#define COGO_ANDROID_H

#include "sqlite3.h"

/**
 * Registers PHONE_NUMBERS_EQUAL (2, 3 and 4 arguments) and _PHONE_NUMBER_STRIPPED_REVERSED on db, as
 * Android's register_android_functions does on every connection it opens. Called from requery's
 * nativeOpen (patches/0002). Returns an SQLite result code.
 */
int cogo_register_android_functions(sqlite3* db);

#endif
