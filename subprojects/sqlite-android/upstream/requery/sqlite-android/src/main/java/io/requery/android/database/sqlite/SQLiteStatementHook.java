package io.requery.android.database.sqlite;

/**
 * Called on the app's thread before each statement the app runs, so a debugger can pause it. Added by
 * Code on the Go (ADFA-7872); requery has no such class. Nothing in this library installs one, and
 * without one a statement costs one extra read of a field.
 *
 * <p>A class, not an interface, so a method added here later does not break a debugger built before it.
 */
public abstract class SQLiteStatementHook {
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

    static Object[] before(SQLiteConnection connection, String sql, Object[] bindArgs) {
        final SQLiteStatementHook hook = sInstalled;
        if (hook == null) {
            return bindArgs;
        }
        try {
            return hook.beforeStatement(connection.getDatabasePath(), sql, bindArgs, connection.getSqlite3());
        } catch (Throwable ex) {
            if (hook.rollsBackTransaction(ex)) {
                try {
                    connection.execute("ROLLBACK;", null, null);
                } catch (RuntimeException ignored) {
                    // No transaction was open.
                }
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
}
