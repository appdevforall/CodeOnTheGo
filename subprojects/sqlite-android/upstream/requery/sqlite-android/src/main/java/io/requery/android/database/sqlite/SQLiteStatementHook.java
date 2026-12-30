package io.requery.android.database.sqlite;

/**
 * Called on the app's thread before each statement the app runs, so a debugger can pause it. Added by
 * Code on the Go (ADFA-7872); requery has no such class. Nothing in this library installs one, and
 * without one a statement costs one extra read of a field.
 *
 * <p>A class, not an interface, so a method added here later does not break a debugger built before it.
 */
public abstract class SQLiteStatementHook {
    /** What {@link #afterStatement}'s result is: nothing, as the statement gave no number. */
    public static final int RESULT_NONE = 0;
    /** The number the app asked the statement for. */
    public static final int RESULT_VALUE = 1;
    /** How many rows it changed. */
    public static final int RESULT_CHANGED_ROWS = 2;
    /** The rowid of the row it inserted, or -1. */
    public static final int RESULT_INSERTED_ROW_ID = 3;
    /** How many rows the query has. Not given when its cursor goes back to the start, which counts none. */
    public static final int RESULT_ROWS = 4;

    private static volatile SQLiteStatementHook sInstalled;

    /** Installs the one hook of the process, in place of any earlier one; null removes it. */
    public static void install(SQLiteStatementHook hook) {
        sInstalled = hook;
    }

    /**
     * Called once a statement has its connection and before it starts. The connection stays taken until
     * this returns, so other statements that need it wait. An exception thrown here goes to the app in
     * place of running the statement. One thrown for a COMMIT rolls the transaction back, as the session
     * has already dropped it by then; one thrown for a ROLLBACK does not stop the rollback.
     *
     * <p>Called for the BEGIN, COMMIT and ROLLBACK of the transaction methods too, and once for a
     * query's first window of rows, not for the later ones. Not called for the PRAGMAs that set up a
     * connection.
     *
     * @param databasePath the path the app opened, or ":memory:".
     * @param bindArgs the app's own array, or null: do not change it, and do not keep it.
     * @param sqlite3 the statement's connection, a sqlite3*, for native code. It is this thread's until
     * this returns: do not keep it.
     * @return the values to run the statement with: bindArgs itself, or another array of the same length.
     * The app's statement keeps its own for its next run, but a query keeps these for all of its rows.
     */
    public abstract Object[] beforeStatement(String databasePath, String sql, Object[] bindArgs, long sqlite3);

    /**
     * Whether SQLite would have rolled the transaction back before reporting this error, as it does for a
     * full disk. Asked about what {@link #beforeStatement} threw; if true, the open transaction is rolled
     * back before the app gets the exception. Not asked for a BEGIN, COMMIT or ROLLBACK.
     */
    public boolean rollsBackTransaction(Throwable thrown) {
        return false;
    }

    /**
     * Called once a statement that {@link #beforeStatement} let run has ended, still with its connection
     * and in its transaction. For a query that is when its first window of rows is read and its rows are
     * counted. An exception thrown here goes to the app in place of the result or of the statement's own
     * error; it undoes nothing the statement did, except that one thrown for a BEGIN, COMMIT or ROLLBACK
     * rolls back what is still open, and {@link #rollsBackTransaction} is asked for any other.
     *
     * @param sqlite3 as in {@link #beforeStatement}.
     * @param resultKind one of the RESULT_ constants.
     * @param result what resultKind says; 0 if the statement failed.
     * @param thrown what the app gets when this returns, or null if the statement worked.
     */
    public void afterStatement(String databasePath, String sql, long sqlite3, int resultKind, long result,
            Throwable thrown) {
    }

    /**
     * Called when SQLite could not compile a statement, as when it names a table that does not exist. The
     * library compiles a statement before the app can run it, so {@link #beforeStatement} is not called for
     * one that fails here. What this throws goes to the app in place of the error, as from
     * {@link #afterStatement}.
     *
     * @param sqlite3 as in {@link #beforeStatement}.
     * @param thrown what the app gets when this returns.
     */
    public void statementNotCompiled(String databasePath, String sql, long sqlite3, Throwable thrown) {
    }

    static Object[] before(SQLiteConnection connection, String sql, Object[] bindArgs) {
        final SQLiteStatementHook hook = sInstalled;
        if (hook == null) {
            return bindArgs;
        }
        try {
            return hook.beforeStatement(connection.getDatabasePath(), sql, bindArgs, connection.getSqlite3());
        } catch (Throwable ex) {
            if (hook.rollsBackTransaction(ex)) {
                rollBack(connection);
            }
            throw ex;
        }
    }

    /** Throws the statement's own error, if any, unless the hook throws another. */
    static void after(SQLiteConnection connection, String sql, int resultKind, long result,
            RuntimeException thrown) {
        final SQLiteStatementHook hook = sInstalled;
        if (hook != null) {
            try {
                hook.afterStatement(connection.getDatabasePath(), sql, connection.getSqlite3(), resultKind, result, thrown);
            } catch (Throwable ex) {
                if (hook.rollsBackTransaction(ex)) {
                    rollBack(connection);
                }
                throw ex;
            }
        }
        if (thrown != null) {
            throw thrown;
        }
    }

    static void notCompiled(SQLiteConnection connection, String sql, RuntimeException thrown) {
        final SQLiteStatementHook hook = sInstalled;
        if (hook == null) {
            return;
        }
        try {
            hook.statementNotCompiled(connection.getDatabasePath(), sql, connection.getSqlite3(), thrown);
        } catch (Throwable ex) {
            if (hook.rollsBackTransaction(ex)) {
                rollBack(connection);
            }
            throw ex;
        }
    }

    static void beforeTransactionStatement(SQLiteConnection connection, String sql) {
        final SQLiteStatementHook hook = sInstalled;
        if (hook != null) {
            hook.beforeStatement(connection.getDatabasePath(), sql, null, connection.getSqlite3());
        }
    }

    static void afterTransactionStatement(SQLiteConnection connection, String sql, RuntimeException thrown) {
        final SQLiteStatementHook hook = sInstalled;
        if (hook != null) {
            try {
                hook.afterStatement(connection.getDatabasePath(), sql, connection.getSqlite3(), RESULT_NONE, 0, thrown);
            } catch (Throwable ex) {
                // After a BEGIN the caller takes the exception to mean that no transaction is open.
                rollBack(connection);
                throw ex;
            }
        }
        if (thrown != null) {
            throw thrown;
        }
    }

    private static void rollBack(SQLiteConnection connection) {
        try {
            connection.execute("ROLLBACK;", null, null);
        } catch (RuntimeException ignored) {
            // No transaction was open.
        }
    }
}
