/*
 * Android's LOCALIZED and UNICODE collations, in our SQLite (ADFA-7948). See cogo_collations.cpp.
 */
#ifndef COGO_COLLATIONS_H
#define COGO_COLLATIONS_H

#include <jni.h>

#include "sqlite3.h"

/**
 * Registers UNICODE on db, for the process's default locale, as Android does on every connection it
 * opens. Called from requery's nativeOpen (patches/0004). Returns an SQLite result code; no Java
 * exception is left pending.
 */
int cogo_register_unicode_collation(JNIEnv* env, sqlite3* db);

/**
 * Registers LOCALIZED on db for locale, a java.util.Locale, in place of any earlier one. Called from
 * requery's nativeRegisterLocalizedCollators (patches/0004) when a connection opens and when its locale
 * changes. Returns an SQLite result code; no Java exception is left pending.
 */
int cogo_register_localized_collation(JNIEnv* env, sqlite3* db, jobject locale);

#endif
