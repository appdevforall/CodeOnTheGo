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
     */
    public abstract void beforeStatement(String databasePath, String sql, Object[] bindArgs);

    static void before(SQLiteConnectionPool pool, String sql, Object[] bindArgs) {
        final SQLiteStatementHook hook = sInstalled;
        if (hook != null) {
            hook.beforeStatement(pool.getDatabasePath(), sql, bindArgs);
        }
    }
}
