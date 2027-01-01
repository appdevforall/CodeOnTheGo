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
# QuickJS looks at the clock once in 10000 rounds of a loop, each of which can take long, so this copy looks more often
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS ${SQLITE_HEADERS}/quickjs.c)
file(READ ${SQLITE_HEADERS}/quickjs.c QUICKJS)
string(REPLACE "#define JS_INTERRUPT_COUNTER_INIT 10000\n" "#define JS_INTERRUPT_COUNTER_INIT 64\n" QUICKJS_OURS "${QUICKJS}")
if(QUICKJS_OURS STREQUAL QUICKJS)
	message(FATAL_ERROR "quickjs.c has another JS_INTERRUPT_COUNTER_INIT")
endif()
file(WRITE ${CMAKE_CURRENT_BINARY_DIR}/quickjs_ours.c "${QUICKJS_OURS}")
add_library(sqlitedbgjs SHARED
	sqlitedbg_js.c
	${CMAKE_CURRENT_BINARY_DIR}/quickjs_ours.c)
target_include_directories(sqlitedbgjs PRIVATE ${SQLITE_HEADERS})
set_source_files_properties(${CMAKE_CURRENT_BINARY_DIR}/quickjs_ours.c PROPERTIES COMPILE_OPTIONS "-w")
target_compile_options(sqlitedbgjs PRIVATE -Wall -Wextra -fvisibility=hidden)
target_link_libraries(sqlitedbgjs m)
# Not to bind to the QuickJS of an app's own libsqlitejs.so, or it to this one
target_link_options(sqlitedbgjs PRIVATE
	-Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/sqlitedbg.map
	-Wl,-z,max-page-size=16384)
