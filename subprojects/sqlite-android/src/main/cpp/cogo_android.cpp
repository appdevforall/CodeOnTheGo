/*
 * Copyright (C) 2007 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

/*
 * Android's own SQL functions, in our SQLite (ADFA-7457). The functions are AOSP's, from
 * external/sqlite android/sqlite3_android.cpp at the commit vendor.sh names (Android 11 and later);
 * the phone-number comparison they call is AOSP's own, in upstream/aosp. Code on the Go's changes:
 * registration is split in two, so that _DELETE_FILE is only on a database that asks for it;
 * _DELETE_FILE checks its path more strictly than Android does (see under_root); and nothing here
 * needs ICU or Android's log.
 *
 * Not here: _TOKENIZE, which Android compiled out from Android 10, and _LOG, compiled out on every
 * version.
 */
#include "cogo_android.h"

#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include "PhoneNumberUtils.h"

#define PHONE_NUMBER_BUFFER_SIZE 40

static void phone_numbers_equal(sqlite3_context* context, int argc, sqlite3_value** argv) {
	if (argc != 2 && argc != 3 && argc != 4) {
		sqlite3_result_int(context, 0);
		return;
	}

	char const* num1 = (char const*)sqlite3_value_text(argv[0]);
	char const* num2 = (char const*)sqlite3_value_text(argv[1]);

	bool use_strict = false;
	int min_match = 0;
	if (argc == 3 || argc == 4) {
		use_strict = (sqlite3_value_int(argv[2]) != 0);
		if (!use_strict && argc == 4) {
			min_match = sqlite3_value_int(argv[3]);
		}
	}

	if (num1 == NULL || num2 == NULL) {
		sqlite3_result_null(context);
		return;
	}

	bool equal = use_strict ? android::phone_number_compare_strict(num1, num2)
		: min_match > 0     ? android::phone_number_compare_loose_with_minmatch(num1, num2, min_match)
		                    : android::phone_number_compare_loose(num1, num2);

	sqlite3_result_int(context, equal ? 1 : 0);
}

static void phone_number_stripped_reversed(sqlite3_context* context, int argc, sqlite3_value** argv) {
	if (argc != 1) {
		sqlite3_result_int(context, 0);
		return;
	}

	char const* number = (char const*)sqlite3_value_text(argv[0]);
	if (number == NULL) {
		sqlite3_result_null(context);
		return;
	}

	char out[PHONE_NUMBER_BUFFER_SIZE];
	int outlen = 0;
	android::phone_number_stripped_reversed_inter(number, out, PHONE_NUMBER_BUFFER_SIZE, &outlen);
	sqlite3_result_text(context, (const char*)out, outlen, SQLITE_TRANSIENT);
}

/*
 * Whether path is under the directory root, the first length characters of a storage variable.
 * Android's check is a plain prefix match, so an empty root let every path through and "/sdcard"
 * let "/sdcardfoo/x" through; here root must not be empty or "/", and path must go on with a "/"
 * right after it.
 */
static bool under_root(char const* root, size_t length, char const* path) {
	while (length > 0 && root[length - 1] == '/') length--;
	return length > 0 && strncmp(root, path, length) == 0 && path[length] == '/';
}

static bool ends_with(char const* s, char const* suffix) {
	size_t s_length = strlen(s);
	size_t suffix_length = strlen(suffix);
	return s_length >= suffix_length && strcmp(s + s_length - suffix_length, suffix) == 0;
}

/*
 * _DELETE_FILE(path): deletes path, which must be under EXTERNAL_STORAGE or one of the
 * SECONDARY_STORAGE paths and must not contain "/../" or end in "/..". Returns 1 if the file was
 * deleted, 0 if the delete failed, and NULL if the path was refused.
 */
static void delete_file(sqlite3_context* context, int argc, sqlite3_value** argv) {
	if (argc != 1) {
		sqlite3_result_int(context, 0);
		return;
	}

	char const* path = (char const*)sqlite3_value_text(argv[0]);
	// Don't allow ".." in paths
	if (path == NULL || strstr(path, "/../") != NULL || ends_with(path, "/..")) {
		sqlite3_result_null(context);
		return;
	}

	// We only allow deleting files in the EXTERNAL_STORAGE path, or one of the
	// SECONDARY_STORAGE paths
	bool good_path = false;
	char const* external_storage = getenv("EXTERNAL_STORAGE");
	if (external_storage && under_root(external_storage, strlen(external_storage), path)) {
		good_path = true;
	} else {
		// check SECONDARY_STORAGE, which should be a colon separated list of paths; under_root
		// refuses an empty one
		char const* secondary_paths = getenv("SECONDARY_STORAGE");
		while (secondary_paths && secondary_paths[0]) {
			const char* colon = strchr(secondary_paths, ':');
			size_t length = (colon ? colon - secondary_paths : strlen(secondary_paths));
			if (under_root(secondary_paths, length, path)) {
				good_path = true;
			}
			secondary_paths += length;
			while (*secondary_paths == ':') secondary_paths++;
		}
	}

	if (!good_path) {
		sqlite3_result_null(context);
		return;
	}

	sqlite3_result_int(context, unlink(path) != -1 ? 1 : 0);
}

int cogo_register_android_functions(sqlite3* db) {
	for (int argc = 2; argc <= 4; argc++) {
		int err = sqlite3_create_function(db, "PHONE_NUMBERS_EQUAL", argc, SQLITE_UTF8, NULL,
			phone_numbers_equal, NULL, NULL);
		if (err != SQLITE_OK) return err;
	}
	// For PhoneNumberUtils.getStrippedReversed compatibility with Android 1.6 and earlier, as in AOSP
	return sqlite3_create_function(db, "_PHONE_NUMBER_STRIPPED_REVERSED", 1, SQLITE_UTF8, NULL,
		phone_number_stripped_reversed, NULL, NULL);
}

/*
 * The entry point a database opts in to _DELETE_FILE with: requery loads it as an extension from
 * this same library (DeleteFileFunction.EXTENSION). This library links SQLite itself, so the
 * extension API routines aren't needed.
 */
extern "C" __attribute__((visibility("default"))) int cogo_delete_file_init(
	sqlite3* db, char** pzErrMsg, const sqlite3_api_routines* pApi) {
	(void)pzErrMsg;
	(void)pApi;
	return sqlite3_create_function(db, "_DELETE_FILE", 1, SQLITE_UTF8, NULL, delete_file, NULL, NULL);
}
