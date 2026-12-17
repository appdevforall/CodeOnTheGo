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
 * the phone-number comparison they call is AOSP's own, in upstream/aosp. Nothing here needs ICU or
 * Android's log.
 *
 * Not here: _DELETE_FILE, with which SQL stored in a database file could delete the user's files;
 * _TOKENIZE, which Android compiled out from Android 10; and _LOG, compiled out on every version.
 */
#include "cogo_android.h"

#include <stddef.h>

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
