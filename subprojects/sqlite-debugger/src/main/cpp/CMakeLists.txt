cmake_minimum_required(VERSION 3.22.1)

project(sqlitedbg C)

# Only the headers: the extension runs inside requery's libsqlite3x.so and reaches SQLite through
# the api table it is given (sqlite3ext.h), so no SQLite is compiled or linked here.
set(SQLITE_HEADERS ${CMAKE_CURRENT_SOURCE_DIR}/../../../../sqlite-js/upstream/libs)

add_library(sqlitedbg SHARED
	sqlitedbg.c
	sqlitedbg_jni.c
	sqlitedbg_expert.c)

target_include_directories(sqlitedbg PRIVATE ${SQLITE_HEADERS} ${CMAKE_CURRENT_SOURCE_DIR})
target_compile_options(sqlitedbg PRIVATE -Wall -Wextra -fvisibility=hidden)
# dlopen/dlsym to find sqlite3_auto_extension in requery's libsqlite3x.so
target_link_libraries(sqlitedbg dl)
# Only JNI_OnLoad is exported, so sqlite3_api and our other symbols cannot bind to another library's.
target_link_options(sqlitedbg PRIVATE
	-Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/sqlitedbg.map
	-Wl,-z,max-page-size=16384)

# JavaScript conditions of breakpoints, in a library of their own, which only such a breakpoint loads
add_library(sqlitedbgjs SHARED
	sqlitedbg_js.c
	${SQLITE_HEADERS}/quickjs.c)
target_include_directories(sqlitedbgjs PRIVATE ${SQLITE_HEADERS})
set_source_files_properties(${SQLITE_HEADERS}/quickjs.c PROPERTIES COMPILE_OPTIONS "-w")
target_compile_options(sqlitedbgjs PRIVATE -Wall -Wextra -fvisibility=hidden)
target_link_libraries(sqlitedbgjs m)
# Not to bind to the QuickJS of an app's own libsqlitejs.so, or it to this one
target_link_options(sqlitedbgjs PRIVATE
	-Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/sqlitedbg.map
	-Wl,-z,max-page-size=16384)
