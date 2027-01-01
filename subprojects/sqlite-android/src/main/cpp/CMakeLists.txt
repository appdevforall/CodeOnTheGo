cmake_minimum_required(VERSION 3.22.1)

project(sqlite3x C CXX)

# requery's JNI glue and the SQLite amalgamation; see ../../../README.md and ../../../vendor.sh
set(GLUE ${CMAKE_CURRENT_SOURCE_DIR}/../../../upstream/requery/sqlite-android/src/main/jni/sqlite)
set(SQLITE ${CMAKE_CURRENT_SOURCE_DIR}/../../../upstream/sqlite)
# Android's phone-number comparison, from AOSP (ADFA-7457)
set(AOSP ${CMAKE_CURRENT_SOURCE_DIR}/../../../upstream/aosp)

# The library keeps requery's name: apps load it by that name, and the SQLite debugger looks for
# sqlite3_auto_extension in it.
add_library(sqlite3x SHARED
	${GLUE}/android_database_SQLiteCommon.cpp
	${GLUE}/android_database_SQLiteConnection.cpp
	${GLUE}/android_database_SQLiteFunction.cpp
	${GLUE}/android_database_SQLiteGlobal.cpp
	${GLUE}/android_database_SQLiteDebug.cpp
	${GLUE}/android_database_CursorWindow.cpp
	${GLUE}/CursorWindow.cpp
	${GLUE}/JNIHelp.cpp
	${GLUE}/JNIString.cpp
	${SQLITE}/sqlite3.c
	# Android's own SQL functions (ADFA-7457)
	cogo_android.cpp
	# The database debugger reads SQLite's messages (ADFA-7872)
	cogo_log.c
	${AOSP}/PhoneNumberUtils.cpp
	${AOSP}/OldPhoneNumberUtils.cpp)

target_include_directories(sqlite3x PRIVATE ${GLUE} ${SQLITE} ${AOSP} ${CMAKE_CURRENT_SOURCE_DIR})

# flox sets CPATH to the host JDK's headers, and the compiler searches it before the NDK's, so
# "jni.h" would be the desktop JDK's, which lacks the C_JNIEnv that requery's JNIHelp.h uses.
if(CMAKE_HOST_UNIX)
	set_target_properties(sqlite3x PROPERTIES
		C_COMPILER_LAUNCHER "env;-u;CPATH"
		CXX_COMPILER_LAUNCHER "env;-u;CPATH")
endif()

# requery's compile options (its jni/sqlite/Android.mk) except one, plus SQLite functions and four of Android's.
# The README says why each matters. Not requery's SQLITE_ENABLE_FTS3_PARENTHESIS: no Android SQLite
# has it, and with it the same FTS3 or FTS4 search finds different rows than on the phone's SQLite.
target_compile_definitions(sqlite3x PRIVATE
	NDEBUG=1
	HAVE_USLEEP=1
	SQLITE_HAVE_ISNAN
	SQLITE_DEFAULT_JOURNAL_SIZE_LIMIT=1048576
	SQLITE_THREADSAFE=2
	SQLITE_TEMP_STORE=3
	SQLITE_POWERSAFE_OVERWRITE=1
	SQLITE_DEFAULT_FILE_FORMAT=4
	SQLITE_DEFAULT_AUTOVACUUM=1
	SQLITE_ENABLE_MEMORY_MANAGEMENT=1
	SQLITE_ENABLE_FTS3
	SQLITE_ENABLE_FTS4
	SQLITE_ENABLE_FTS4_PARENTHESIS
	SQLITE_ENABLE_FTS5
	SQLITE_ENABLE_FTS5_PARENTHESIS
	SQLITE_ENABLE_JSON1
	SQLITE_ENABLE_RTREE=1
	SQLITE_UNTESTABLE
	SQLITE_OMIT_COMPILEOPTION_DIAGS
	SQLITE_DEFAULT_FILE_PERMISSIONS=0600
	SQLITE_DEFAULT_MEMSTATUS=0
	SQLITE_MAX_EXPR_DEPTH=0
	SQLITE_USE_ALLOCA
	SQLITE_ENABLE_BATCH_ATOMIC_WRITE
	# Ours, not requery's, and no Android SQLite has them: math, soundex(), median() and the
	# percentiles, carray(), geopoly, sqlite_offset(), bytecode(), tables_used() and sqlite_stmt.
	# Not SQLITE_ENABLE_DBPAGE_VTAB: sqlite_dbpage writes raw pages, and the SQLite debugger lets
	# agents run SQL. Not SQLITE_ENABLE_ORDERED_SET_AGGREGATES: it changes the grammar, which the
	# amalgamation has already generated without it, so defining it here would do nothing.
	SQLITE_ENABLE_MATH_FUNCTIONS
	SQLITE_SOUNDEX
	SQLITE_ENABLE_PERCENTILE
	SQLITE_ENABLE_CARRAY
	SQLITE_ENABLE_GEOPOLY
	SQLITE_ENABLE_OFFSET_SQL_FUNC
	SQLITE_ENABLE_BYTECODE_VTAB
	SQLITE_ENABLE_STMTVTAB
	# Not requery's, but Android's own SQLite has them; the README says from which version
	SQLITE_SECURE_DELETE
	SQLITE_ENABLE_DBSTAT_VTAB
	SQLITE_DEFAULT_LEGACY_ALTER_TABLE
	# Defined, not =2, which would make a view's rowid NULL. It is on without a
	# sqlite3_config(SQLITE_CONFIG_ROWID_IN_VIEW) call.
	SQLITE_ALLOW_ROWID_IN_VIEW
	# Ours: cogo_sqlite3_parse_tree(), from patches/sqlite/0001-parse-tree.patch (ADFA-7867)
	COGO_PARSE_TREE
	# and cogo_sqlite3_parameter_columns(), from 0002-parameter-columns.patch (ADFA-7872)
	COGO_PARAMETER_COLUMNS)

if(ANDROID_ABI STREQUAL "armeabi-v7a")
	target_compile_definitions(sqlite3x PRIVATE "PACKED=__attribute__ ((packed))")
else()
	target_compile_definitions(sqlite3x PRIVATE PACKED=)
endif()

target_compile_options(sqlite3x PRIVATE
	-O3
	-Wno-unused-parameter
	-Wno-int-to-pointer-cast
	-Wno-uninitialized
	-Wno-parentheses
	$<$<COMPILE_LANGUAGE:CXX>:-Wno-conversion-null>
	# There is no C++ runtime (ANDROID_STL=none): requery's JNIHelp.cpp defines the plain operator
	# new and delete over malloc and free. ndk-build, which requery uses, turns exceptions and RTTI
	# off by default and the NDK's CMake toolchain turns them on; nor is there a sized delete.
	$<$<COMPILE_LANGUAGE:CXX>:-fno-exceptions -fno-rtti -fno-sized-deallocation>)

target_link_libraries(sqlite3x dl log atomic)
target_link_options(sqlite3x PRIVATE -Wl,-z,max-page-size=16384)
